package ru.miacomsoft.scrcpy.net;

import org.json.JSONObject;
import ru.miacomsoft.scrcpy.util.MessageUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Локальный TCP-форвардер для ADB.
 * <p>
 * Слушает 127.0.0.1:localPort, на каждое входящее соединение от ADB открывает
 * data-канал до relay ({@code open_channel}) и прозрачно перекачивает данные
 * в обе стороны. Два потока на туннель, half-close поддержан.
 */
public class LocalAdbBridge implements AutoCloseable {

    public interface Listener {
        void onLog(String message);
        void onChannelOpened(int channelNumber);
        void onChannelClosed(int channelNumber);
        void onFatalError(String reason);
        void onMaxRetriesReached();
    }

    private static final int RELAY_CONNECT_TIMEOUT_MS = 8_000;
    private static final int CHANNEL_HANDSHAKE_TIMEOUT_MS = 10_000;
    private static final int COPY_BUFFER = 32 * 1024;
    private static final int MAX_REJECTED_CHANNELS = 10;

    private final RelayClient relayClient;
    private final int localPort;
    private final Listener listener;

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running;
    private final AtomicInteger channelCounter = new AtomicInteger();

    /** Активные туннели: нужно, чтобы close() мог их разбудить. */
    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

    /** Счётчик отклонённых попыток (нет сессии). */
    private final AtomicInteger rejectedChannels = new AtomicInteger(0);

    public LocalAdbBridge(RelayClient relayClient, int localPort, Listener listener) {
        this.relayClient = relayClient;
        this.localPort = localPort;
        this.listener = listener;
    }

    public void start() throws IOException {
        if (running) return;
        rejectedChannels.set(0);

        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), localPort), 50);
        this.serverSocket = ss;
        this.running = true;

        Thread t = new Thread(this::acceptLoop, "adb-bridge-accept");
        t.setDaemon(true);
        this.acceptThread = t;
        t.start();

        log("Локальный ADB-форвардер запущен на 127.0.0.1:" + localPort);
    }

    @Override
    public void close() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        // Разбудим все живые туннели, чтобы handleIncoming.join() не висел
        // до TCP-таймаута.
        for (Socket s : activeSockets) {
            closeSilently(s);
        }
        activeSockets.clear();

        Thread t = acceptThread;
        if (t != null) t.interrupt();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket local = serverSocket.accept();
                local.setTcpNoDelay(true);
                local.setKeepAlive(true);
                Thread handler = new Thread(() -> handleIncoming(local), "adb-bridge-conn");
                handler.setDaemon(true);
                handler.start();
            } catch (IOException e) {
                if (running) {
                    log("accept остановлен: " + e.getMessage());
                    if (listener != null) listener.onFatalError("ServerSocket: " + e.getMessage());
                }
                return;
            }
        }
    }

    private void handleIncoming(Socket local) {
        int channelNumber = channelCounter.incrementAndGet();
        Socket relay = null;
        try {
            String session = relayClient.getCurrentSession();
            if (session == null || session.isEmpty()) {
                log("Канал " + channelNumber + ": нет активной сессии, отклоняем.");
                closeSilently(local);

                int rejects = rejectedChannels.incrementAndGet();
                if (rejects >= MAX_REJECTED_CHANNELS) {
                    log("Превышено количество отклоненных попыток ("
                            + MAX_REJECTED_CHANNELS + "). Остановка моста.");
                    if (listener != null) listener.onMaxRetriesReached();
                    close();

                    // Принудительно отключаем adb, чтобы он перестал спамить.
                    new Thread(() -> {
                        try {
                            ProcessBuilder pb = new ProcessBuilder(
                                    "adb", "disconnect", "127.0.0.1:" + localPort);
                            pb.start().waitFor();
                        } catch (Exception ignored) {
                        }
                    }, "adb-bridge-force-disconnect").start();
                }
                return;
            }

            relay = new Socket();
            relay.connect(new InetSocketAddress(relayClient.getHost(), relayClient.getPort()),
                    RELAY_CONNECT_TIMEOUT_MS);
            relay.setTcpNoDelay(true);
            relay.setKeepAlive(true);

            // ---- handshake канала ----
            String msg = MessageUtil.openChannel(session, channelNumber).toString() + "\n";
            relay.getOutputStream().write(msg.getBytes(StandardCharsets.UTF_8));
            relay.getOutputStream().flush();

            relay.setSoTimeout(CHANNEL_HANDSHAKE_TIMEOUT_MS);
            String line;
            try {
                line = readLineRaw(relay.getInputStream());
            } catch (SocketTimeoutException ste) {
                log("Канал " + channelNumber + ": таймаут handshake.");
                closeSilently(local);
                closeSilently(relay);
                return;
            }
            relay.setSoTimeout(0);

            JSONObject resp = line == null ? null : MessageUtil.parse(line);
            String type = resp == null ? "" : MessageUtil.type(resp);

            if (!MessageUtil.T_CHANNEL_OK.equals(type)) {
                String reason = resp == null ? "empty response"
                        : MessageUtil.optString(resp, "reason", "unknown");
                log("Канал " + channelNumber + ": открыть не удалось — " + reason);
                closeSilently(local);
                closeSilently(relay);
                return;
            }

            // Канал действительно открыт — только теперь сбрасываем счётчик отказов.
            rejectedChannels.set(0);

            if (listener != null) listener.onChannelOpened(channelNumber);
            log("Канал " + channelNumber + " открыт (session=" + session + ").");

            // ---- pipe в две стороны ----
            Socket fRelay = relay;
            Socket fLocal = local;
            activeSockets.add(fRelay);
            activeSockets.add(fLocal);

            Thread t1 = new Thread(() -> copy(fLocal, fRelay), "adb->relay#" + channelNumber);
            Thread t2 = new Thread(() -> copy(fRelay, fLocal), "relay->adb#" + channelNumber);
            t1.setDaemon(true);
            t2.setDaemon(true);
            t1.start();
            t2.start();

            try {
                t1.join();
                t2.join();
            } catch (InterruptedException ie) {
                // Прерывание от close(): дальше finally закроет сокеты,
                // флаг прерывания восстанавливаем, чтобы вызывающий увидел.
                Thread.currentThread().interrupt();
            }
        } catch (IOException e) {
            log("Канал " + channelNumber + ": " + e.getMessage());
        } finally {
            if (relay != null) activeSockets.remove(relay);
            activeSockets.remove(local);
            closeSilently(local);
            closeSilently(relay);
            if (listener != null) listener.onChannelClosed(channelNumber);
            log("Канал " + channelNumber + " закрыт.");
        }
    }

    /**
     * Копирует данные из {@code from} в {@code to} до EOF и делает
     * {@code shutdownOutput()} на приёмнике.
     * <p>
     * ВАЖНО: {@code InputStream} не оборачиваем в try-with-resources и не закрываем —
     * закрытие входного потока сокета закрывает весь сокет (контракт Java),
     * что ломает half-close и может оборвать встречное направление.
     */
    private void copy(Socket from, Socket to) {
        byte[] buf = new byte[COPY_BUFFER];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try {
                to.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readLineRaw(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return buf.toString(StandardCharsets.UTF_8);
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    private static void closeSilently(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void log(String msg) {
        if (listener != null) listener.onLog(msg);
    }
}