package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground-сервис Android-агента.
 */
public class AgentService extends Service {

    private static final String TAG = "AgentService";

    public static final String ACTION_START = "ru.miacomsoft.scrcpy.START";
    public static final String ACTION_STOP  = "ru.miacomsoft.scrcpy.STOP";

    public enum Status { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

    public interface StatusListener {
        void onStatus(Status status, String detail);
    }

    private static volatile StatusListener sListener;

    public static void setStatusListener(StatusListener l) {
        sListener = l;
    }

    // ------------------------------------------------------------------
    // Состояние
    // ------------------------------------------------------------------

    private AgentPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService channelPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent-channel");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = false;
    private volatile Thread workerThread;

    private volatile Socket controlSocket;
    private volatile BufferedWriter controlOut;
    private volatile BufferedReader controlIn;
    private final Object controlWriteLock = new Object();

    private final Map<String, Set<Socket>> sessionChannels = new ConcurrentHashMap<>();
    private final Map<String, String> pendingRequests = new ConcurrentHashMap<>();

    /** Установлен, если регистрация отклонена по постоянной причине — блокирует ретраи. */
    private volatile boolean registrationBlocked = false;
    private volatile String registrationErrorReason = null;

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = AgentPreferences.of(this);
        AgentNotifier.ensureChannels(this);
        AgentNotifier.startForegroundDisconnected(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_START.equals(action)) {
            prefs.setAutoConnect(true);
            registrationBlocked = false;
            registrationErrorReason = null;
            // startForeground уже вызван в onCreate, но на случай рестарта —
            // гарантируем foreground-состояние перед фоновой работой.
            AgentNotifier.startForegroundConnecting(this, prefs.getRelayHost(), prefs.getRelayPort());
            startWork();
            return START_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            // Контракт startForegroundService(): сервис обязан вызвать startForeground() до stopSelf().
            // Если сервис запущен впервые через этот action (startForegroundService), onCreate
            // уже вызвал startForegroundDisconnected — этого достаточно. Дополнительно
            // гарантируем, что состояние foreground установлено, чтобы не поймать
            // RemoteServiceException на API 26+.
            prefs.setAutoConnect(false);
            if (running) {
                stopWork("user_stop");
                stopForegroundCompat();
            } else {
                // Сервис стартовал ради action, работы нет — быстро выходим,
                // не забывая сохранить корректное foreground-состояние.
                AgentNotifier.startForegroundDisconnected(this);
                stopForegroundCompat();
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        if (AgentNotifier.ACTION_CONN_ACK.equals(action)) {
            String session = intent.getStringExtra(AgentNotifier.EXTRA_SESSION);
            boolean allow = intent.getBooleanExtra(AgentNotifier.EXTRA_ALLOW, false);
            String from = intent.getStringExtra(AgentNotifier.EXTRA_FROM);

            if (running && controlOut != null) {
                handleConnAck(session, allow, from);
                return START_STICKY;
            }

            // Сервис не работает — отвечать некуда. Удовлетворяем контракт
            // foreground-сервиса, отменяем уведомление и выходим.
            AgentNotifier.startForegroundDisconnected(this);
            if (session != null) AgentNotifier.cancelConnRequest(this, session);
            stopForegroundCompat();
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (prefs.isAutoConnect() && prefs.isConfigured()) {
            AgentNotifier.startForegroundConnecting(this, prefs.getRelayHost(), prefs.getRelayPort());
            startWork();
            return START_STICKY;
        }
        AgentNotifier.startForegroundDisconnected(this);
        stopForegroundCompat();
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopWork("service_destroy");
        channelPool.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Старт / стоп работы
    // ------------------------------------------------------------------

    private synchronized void startWork() {
        if (running) return;
        if (!prefs.isConfigured()) {
            notifyStatus(Status.ERROR, "Настройки не заполнены");
            return;
        }
        if (registrationBlocked) {
            notifyStatus(Status.ERROR, "Регистрация отклонена: " + registrationErrorReason);
            return;
        }
        running = true;
        AgentNotifier.startForegroundConnecting(this, prefs.getRelayHost(), prefs.getRelayPort());
        notifyStatus(Status.CONNECTING, prefs.getRelayHost() + ":" + prefs.getRelayPort());

        Thread t = new Thread(this::connectionLoop, "agent-worker");
        t.setDaemon(true);
        workerThread = t;
        t.start();
    }

    private synchronized void stopWork(String reason) {
        if (!running) return;
        running = false;
        Thread t = workerThread;
        workerThread = null;
        if (t != null) t.interrupt();

        closeAllSockets();
        AgentNotifier.cancelAllRequests(this);
        AgentNotifier.startForegroundDisconnected(this);
        notifyStatus(Status.DISCONNECTED, reason);
        Log.i(TAG, "stopWork: " + reason);
    }

    private void stopForegroundCompat() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    // ------------------------------------------------------------------
    // Основной цикл соединения
    // ------------------------------------------------------------------

    private void connectionLoop() {
        int attempt = 0;
        while (running) {
            boolean registerRejected = false;
            try {
                registerRejected = doConnectAndRead();
                attempt = 0;
            } catch (IOException e) {
                Log.w(TAG, "connection error: " + e.getMessage());
            } catch (RuntimeException e) {
                // Одна ошибка обработки не должна убивать worker.
                Log.e(TAG, "connection loop failure", e);
            } finally {
                closeControlOnly();
                // При обрыве control-соединения старые data-каналы и pending-запросы
                // больше не актуальны — чистим, чтобы не копить сокеты и уведомления.
                closeAllSessionChannels();
                pendingRequests.clear();
                AgentNotifier.cancelAllRequests(this);
            }

            if (!running) break;
            if (registerRejected) {
                // Постоянная ошибка регистрации: нет смысла переподключаться.
                registrationBlocked = true;
                running = false;
                AgentNotifier.startForegroundDisconnected(this);
                notifyStatus(Status.ERROR,
                        "Регистрация отклонена: " + registrationErrorReason);
                return;
            }

            int delay = Math.min(30, 5 * (1 << Math.min(attempt, 3)));
            attempt++;
            AgentNotifier.startForegroundConnecting(this, prefs.getRelayHost(), prefs.getRelayPort());
            notifyStatus(Status.CONNECTING, "Переподключение через " + delay + " с");
            try {
                Thread.sleep(delay * 1000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!running) {
            AgentNotifier.startForegroundDisconnected(this);
            // Не затираем ERROR, если он уже выставлен (например, регистрация отклонена).
            if (!registrationBlocked) {
                notifyStatus(Status.DISCONNECTED, null);
            }
        }
    }

    /**
     * Открывает control-соединение, регистрируется и читает сообщения.
     *
     * @return {@code true}, если регистрация отклонена по постоянной причине
     *         (не нужно ретраить); {@code false} — обычный конец/обрыв.
     */
    private boolean doConnectAndRead() throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(prefs.getRelayHost(), prefs.getRelayPort()), 8000);
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);

            BufferedWriter out = new BufferedWriter(
                    new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));

            this.controlSocket = s;
            this.controlOut = out;
            this.controlIn = in;

            sendControl(AgentProtocol.registerAndroid(prefs.getDeviceName(), prefs.getDevicePassword()));

            String line;
            while (running && (line = in.readLine()) != null) {
                JSONObject m = AgentProtocol.parse(line);
                if (m == null) continue;
                String t = AgentProtocol.type(m);
                if (AgentProtocol.T_REGISTER_OK.equals(t)) {
                    AgentNotifier.startForegroundConnected(this,
                            prefs.getRelayHost() + ":" + prefs.getRelayPort());
                    notifyStatus(Status.CONNECTED,
                            prefs.getRelayHost() + ":" + prefs.getRelayPort());
                    Log.i(TAG, "registered as '" + prefs.getDeviceName() + "'");
                    break;
                }
                if (AgentProtocol.T_REGISTER_ERR.equals(t)) {
                    String reason = AgentProtocol.optString(m, "reason", "unknown");
                    registrationErrorReason = reason;
                    notifyStatus(Status.ERROR, "register_err: " + reason);
                    // Постоянные причины: неверный пароль, слабый пароль, отказ регистрации.
                    // Повторные попытки бессмысленны — нужно вмешательство пользователя.
                    boolean permanent =
                            "wrong_password".equals(reason)
                                    || "weak_password".equals(reason)
                                    || "register_failed".equals(reason)
                                    || "empty_name_or_pass".equals(reason)
                                    || "duplicate_registration".equals(reason)
                                    || "unknown_register_type".equals(reason);
                    if (permanent) {
                        closeControlOnly();
                        return true;
                    }
                    throw new IOException("register_err: " + reason);
                }
            }
            if (!running) return false;
            if (this.controlIn == null) throw new IOException("control closed");

            // Важно: читаем через локальную переменную `in`, а не через поле controlIn.
            // stopWork() может занулить поле из другого потока — это приводило к NPE.
            while (running && (line = in.readLine()) != null) {
                JSONObject m = AgentProtocol.parse(line);
                if (m == null) continue;
                try {
                    handleControlMessage(m);
                } catch (RuntimeException e) {
                    Log.e(TAG, "handleControlMessage failed: " + e, e);
                }
            }
            return false;
        } finally {
            // Сокет закроем в closeControlOnly() из connectionLoop.finally,
            // но если сюда пришли раньше (например, register_err permanent) —
            // он уже закрыт closeControlOnly() явно.
        }
    }

