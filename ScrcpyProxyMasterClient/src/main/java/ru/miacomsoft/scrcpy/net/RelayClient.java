package ru.miacomsoft.scrcpy.net;

import org.json.JSONArray;
import org.json.JSONObject;
import ru.miacomsoft.scrcpy.util.MessageUtil;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Управляющее соединение Windows-клиента с relay-сервером.
 * <p>
 * Обязанности:
 * <ul>
 *   <li>регистрация ({@code register_win}) при подключении;</li>
 *   <li>синхронный запрос списка Android-устройств ({@code list} -> {@code devices});</li>
 *   <li>запрос подключения к устройству ({@code connect}) с ожиданием ответа
 *       (Android может ответить не сразу — сервер шлёт {@code connect_pending});</li>
 *   <li>обработка push-событий {@code device_list_changed};</li>
 *   <li>корректное завершение всех ожидающих Future при обрыве связи.</li>
 * </ul>
 * Data-канал для ADB этот класс НЕ открывает — этим занимается {@link LocalAdbBridge},
 * который использует {@link #getHost()}, {@link #getPort()} и {@link #getCurrentSession()}.
 */
public class RelayClient implements AutoCloseable {

    /** Слушатель событий для GUI. Все колбэки вызываются из фонового потока чтения. */
    public interface Listener {
        void onRegistered();
        void onRegisterError(String reason);
        void onDevices(List<DeviceInfo> devices);
        void onDeviceListChanged();
        void onConnectPending();
        void onConnectOk(String session);
        void onConnectError(String reason);
        void onDisconnectedFromServer(String reason);
    }

    /** Запись о Android-устройстве в списке сервера. */
    public static final class DeviceInfo {
        public final String name;
        public final boolean online;
        public final String info;

        public DeviceInfo(String name, boolean online, String info) {
            this.name = name;
            this.online = online;
            this.info = info == null ? "" : info;
        }

        @Override
        public String toString() {
            return name + (online ? "" : " (offline)");
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int REGISTER_TIMEOUT_SEC = 10;
    private static final int REQUEST_TIMEOUT_SEC = 60;

    private final String host;
    private final int port;
    private final String clientName;
    private final String clientPassword;
    private final Listener listener;

    private volatile Socket socket;
    private volatile BufferedWriter writer;
    private volatile Thread readerThread;
    private volatile boolean running = false;

    private final Object sendLock = new Object();

    private final CompletableFuture<Void> registerFuture = new CompletableFuture<>();
    private final AtomicReference<CompletableFuture<List<DeviceInfo>>> devicesFuture = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<String>> connectFuture = new AtomicReference<>();
    private final AtomicReference<String> currentSession = new AtomicReference<>();

    public RelayClient(String host, int port, String clientName, String clientPassword, Listener listener) {
        this.host = host;
        this.port = port;
        this.clientName = clientName;
        this.clientPassword = clientPassword;
        this.listener = listener;
    }

    // ------------------------------------------------------------------
    // Подключение / регистрация
    // ------------------------------------------------------------------

    /** Открывает TCP, запускает поток чтения и регистрируется. Бросает IOException при неудаче. */
    public void connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        this.socket = s;
        this.writer = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
        this.running = true;

        Thread t = new Thread(this::readerLoop, "relay-reader");
        t.setDaemon(true);
        this.readerThread = t;
        t.start();

        send(MessageUtil.registerWin(clientName, clientPassword));
        try {
            registerFuture.get(REGISTER_TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (Exception e) {
            closeQuietly();
            throw new IOException("Регистрация не удалась: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        Thread t = readerThread;
        if (t != null) t.interrupt();
    }

    // ------------------------------------------------------------------
    // Запросы к серверу
    // ------------------------------------------------------------------

    /** Запрос списка устройств. Ответ придёт либо в Future, либо в {@code listener.onDevices}. */
    public CompletableFuture<List<DeviceInfo>> requestDevices() {
        CompletableFuture<List<DeviceInfo>> f = new CompletableFuture<>();
        devicesFuture.set(f);
        send(MessageUtil.list());
        f.orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);
        return f;
    }

    /**
     * Запрос на подключение к устройству по имени + паролю.
     * Future резолвится сессией (String) когда сервер шлёт {@code connect_ok},
     * либо exceptionally при {@code connect_err} или по таймауту.
     * Промежуточный {@code connect_pending} транслируется в listener.
     */
    public CompletableFuture<String> requestConnect(String target, String pass) {
        CompletableFuture<String> f = new CompletableFuture<>();
        connectFuture.set(f);
        send(MessageUtil.connect(target, pass));
        f.orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);
        return f;
    }

    /** Разорвать активную сессию (если есть). */
    public void requestDisconnect() {
        String s = currentSession.getAndSet(null);
        if (s != null) {
            send(MessageUtil.disconnect(s));
        }
    }

    // ------------------------------------------------------------------
    // Геттеры
    // ------------------------------------------------------------------

    public boolean isConnected() {
        Socket s = socket;
        return running && s != null && !s.isClosed();
    }

    public String getCurrentSession() {
        return currentSession.get();
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    // ------------------------------------------------------------------
    // Отправка
    // ------------------------------------------------------------------

    private void send(JSONObject obj) {
        synchronized (sendLock) {
            BufferedWriter w = writer;
            if (w == null) return;
            try {
                w.write(obj.toString());
                w.write('\n');
                w.flush();
            } catch (IOException e) {
                scheduleDisconnect("Ошибка отправки: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    // Цикл чтения
    // ------------------------------------------------------------------

    private void readerLoop() {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (running && (line = r.readLine()) != null) {
                if (line.isEmpty()) continue;
                JSONObject o = MessageUtil.parse(line);
                if (o != null) {
                    try {
                        dispatch(o);
                    } catch (RuntimeException ignored) {
                        // Одно битое сообщение не должно валить поток.
                    }
                }
            }
        } catch (IOException ignored) {
            // штатное закрытие сокета
        } finally {
            scheduleDisconnect(running ? "Соединение с сервером закрыто" : null);
        }
    }

    private void dispatch(JSONObject o) {
        String type = MessageUtil.type(o);
        switch (type) {
            case MessageUtil.T_REGISTER_OK -> {
                registerFuture.complete(null);
                if (listener != null) listener.onRegistered();
            }
            case MessageUtil.T_REGISTER_ERR -> {
                String reason = MessageUtil.optString(o, "reason", "unknown");
                registerFuture.completeExceptionally(new IOException(reason));
                if (listener != null) listener.onRegisterError(reason);
            }
            case MessageUtil.T_DEVICES -> {
                List<DeviceInfo> list = parseDevices(o);
                CompletableFuture<List<DeviceInfo>> f = devicesFuture.getAndSet(null);
                if (f != null) f.complete(list);
                if (listener != null) listener.onDevices(list);
            }
            case MessageUtil.T_DEVICE_LIST_CHANGED -> {
                if (listener != null) listener.onDeviceListChanged();
                // Автоматически обновляем список — это дешёвый запрос.
                try {
                    requestDevices().exceptionally(ex -> null);
                } catch (RuntimeException ignored) {
                }
            }
            case MessageUtil.T_CONNECT_PENDING -> {
                if (listener != null) listener.onConnectPending();
            }
            case MessageUtil.T_CONNECT_OK -> {
                String session = MessageUtil.optString(o, "session", "");
                currentSession.set(session);
                CompletableFuture<String> f = connectFuture.getAndSet(null);
                if (f != null) f.complete(session);
                if (listener != null) listener.onConnectOk(session);
            }
            case MessageUtil.T_CONNECT_ERR -> {
                String reason = MessageUtil.optString(o, "reason", "unknown");
                CompletableFuture<String> f = connectFuture.getAndSet(null);
                if (f != null) f.completeExceptionally(new IOException(reason));
                if (listener != null) listener.onConnectError(reason);
            }
            case MessageUtil.T_DISCONNECTED -> {
                currentSession.set(null);
                String reason = MessageUtil.optString(o, "reason", "");
                if (listener != null) listener.onDisconnectedFromServer(reason);
            }
            default -> {
                // Неизвестные сообщения игнорируем — протокол расширяемый.
            }
        }
    }

    private List<DeviceInfo> parseDevices(JSONObject o) {
        List<DeviceInfo> result = new ArrayList<>();
        JSONArray arr = o.optJSONArray("devices");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject d = arr.optJSONObject(i);
                if (d == null) continue;
                String name = d.optString("name", "");
                boolean online = d.optBoolean("online", true);
                String info = d.optString("info", "");
                if (!name.isEmpty()) result.add(new DeviceInfo(name, online, info));
            }
        }
        return result;
    }

    /** Завершает все ожидающие Future и уведомляет listener об обрыве. */
    private void scheduleDisconnect(String reason) {
        if (!running) return;
        running = false;

        if (!registerFuture.isDone()) {
            registerFuture.completeExceptionally(new IOException("disconnected"));
        }
        CompletableFuture<List<DeviceInfo>> df = devicesFuture.getAndSet(null);
        if (df != null) df.completeExceptionally(new IOException("disconnected"));
        CompletableFuture<String> cf = connectFuture.getAndSet(null);
        if (cf != null) cf.completeExceptionally(new IOException("disconnected"));

        if (listener != null && reason != null) {
            listener.onDisconnectedFromServer(reason);
        }
    }
}