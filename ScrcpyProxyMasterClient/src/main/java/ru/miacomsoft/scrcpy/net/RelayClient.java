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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

    /**
     * Слушатель событий для GUI.
     * <p>
     * Различайте два вида «конца»:
     * <ul>
     *   <li>{@link #onSessionEnded(String)} — сервер прислал {@code disconnected}:
     *       сессия закрыта, но relay-соединение живо. Реконнект не нужен;</li>
     *   <li>{@link #onConnectionLost(String)} — локальный {@code IOException} или
     *       ошибка отправки: связь с relay потеряна, нужно переподключаться.</li>
     * </ul>
     * Все колбэки вызываются из фонового потока чтения.
     */
    public interface Listener {
        void onRegistered();
        void onRegisterError(String reason);
        void onDevices(List<DeviceInfo> devices);
        void onDeviceListChanged();
        void onConnectPending();
        void onConnectOk(String session);
        void onConnectError(String reason);
        /** Сессия завершена на сервере. Relay-соединение при этом остаётся живым. */
        void onSessionEnded(String reason);
        /** Потеряна связь с relay (сокет закрыт, send упал). */
        void onConnectionLost(String reason);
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

    /**
     * Очереди ожидающих запросов. Протокол не возвращает requestId, поэтому
     * запросы одного типа сериализуются FIFO: следующий {@code list} уйдёт
     * только после ответа на предыдущий. Это надёжнее, чем один AtomicReference,
     * который терял future при перекрытии.
     */
    private final Object devicesLock = new Object();
    private final Deque<CompletableFuture<List<DeviceInfo>>> devicesQueue = new ArrayDeque<>();

    private final Object connectLock = new Object();
    private final Deque<CompletableFuture<String>> connectQueue = new ArrayDeque<>();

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
            closeQuietly("Регистрация не удалась: " + e.getMessage());
            throw new IOException("Регистрация не удалась: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        closeQuietly("Закрытие по запросу клиента");
    }

    private void closeQuietly(String reason) {
        if (!running) {
            // Всё равно приберём сокет, если он есть.
            try {
                if (socket != null) socket.close();
            } catch (IOException ignored) {
            }
            return;
        }
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        Thread t = readerThread;
        if (t != null) t.interrupt();

        // Завершаем все ожидающие Future, чтобы UI не висел до orTimeout(60s).
        completeAllFutures(new IOException(reason == null ? "closed" : reason));
    }

    // ------------------------------------------------------------------
    // Запросы к серверу
    // ------------------------------------------------------------------

    /**
     * Запрос списка устройств. Если в полёте уже есть такой запрос — новый
     * встанет в очередь и уйдёт после ответа на предыдущий. Future всегда
     * завершится: либо ответом, либо ошибкой, либо таймаутом.
     */
    public CompletableFuture<List<DeviceInfo>> requestDevices() {
        CompletableFuture<List<DeviceInfo>> f = new CompletableFuture<>();
        f.orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);

        synchronized (devicesLock) {
            devicesQueue.addLast(f);
            if (devicesQueue.size() == 1) {
                // первый в очереди — отправляем сразу
                send(MessageUtil.list());
            }
        }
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
        f.orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);

        synchronized (connectLock) {
            connectQueue.addLast(f);
            if (connectQueue.size() == 1) {
                send(MessageUtil.connect(target, pass));
            }
        }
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
                // Раньше сокет оставался открытым и reader висел на readLine().
                // Теперь закрываем и уведомляем listener через closeQuietly.
                closeQuietly("Ошибка отправки: " + e.getMessage());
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
            boolean wasRunning = running;
            closeQuietly(wasRunning ? "Соединение с сервером закрыто" : null);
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

                // Завершаем голову очереди и, если есть следующий, отправляем list.
                CompletableFuture<List<DeviceInfo>> next;
                synchronized (devicesLock) {
                    CompletableFuture<List<DeviceInfo>> f = devicesQueue.pollFirst();
                    if (f != null) f.complete(list);
                    next = devicesQueue.peekFirst();
                }
                if (next != null) {
                    send(MessageUtil.list());
                }

                if (listener != null) listener.onDevices(list);
            }
            case MessageUtil.T_DEVICE_LIST_CHANGED -> {
                if (listener != null) listener.onDeviceListChanged();
                // Авто-запрос devices не нужен: сервер присылает актуальный devices
                // после любого изменения состава (register_ok / register / remove).
                // Дублирующий list ломал очередь requestDevices.
            }
            case MessageUtil.T_CONNECT_PENDING -> {
                if (listener != null) listener.onConnectPending();
            }
            case MessageUtil.T_CONNECT_OK -> {
                String session = MessageUtil.optString(o, "session", "");
                currentSession.set(session);

                CompletableFuture<String> next;
                synchronized (connectLock) {
                    CompletableFuture<String> f = connectQueue.pollFirst();
                    if (f != null) f.complete(session);
                    next = connectQueue.peekFirst();
                }
                // Для оставшихся в очереди connect нужен новый target/pass —
                // повторно отправить нельзя. Поэтому завершаем их ошибкой.
                // На практике такого не бывает: UI модальный и не даёт
                // запустить второй connect параллельно.
                if (next != null) {
                    synchronized (connectLock) {
                        CompletableFuture<String> f;
                        while ((f = connectQueue.pollFirst()) != null) {
                            f.completeExceptionally(new IOException("another connect is already established"));
                        }
                    }
                }

                if (listener != null) listener.onConnectOk(session);
            }
            case MessageUtil.T_CONNECT_ERR -> {
                String reason = MessageUtil.optString(o, "reason", "unknown");

                CompletableFuture<String> next;
                synchronized (connectLock) {
                    CompletableFuture<String> f = connectQueue.pollFirst();
                    if (f != null) f.completeExceptionally(new IOException(reason));
                    next = connectQueue.peekFirst();
                }
                // Оставшиеся в очереди — тоже ошибка: мы не знаем, для какого
                // из них ответ; на практике очередь пуста.
                if (next != null) {
                    synchronized (connectLock) {
                        CompletableFuture<String> f;
                        while ((f = connectQueue.pollFirst()) != null) {
                            f.completeExceptionally(new IOException(reason));
                        }
                    }
                }

                if (listener != null) listener.onConnectError(reason);
            }
            case MessageUtil.T_DISCONNECTED -> {
                // Сессия завершена на сервере. Relay-соединение живое.
                currentSession.set(null);
                String reason = MessageUtil.optString(o, "reason", "");
                if (listener != null) listener.onSessionEnded(reason);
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

    /**
     * Завершает все pending futures с заданным исключением. Идемпотентно.
     */
    private void completeAllFutures(IOException error) {
        if (!registerFuture.isDone()) {
            registerFuture.completeExceptionally(error);
        }

        synchronized (devicesLock) {
            CompletableFuture<List<DeviceInfo>> f;
            while ((f = devicesQueue.pollFirst()) != null) {
                f.completeExceptionally(error);
            }
        }

        synchronized (connectLock) {
            CompletableFuture<String> f;
            while ((f = connectQueue.pollFirst()) != null) {
                f.completeExceptionally(error);
            }
        }

        if (listener != null) {
            listener.onConnectionLost(error.getMessage());
        }
    }
}