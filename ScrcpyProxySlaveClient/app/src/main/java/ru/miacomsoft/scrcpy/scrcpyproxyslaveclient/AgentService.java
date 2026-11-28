package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground-сервис Android-агента.
 * <p>
 * Совместимость Android 7..13 и Android 14+ (FGS-тип connectedDevice,
 * CHANGE_NETWORK_STATE — см. манифест) — без изменений.
 * <p>
 * <b>Изменения для Android 15:</b>
 * <ul>
 *   <li>Сокеты до relay создаются через {@link #openSocketToRelay(int)},
 *       который явно привязывает сокет к подходящей {@link Network} через
 *       {@link Network#bindSocket(Socket)}. На Android 15 изменилась логика
 *       выбора default network при наличии WiFi «без интернета»: без явной
 *       привязки SYN уходит в мобильную сеть, где приватный IP relay
 *       недостижим, и {@code connect()} висит до таймаута.</li>
 *   <li>Host резолвится в список {@link InetAddress} — пробуем IPv4 и IPv6
 *       последовательно. Это закрывает случай, когда Android 15 предпочитает
 *       IPv6, а relay слушает только IPv4.</li>
 *   <li>Логируется класс исключения ({@link SocketTimeoutException},
 *       {@link ConnectException}, {@link UnknownHostException}) — по
 *       {@code adb logcat -s AgentService:*} сразу видна реальная причина.</li>
 * </ul>
 */
public class AgentService extends Service {

    private static final String TAG = "AgentService";

    public static final String ACTION_START = "ru.miacomsoft.scrcpy.START";
    public static final String ACTION_STOP  = "ru.miacomsoft.scrcpy.STOP";

    /** Таймаут одного TCP-connect к relay, мс. */
    private static final int RELAY_CONNECT_TIMEOUT_MS = 8000;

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
    private ConnectivityManager connectivityManager;

    private final ThreadPoolExecutor channelPool = new ThreadPoolExecutor(
            2, 8,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "agent-channel");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    private volatile boolean running = false;
    private volatile Thread workerThread;

    private volatile Socket controlSocket;
    private volatile BufferedWriter controlOut;
    private volatile BufferedReader controlIn;
    private final Object controlWriteLock = new Object();

    private final Map<String, Set<Socket>> sessionChannels = new ConcurrentHashMap<>();
    private final Map<String, String> pendingRequests = new ConcurrentHashMap<>();

    private volatile boolean registrationBlocked = false;
    private volatile String registrationErrorReason = null;

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = AgentPreferences.of(this);
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        AgentNotifier.ensureChannels(this);
        if (!AgentNotifier.startForegroundDisconnected(this)) {
            Log.e(TAG, "onCreate: startForegroundDisconnected failed; stopping service");
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_START.equals(action)) {
            prefs.setAutoConnect(true);
            registrationBlocked = false;
            registrationErrorReason = null;
            if (!AgentNotifier.startForegroundConnecting(this,
                    prefs.getRelayHost(), prefs.getRelayPort())) {
                Log.e(TAG, "ACTION_START: cannot enter foreground; aborting");
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            startWork();
            return START_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            prefs.setAutoConnect(false);
            if (running) {
                stopWork("user_stop");
            } else {
                AgentNotifier.startForegroundDisconnected(this);
            }
            stopForegroundCompat();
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

            AgentNotifier.startForegroundDisconnected(this);
            if (session != null) AgentNotifier.cancelConnRequest(this, session);
            stopForegroundCompat();
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (prefs.isAutoConnect() && prefs.isConfigured()) {
            if (!AgentNotifier.startForegroundConnecting(this,
                    prefs.getRelayHost(), prefs.getRelayPort())) {
                Log.e(TAG, "onStartCommand default: cannot enter foreground; aborting");
                stopSelf(startId);
                return START_NOT_STICKY;
            }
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
        if (!AgentNotifier.startForegroundConnecting(this,
                prefs.getRelayHost(), prefs.getRelayPort())) {
            Log.e(TAG, "startWork: cannot enter foreground; aborting");
            notifyStatus(Status.ERROR, "Не удалось запустить foreground-сервис");
            return;
        }
        running = true;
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
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "stopForeground failed: " + e.getMessage(), e);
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
            } catch (SocketTimeoutException e) {
                // Самая частая причина «не подключается» на Android 15:
                // SYN ушёл в неправильную сеть / ответ не пришёл.
                Log.w(TAG, "connection error: TIMEOUT connecting to "
                        + prefs.getRelayHost() + ":" + prefs.getRelayPort(), e);
            } catch (ConnectException e) {
                Log.w(TAG, "connection error: CONNECTION REFUSED to "
                        + prefs.getRelayHost() + ":" + prefs.getRelayPort()
                        + " — relay не слушает порт или блокирует", e);
            } catch (NoRouteToHostException e) {
                Log.w(TAG, "connection error: NO ROUTE TO HOST "
                        + prefs.getRelayHost() + ":" + prefs.getRelayPort(), e);
            } catch (UnknownHostException e) {
                Log.w(TAG, "connection error: UNKNOWN HOST "
                        + prefs.getRelayHost(), e);
            } catch (IOException e) {
                Log.w(TAG, "connection error: IO " + e.getClass().getSimpleName()
                        + ": " + e.getMessage(), e);
            } catch (RuntimeException e) {
                Log.e(TAG, "connection loop failure", e);
            } finally {
                closeControlOnly();
                closeAllSessionChannels();
                pendingRequests.clear();
                AgentNotifier.cancelAllRequests(this);
            }

            if (!running) break;
            if (registerRejected) {
                registrationBlocked = true;
                running = false;
                AgentNotifier.startForegroundDisconnected(this);
                notifyStatus(Status.ERROR,
                        "Регистрация отклонена: " + registrationErrorReason);
                return;
            }

            int delay = Math.min(30, 5 * (1 << Math.min(attempt, 3)));
            attempt++;
            if (!AgentNotifier.startForegroundConnecting(this,
                    prefs.getRelayHost(), prefs.getRelayPort())) {
                Log.e(TAG, "connectionLoop: cannot re-enter foreground; aborting");
                running = false;
                break;
            }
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
            if (!registrationBlocked) {
                notifyStatus(Status.DISCONNECTED, null);
            }
        }
    }

    private boolean doConnectAndRead() throws IOException {
        Socket s = openSocketToRelay(RELAY_CONNECT_TIMEOUT_MS);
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
                if (!AgentNotifier.startForegroundConnected(this,
                        prefs.getRelayHost() + ":" + prefs.getRelayPort())) {
                    Log.w(TAG, "startForegroundConnected failed; keeping old notification");
                }
                notifyStatus(Status.CONNECTED,
                        prefs.getRelayHost() + ":" + prefs.getRelayPort());
                Log.i(TAG, "registered as '" + prefs.getDeviceName() + "'");
                break;
            }
            if (AgentProtocol.T_REGISTER_ERR.equals(t)) {
                String reason = AgentProtocol.optString(m, "reason", "unknown");
                registrationErrorReason = reason;
                notifyStatus(Status.ERROR, "register_err: " + reason);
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
    }

    // ==================================================================
    // ★ НОВОЕ: подключение с явной привязкой к сети (лечение Android 15)
    // ==================================================================

    /**
     * Создаёт TCP-сокет до relay и подключается.
     * <p>
     * Ключевое отличие от «просто new Socket().connect(...)»:
     * <ol>
     *   <li>Host резолвится в список {@link InetAddress} (IPv4 и IPv6).</li>
     *   <li>Выбирается подходящая {@link Network} через {@link ConnectivityManager}
     *       с приоритетом WiFi/Ethernet (у них есть маршрут в приватные подсети),
     *       mobile — fallback.</li>
     *   <li>Сокет явно привязывается к сети через {@link Network#bindSocket(Socket)}
     *       <b>до</b> {@code connect()} — тогда SYN уходит через нужный интерфейс
     *       независимо от того, какую сеть Android 15 назначил дефолтной.</li>
     *   <li>Если все адреса на всех сетях отвалились — бросаем последнее
     *       исключение, чтобы caller залогировал точную причину.</li>
     * </ol>
     * Работает и на Android 7..14: там тоже есть {@link ConnectivityManager},
     * а если он вернул {@code null}/пусто — сокет создаётся «как раньше»,
     * поведение идентично старой версии кода.
     */
    private Socket openSocketToRelay(int timeoutMs) throws IOException {
        String host = prefs.getRelayHost();
        int port = prefs.getRelayPort();

        // 1) Резолвим host → массив адресов. UnknownHostException вылетит наверх.
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException(host);
        }

        // 2) Находим сети, к которым можно привязаться. Порядок важен:
        //    WiFi/Ethernet первыми — у них обычно есть маршрут в приватные подсети.
        List<Network> candidateNetworks = findCandidateNetworks();

        IOException lastError = null;
        boolean anyNetworkBound = false;

        // 3) Перебираем (сеть × адрес). Если сетей нет — одна «пустая» итерация
        //    без bindSocket() (эквивалент старого поведения).
        Iterable<Network> networksToTry =
                candidateNetworks.isEmpty() ? List.of((Network) null) : candidateNetworks;

        for (Network net : networksToTry) {
            for (InetAddress addr : addresses) {
                Socket sock = new Socket();
                try {
                    if (net != null) {
                        try {
                            net.bindSocket(sock);
                            anyNetworkBound = true;
                        } catch (IOException bindEx) {
                            // Сеть могла «умереть» между getAllNetworks и bindSocket.
                            // Пробуем следующую сеть.
                            Log.w(TAG, "bindSocket failed for net=" + net
                                    + ": " + bindEx.getMessage());
                            closeSilently(sock);
                            lastError = bindEx;
                            continue;
                        }
                    }

                    InetSocketAddress target = new InetSocketAddress(addr, port);
                    sock.connect(target, timeoutMs);

                    Log.i(TAG, "connected to relay " + host + ":" + port
                            + " via addr=" + addr.getHostAddress()
                            + (net != null ? (" net=" + describeNetwork(net)) : " (no bind)")
                            + " timeoutMs=" + timeoutMs);
                    return sock;
                } catch (IOException e) {
                    lastError = e;
                    Log.w(TAG, "connect attempt failed: addr="
                            + addr.getHostAddress()
                            + (net != null ? (" net=" + describeNetwork(net)) : " (no bind)")
                            + " -> " + e.getClass().getSimpleName()
                            + ": " + e.getMessage());
                    closeSilently(sock);
                    // продолжаем со следующим адресом / сетью
                }
            }
        }

        if (lastError != null) throw lastError;
        throw new IOException("connect failed: no candidate (host=" + host
                + ", boundAnyNetwork=" + anyNetworkBound + ")");
    }

    /**
     * Возвращает список сетей для привязки в порядке приоритета:
     * <ol>
     *   <li>WiFi/Ethernet с INTERNET — лучший вариант для приватного relay;</li>
     *   <li>любая сеть с INTERNET (в т.ч. mobile) — fallback.</li>
     * </ol>
     * Пустой список — привязку не делаем (ведёт себя как старый код).
     */
    private List<Network> findCandidateNetworks() {
        List<Network> preferred = new ArrayList<>();
        List<Network> fallback = new ArrayList<>();
        if (connectivityManager == null) return preferred;

        try {
            for (Network net : connectivityManager.getAllNetworks()) {
                NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(net);
                if (caps == null) continue;
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;

                boolean isLanLike =
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                                && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB));

                if (isLanLike) preferred.add(net);
                else fallback.add(net);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "findCandidateNetworks failed: " + e.getMessage());
        }

        List<Network> result = new ArrayList<>(preferred.size() + fallback.size());
        result.addAll(preferred);
        result.addAll(fallback);
        return result;
    }

    private String describeNetwork(Network net) {
        if (connectivityManager == null || net == null) return "?";
        NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(net);
        if (caps == null) return net.toString();
        StringBuilder sb = new StringBuilder();
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sb.append("WIFI");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sb.append("ETH");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sb.append("CELL");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sb.append("VPN");
        else sb.append("OTHER");
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            sb.append("(not-validated)");
        }
        return sb.toString();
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

                try {
                    channelPool.execute(() -> {
                        try {
                            openDataChannel(session, channel);
                        } catch (Throwable th) {
                            Log.e(TAG, "openDataChannel failed s=" + session
                                    + " ch=" + channel, th);
                        }
                    });
                } catch (RejectedExecutionException rex) {
                    Log.w(TAG, "channel pool overloaded, s=" + session + " ch=" + channel);
                }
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
        String previousFrom = pendingRequests.remove(session);
        AgentNotifier.cancelConnRequest(this, session);
        if (previousFrom == null) {
            Log.i(TAG, "conn_request_ack skip (unknown or duplicate) session=" + session);
            return;
        }
        boolean sent = sendControl(AgentProtocol.connRequestAck(session, allow));
        Log.i(TAG, "conn_request_ack session=" + session
                + " allow=" + allow + " sent=" + sent + " from=" + from);
    }

    // ------------------------------------------------------------------
    // Data-канал
    // ------------------------------------------------------------------

    private void openDataChannel(String session, int channel) {
        Socket relayData = null;
        Socket adbd = null;
        try {
            // ★ Используем ту же привязку к сети, что и control-соединение.
            relayData = openSocketToRelay(RELAY_CONNECT_TIMEOUT_MS);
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

            try {
                adbd = new Socket("127.0.0.1", prefs.getLocalAdbdPort());
            } catch (ConnectException ce) {
                Log.w(TAG, "adbd connect failed: " + ce.getMessage());
                notifyStatus(Status.ERROR,
                        getString(R.string.diag_adbd_not_listening, prefs.getLocalAdbdPort()));
                closeSilently(relayData);
                return;
            }
            adbd.setTcpNoDelay(true);
            adbd.setKeepAlive(true);

            Set<Socket> set = sessionChannels.computeIfAbsent(
                    session, k -> ConcurrentHashMap.newKeySet());
            set.add(relayData);
            set.add(adbd);

            if (sessionChannels.get(session) != set) {
                closeSilently(relayData);
                closeSilently(adbd);
                set.remove(relayData);
                set.remove(adbd);
                Log.w(TAG, "channel race: session=" + session
                        + " ch=" + channel + " closed concurrently");
                return;
            }

            Log.i(TAG, "channel open session=" + session + " ch=" + channel);
            pipeBoth(relayData, adbd, session, channel);
        } catch (SocketTimeoutException e) {
            Log.w(TAG, "data channel TIMEOUT: session=" + session + " ch=" + channel, e);
            closeSilently(relayData);
            closeSilently(adbd);
        } catch (IOException e) {
            Log.w(TAG, "data channel failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
            closeSilently(relayData);
            closeSilently(adbd);
        }
    }

    private void pipeBoth(Socket a, Socket b, String session, int channel) {
        final AtomicInteger done = new AtomicInteger(0);
        final Runnable finish = () -> {
            if (done.incrementAndGet() == 2) {
                closeSilently(a);
                closeSilently(b);
                Set<Socket> set = sessionChannels.get(session);
                if (set != null) {
                    set.remove(a);
                    set.remove(b);
                }
                Log.i(TAG, "channel closed session=" + session + " ch=" + channel);
            }
        };

        Thread t1 = new Thread(() -> {
            try { copy(a, b); } finally { finish.run(); }
        }, "ch-" + channel + "-a2b");
        Thread t2 = new Thread(() -> {
            try { copy(b, a); } finally { finish.run(); }
        }, "ch-" + channel + "-b2a");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
    }

    private void copy(Socket from, Socket to) {
        byte[] buf = new byte[32 * 1024];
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
            if (b == '\n') return buf.toString("UTF-8");
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString("UTF-8");
    }

    // ------------------------------------------------------------------
    // Закрытие сокетов
    // ------------------------------------------------------------------

    private void closeControlOnly() {
        Socket s;
        synchronized (controlWriteLock) {
            s = controlSocket;
            controlSocket = null;
            controlOut = null;
            controlIn = null;
        }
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
                Socket s = controlSocket;
                controlSocket = null;
                controlOut = null;
                controlIn = null;
                closeSilently(s);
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