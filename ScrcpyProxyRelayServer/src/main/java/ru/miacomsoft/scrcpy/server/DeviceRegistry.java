package ru.miacomsoft.scrcpy.server;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe реестр активных подключений.
 * <p>
 * Ключи:
 * <ul>
 *   <li>Android — по имени устройства (оно уникально на сервере);</li>
 *   <li>Windows — по имени клиента;</li>
 *   <li>Session — по sessionId.</li>
 * </ul>
 * Все операции короткие. Сетевые вызовы (send, close) выполняются <b>вне</b>
 * synchronized-блоков и вне любых локов реестра.
 */
public final class DeviceRegistry {

    /** Колбэки для RelayServer. Вызываются вне локов. */
    public interface Listener {
        void onAndroidRegistered(RegisteredAndroid a);
        void onAndroidRemoved(RegisteredAndroid a);
        void onWindowsRegistered(RegisteredWindows w);
        void onWindowsRemoved(RegisteredWindows w);
        void onSessionCreated(Session s);
        void onSessionRemoved(Session s);
    }

    private final Map<String, RegisteredAndroid> androids = new ConcurrentHashMap<>();
    private final Map<String, RegisteredWindows> windows = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sessionCounter = new AtomicLong(0);

    private volatile Listener listener;

    public void setListener(Listener l) {
        this.listener = l;
    }

    // ==================================================================
    // Android
    // ==================================================================

    /**
     * Регистрирует Android-устройство. Если под тем же именем уже кто-то
     * есть — старый экземпляр выкидывается, все его сессии закрываются,
     * а возвращается он вызывающему (чтобы тот отправил «занято» или закрыл сокет).
     */
    public RegisteredAndroid registerAndroid(String name, String passHash, ControlConnection control) {
        RegisteredAndroid fresh = new RegisteredAndroid(name, passHash, control);
        RegisteredAndroid previous = androids.put(name, fresh);
        if (previous != null) {
            // Чистим предыдущий: закрываем все сессии и control.
            cleanupAndroid(previous, "duplicate_registration");
            Listener l = listener;
            if (l != null) l.onAndroidRemoved(previous);
        }
        Listener l = listener;
        if (l != null) l.onAndroidRegistered(fresh);
        return previous;
    }

    public RegisteredAndroid findAndroid(String name) {
        return name == null ? null : androids.get(name);
    }

    /**
     * Удаляет Android-у из реестра и закрывает все его сессии.
     * Возвращает true, если запись действительно была удалена (не гонка).
     */
    public boolean removeAndroid(RegisteredAndroid a, String reason) {
        if (a == null) return false;
        boolean removed = androids.remove(a.name(), a);
        if (!removed) return false;

        List<Session> toClose = new ArrayList<>(a.sessions().values());
        for (Session s : toClose) {
            closeSessionInternal(s, reason);
        }
        a.control().close();

        Listener l = listener;
        if (l != null) l.onAndroidRemoved(a);
        return true;
    }

    private void cleanupAndroid(RegisteredAndroid a, String reason) {
        List<Session> toClose = new ArrayList<>(a.sessions().values());
        for (Session s : toClose) {
            closeSessionInternal(s, reason);
        }
        a.control().close();
    }

    // ==================================================================
    // Windows
    // ==================================================================

    public RegisteredWindows registerWindows(String name, String passHash, ControlConnection control) {
        RegisteredWindows fresh = new RegisteredWindows(name, passHash, control);
        RegisteredWindows previous = windows.put(name, fresh);
        if (previous != null) {
            cleanupWindows(previous, "duplicate_registration");
            Listener l = listener;
            if (l != null) l.onWindowsRemoved(previous);
        }
        Listener l = listener;
        if (l != null) l.onWindowsRegistered(fresh);
        return previous;
    }

    public RegisteredWindows findWindows(String name) {
        return name == null ? null : windows.get(name);
    }

    public boolean removeWindows(RegisteredWindows w, String reason) {
        if (w == null) return false;
        boolean removed = windows.remove(w.name(), w);
        if (!removed) return false;

        Session current = w.clearCurrentSession();
        if (current != null) {
            closeSessionInternal(current, reason);
        }
        w.control().close();

        Listener l = listener;
        if (l != null) l.onWindowsRemoved(w);
        return true;
    }

