package ru.miacomsoft.scrcpy.server;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Relay-сервер: единый TCP-порт для control и data-каналов.
 */
public final class RelayServer {

    private final ServerConfig config;
    private final DeviceRegistry registry = new DeviceRegistry();

    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private Thread acceptThread;

    private ScheduledExecutorService scheduler;
    private ExecutorService bridgePool;

    public RelayServer(ServerConfig config) {
        this.config = config;
    }

    public DeviceRegistry registry() {
        return registry;
    }

    public ServerConfig config() {
        return config;
    }

    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    public void log(String message) {
        System.out.println("[" + java.time.LocalTime.now() + "] [relay] " + message);
    }

    // ==================================================================
    // Старт / стоп
    // ==================================================================

    public void start() throws IOException {
        registry.setListener(new RegistryListener());
        scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "relay-scheduler");
            t.setDaemon(true);
            return t;
        });
        bridgePool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "relay-bridge");
            t.setDaemon(true);
            return t;
        });

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(config.getBindAddress(), config.getPort()), config.getBacklog());
        this.serverSocket = ss;
        this.running = true;

        scheduler.scheduleAtFixedRate(this::idleSweepSafe, 60, 60, TimeUnit.SECONDS);

        Thread t = new Thread(this::acceptLoop, "relay-accept");
        t.setDaemon(true);
        this.acceptThread = t;
        t.start();
    }

    public void stop() {
        if (!running) return;
        running = false;
        log("Остановка сервера…");

        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }

        for (RegisteredWindows w : registry.allWindows()) {
            registry.removeWindows(w, "server_shutdown");
        }
        for (RegisteredAndroid a : registry.allAndroids()) {
            registry.removeAndroid(a, "server_shutdown");
        }

        if (scheduler != null) scheduler.shutdownNow();
        if (bridgePool != null) bridgePool.shutdownNow();
        log("Сервер остановлен.");
    }

    // ==================================================================
    // Accept
    // ==================================================================

    private void acceptLoop() {
        while (running) {
            try {
                Socket sock = serverSocket.accept();
                sock.setTcpNoDelay(true);
                sock.setKeepAlive(true);
                Thread t = new Thread(() -> handleConnection(sock), "relay-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) {
                    log("accept error: " + e.getMessage());
                }
                return;
            }
        }
    }

    // ==================================================================
    // Диспетчеризация первого сообщения
    // ==================================================================

    private void handleConnection(Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            String firstLine = readLineRaw(in);
            if (firstLine == null || firstLine.isEmpty()) {
                closeSilently(sock);
                return;
            }
            JSONObject first = MessageUtil.parse(firstLine);
            if (first == null) {
                closeSilently(sock);
                return;
            }
            String type = MessageUtil.type(first);

            if (MessageUtil.T_OPEN_CHANNEL.equals(type)) {
                handleDataChannel(sock, first);
            } else if (MessageUtil.T_REGISTER_ANDROID.equals(type) || MessageUtil.T_REGISTER_WIN.equals(type)) {
                ControlConnection cc = new ControlConnection(sock);
                ControlSession session = new ControlSession(this, cc, first);
                session.start();
            } else {
                log("Неизвестное первое сообщение: " + type);
                closeSilently(sock);
            }
        } catch (IOException e) {
            closeSilently(sock);
        }
    }

    // ==================================================================
    // Data-канал
    // ==================================================================

    private void handleDataChannel(Socket sock, JSONObject msg) {
        String sessionId = MessageUtil.optString(msg, "session", "");
        int channel = MessageUtil.optInt(msg, "channel", -1);
        String side = MessageUtil.optString(msg, "side", "");

        if (sessionId.isEmpty() || channel < 0) {
            sendAndClose(sock, MessageUtil.channelErr("bad_request"));
            return;
        }

        Session session = registry.findSession(sessionId);
        if (session == null || session.isClosed()) {
            sendAndClose(sock, MessageUtil.channelErr("session_not_found"));
            return;
        }
        if (session.state() != Session.State.ACTIVE) {
            sendAndClose(sock, MessageUtil.channelErr("session_not_active"));
            return;
        }

        ChannelSlot slot = session.getOrCreateChannel(channel);

        ChannelSlot.AttachResult result;
        boolean isWin = false;

        if ("android".equals(side)) {
            result = slot.attachAndroid(sock);
        } else if ("win".equals(side)) {
            result = slot.attachWindows(sock);
            isWin = true;
        } else {
            // Fallback: Windows всегда приходит первым (инициирует adb connect).
            if (slot.windowsSocket() == null) {
                result = slot.attachWindows(sock);
                isWin = true;
            } else if (slot.androidSocket() == null) {
                result = slot.attachAndroid(sock);
            } else {
                sendAndClose(sock, MessageUtil.channelErr("rejected"));
                return;
            }
        }

        if (result == ChannelSlot.AttachResult.REJECTED) {
            sendAndClose(sock, MessageUtil.channelErr("rejected"));
            return;
        }

        // Между attach и подтверждением сессию могли закрыть.
        // Если это произошло — закрываем слот и сообщаем ошибкой.
        if (session.isClosed()) {
            slot.close();
            session.removeChannel(channel);
            sendAndClose(sock, MessageUtil.channelErr("session_not_found"));
            return;
        }

        // Подтверждаем канал этому сокету
        boolean ok = sendRaw(sock, MessageUtil.channelOk(sessionId, channel));
        if (!ok) {
            // Не удалось подтвердить — слот закрываем и убираем из Session.channels,
            // иначе повторный open_channel с тем же номером получит мёртвый слот.
            slot.close();
            session.removeChannel(channel);
            return;
        }

        if (result == ChannelSlot.AttachResult.WAITING) {
            // Партнёр ещё не подключился
            scheduleChannelWatchdog(slot);
            serverLogChannel(session, channel, side, "WAITING");

            // ВАЖНО: если это Windows-клиент, мы должны попросить Android открыть парный канал!
            if (isWin) {
                session.android().control().send(MessageUtil.channelRequest(sessionId, channel));
            }
        } else {
            // Пара сложилась — запускаем прозрачный мост
            bridgePool.submit(() -> new ChannelBridge(slot).run());
            serverLogChannel(session, channel, side, "PAIRED");
        }
    }

    private void scheduleChannelWatchdog(ChannelSlot slot) {
        scheduler.schedule(() -> {
            if (slot.closeIfWaiting()) {
                slot.owner().removeChannel(slot.channelNumber());
                log("watchdog: канал " + slot + " закрыт (пара не пришла)");
            }
        }, config.getChannelPairTimeoutMs(), TimeUnit.MILLISECONDS);
    }

    private void serverLogChannel(Session session, int channel, String side, String state) {
        log("channel " + state + ": session=" + session.id()
                + " #" + channel + " side=" + (side.isEmpty() ? "?" : side));
    }

    // ==================================================================
    // Idle sweep
    // ==================================================================

    /**
     * Обёртка, чтобы {@link RuntimeException} не убивал {@code scheduleAtFixedRate}
     * (по контракту Executors при исключении периодическая задача отменяется).
     */
    private void idleSweepSafe() {
        try {
            idleSweep();
        } catch (RuntimeException e) {
            log("idleSweep error: " + e);
        }
    }

    private void idleSweep() {
        long now = System.currentTimeMillis();
        long timeout = config.getSessionIdleTimeoutMs();
        for (Session s : registry.allSessions()) {
            if (now - s.lastActivity() > timeout) {
                log("idle: закрываю session=" + s.id());
                // Уведомления (disconnected для ACTIVE) отправит closeSessionInternal.
                // Дублировать здесь не нужно.
                s.windows().endConnect();
                registry.closeSession(s, "idle_timeout");
            }
        }
    }

    // ==================================================================
    // Listener реестра — рассылка device_list_changed
    // ==================================================================

    private final class RegistryListener implements DeviceRegistry.Listener {
        @Override public void onAndroidRegistered(RegisteredAndroid a) {
            broadcastDeviceListChanged();
        }
        @Override public void onAndroidRemoved(RegisteredAndroid a) {
            broadcastDeviceListChanged();
        }
        @Override public void onWindowsRegistered(RegisteredWindows w) { }
        @Override public void onWindowsRemoved(RegisteredWindows w) { }
        @Override public void onSessionCreated(Session s) { }
        @Override public void onSessionRemoved(Session s) { }
    }

    private void broadcastDeviceListChanged() {
        JSONObject msg = MessageUtil.deviceListChanged();
        for (RegisteredWindows w : registry.allWindows()) {
            w.control().send(msg);
        }
    }

    // ==================================================================
    // Утилиты
    // ==================================================================

    private static String readLineRaw(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return buf.toString(StandardCharsets.UTF_8);
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private boolean sendRaw(Socket sock, JSONObject obj) {
        try {
            sock.getOutputStream().write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void sendAndClose(Socket sock, JSONObject obj) {
        sendRaw(sock, obj);
        closeSilently(sock);
    }

    private static void closeSilently(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}