    // ------------------------------------------------------------------
    // Обработка control-сообщений
    // ------------------------------------------------------------------

    private void handleControlMessage(JSONObject m) {
        String t = AgentProtocol.type(m);
        switch (t) {
            case AgentProtocol.T_CONN_REQUEST -> {
                String session = AgentProtocol.optString(m, "session", "");
                String from    = AgentProtocol.optString(m, "from", "");
                if (session.isEmpty()) return;

                pendingRequests.put(session, from);

                if (prefs.isAutoApprove()) {
                    Log.i(TAG, "conn_request auto-approved session=" + session + " from=" + from);
                    handleConnAck(session, true, from);
                } else {
                    AgentNotifier.showConnRequest(this, session, from);
                    Log.i(TAG, "conn_request session=" + session + " from=" + from);
                }
            }
            case AgentProtocol.T_CHANNEL_REQUEST -> {
                String session = AgentProtocol.optString(m, "session", "");
                int channel    = AgentProtocol.optInt(m, "channel", -1);
                if (session.isEmpty() || channel < 0) return;
                channelPool.submit(() -> openDataChannel(session, channel));
            }
            case AgentProtocol.T_SESSION_CLOSED -> {
                String session = AgentProtocol.optString(m, "session", "");
                if (!session.isEmpty()) {
                    pendingRequests.remove(session);
                    AgentNotifier.cancelConnRequest(this, session);
                    closeSessionChannels(session);
                    if (session.equals(prefs.getLastSession())) prefs.setLastSession("");
                }
            }
            case AgentProtocol.T_ERROR -> {
                Log.w(TAG, "server error: " + AgentProtocol.optString(m, "reason", ""));
            }
            default -> Log.d(TAG, "unhandled control msg: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Ответ на conn_request
    // ------------------------------------------------------------------

    private void handleConnAck(String session, boolean allow, String from) {
        if (session == null || session.isEmpty()) return;
        pendingRequests.remove(session);
        AgentNotifier.cancelConnRequest(this, session);
        boolean sent = sendControl(AgentProtocol.connRequestAck(session, allow));
        Log.i(TAG, "conn_request_ack session=" + session + " allow=" + allow + " sent=" + sent + " from=" + from);
    }

    // ------------------------------------------------------------------
    // Data-канал
    // ------------------------------------------------------------------

    private void openDataChannel(String session, int channel) {
        Socket relayData = null;
        Socket adbd = null;
        try {
            relayData = new Socket();
            relayData.connect(new InetSocketAddress(prefs.getRelayHost(), prefs.getRelayPort()), 8000);
            relayData.setTcpNoDelay(true);
            relayData.setKeepAlive(true);

            String msg = AgentProtocol.openChannel(session, channel).toString() + "\n";
            relayData.getOutputStream().write(msg.getBytes(StandardCharsets.UTF_8));
            relayData.getOutputStream().flush();

            relayData.setSoTimeout(10_000);
            String line = readLineRaw(relayData.getInputStream());
            relayData.setSoTimeout(0);

            JSONObject resp = AgentProtocol.parse(line);
            if (resp == null || !AgentProtocol.T_CHANNEL_OK.equals(AgentProtocol.type(resp))) {
                String reason = resp == null ? "empty" : AgentProtocol.optString(resp, "reason", "?");
                Log.w(TAG, "channel_err session=" + session + " ch=" + channel + " reason=" + reason);
                closeSilently(relayData);
                return;
            }

            adbd = new Socket("127.0.0.1", prefs.getLocalAdbdPort());
            adbd.setTcpNoDelay(true);
            adbd.setKeepAlive(true);

            sessionChannels.computeIfAbsent(session, k -> ConcurrentHashMap.newKeySet()).add(relayData);
            sessionChannels.get(session).add(adbd);

            Log.i(TAG, "channel open session=" + session + " ch=" + channel);
            pipeBoth(relayData, adbd, session, channel);
        } catch (IOException e) {
            Log.w(TAG, "data channel failed: " + e.getMessage());
            closeSilently(relayData);
            closeSilently(adbd);
        }
    }

    private void pipeBoth(Socket a, Socket b, String session, int channel) {
        Thread t1 = new Thread(() -> copy(a, b), "ch-" + channel + "-a2b");
        Thread t2 = new Thread(() -> copy(b, a), "ch-" + channel + "-b2a");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
        try {
            t1.join();
            t2.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeSilently(a);
        closeSilently(b);
        Set<Socket> set = sessionChannels.get(session);
        if (set != null) {
            set.remove(a);
            set.remove(b);
        }
        Log.i(TAG, "channel closed session=" + session + " ch=" + channel);
    }

    private void copy(Socket from, Socket to) {
        byte[] buf = new byte[32 * 1024];
        try {
            // InputStream не закрываем (закрытие входного потока сокета закрывает
            // весь сокет и ломает half-close). После EOF — только shutdownOutput().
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

    /**
     * Читает строку побайтово до \n. Не использует буферизацию,
     * чтобы не "съесть" первые байты ADB-протокола.
     */
    private static String readLineRaw(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return buf.toString("UTF-8");
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString("UTF-8");
    }

    // ------------------------------------------------------------------
    // Закрытие сокетов
    // ------------------------------------------------------------------

    private void closeControlOnly() {
        Socket s = controlSocket;
        controlSocket = null;
        controlOut = null;
        controlIn = null;
        closeSilently(s);
    }

    private void closeAllSockets() {
        closeControlOnly();
        closeAllSessionChannels();
        pendingRequests.clear();
    }

    private void closeAllSessionChannels() {
        for (Map.Entry<String, Set<Socket>> e : sessionChannels.entrySet()) {
            for (Socket s : e.getValue()) {
                closeSilently(s);
            }
        }
        sessionChannels.clear();
    }

    private void closeSessionChannels(String session) {
        Set<Socket> set = sessionChannels.remove(session);
        if (set != null) {
            for (Socket s : set) closeSilently(s);
        }
    }

    private static void closeSilently(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Отправка в control
    // ------------------------------------------------------------------

    private boolean sendControl(JSONObject obj) {
        if (obj == null) return false;
        synchronized (controlWriteLock) {
            BufferedWriter w = controlOut;
            if (w == null) return false;
            try {
                w.write(obj.toString());
                w.write('\n');
                w.flush();
                return true;
            } catch (IOException e) {
                Log.w(TAG, "sendControl failed: " + e.getMessage());
                closeControlOnly();
                return false;
            }
        }
    }

    // ------------------------------------------------------------------
    // Статус в UI
    // ------------------------------------------------------------------

    private void notifyStatus(Status status, String detail) {
        StatusListener l = sListener;
        if (l == null) return;
        mainHandler.post(() -> l.onStatus(status, detail));
    }

    // ------------------------------------------------------------------
    // Утилиты для внешнего запуска
    // ------------------------------------------------------------------

    public static void requestStart(Context ctx) {
        Intent i = new Intent(ctx, AgentService.class);
        i.setAction(ACTION_START);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void requestStop(Context ctx) {
        Intent i = new Intent(ctx, AgentService.class);
        i.setAction(ACTION_STOP);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }
}