    private void cleanupWindows(RegisteredWindows w, String reason) {
        Session current = w.clearCurrentSession();
        if (current != null) {
            closeSessionInternal(current, reason);
        }
        w.control().close();
    }

    // ==================================================================
    // Session
    // ==================================================================

    /**
     * Создаёт сессию в состоянии {@code PENDING_CONFIRM}.
     * Гарантирует уникальность id.
     */
    public Session createSession(RegisteredAndroid android, RegisteredWindows windows) {
        String id = "S" + sessionCounter.incrementAndGet() + "-" + System.currentTimeMillis();
        Session s = new Session(id, android, windows);
        sessions.put(id, s);
        android.addSession(s);

        Listener l = listener;
        if (l != null) l.onSessionCreated(s);
        return s;
    }

    public Session findSession(String id) {
        return id == null ? null : sessions.get(id);
    }

    public List<Session> allSessions() {
        return new ArrayList<>(sessions.values());
    }

    /**
     * Закрывает сессию: закрывает все каналы, чистит записи в Android и Windows,
     * удаляет из реестра. Идемпотентно.
     */
    public void closeSession(Session s, String reason) {
        if (s == null) return;
        closeSessionInternal(s, reason);
    }

    /**
     * Ядро закрытия. Идемпотентно: сессию закроет ровно один поток
     * (атомарный переход в CLOSED), уведомления уйдут один раз.
     * <ul>
     *   <li>{@code session_closed} Android-у — всегда (он должен прибрать локальные коннекты к adbd);</li>
     *   <li>{@code disconnected} Windows-у — только если предыдущее состояние было {@code ACTIVE};</li>
     *   <li>для {@code PENDING_CONFIRM} Windows уже получил {@code connect_err} в ControlSession;</li>
     *   <li>{@code pendingConnRequests} Android-а очищается, чтобы не копить утечку.</li>
     * </ul>
     */
    private void closeSessionInternal(Session s, String reason) {
        Session.State previous = s.getAndSetClosed();
        if (previous == Session.State.CLOSED) return; // уже закрыта другим потоком

        // Закрываем все data-каналы.
        List<ChannelSlot> channels = new ArrayList<>(s.channels().values());
        for (ChannelSlot slot : channels) {
            slot.close();
            s.removeChannel(slot.channelNumber());
        }

        // Снимаем ссылки.
        s.android().removeSession(s.id());
        s.android().clearPendingConnRequest(s.id());

        RegisteredWindows w = s.windows();
        if (w != null && w.currentSession() == s) {
            w.clearCurrentSession();
        }

        // Уведомляем Android — пусть закроет локальные коннекты к adbd.
        try {
            s.android().control().send(MessageUtil.sessionClosed(s.id(), reason));
        } catch (RuntimeException ignored) {
        }

        // Уведомляем Windows только если сессия реально была рабочей (ACTIVE).
        // В состоянии PENDING_CONFIRM Windows уже получил connect_err из ControlSession.
        if (previous == Session.State.ACTIVE && w != null) {
            try {
                w.control().send(MessageUtil.disconnected(reason));
            } catch (RuntimeException ignored) {
            }
        }

        sessions.remove(s.id(), s);
        Listener l = listener;
        if (l != null) l.onSessionRemoved(s);
    }

    // ==================================================================
    // Снимок списка
    // ==================================================================

    /** JSON-массив для ответа на {@code list}. */
    public JSONArray snapshotDevices() {
        JSONArray arr = new JSONArray();
        for (RegisteredAndroid a : androids.values()) {
            JSONObject d = new JSONObject();
            d.put("name", a.name());
            d.put("online", true);
            d.put("info", "sessions=" + a.sessions().size());
            arr.put(d);
        }
        return arr;
    }

    /** Список всех Windows-клиентов — для логов / отладки. */
    public List<RegisteredWindows> allWindows() {
        return new ArrayList<>(windows.values());
    }

    /** Список всех Android-ов — для sweep по таймауту. */
    public List<RegisteredAndroid> allAndroids() {
        return new ArrayList<>(androids.values());
    }
}