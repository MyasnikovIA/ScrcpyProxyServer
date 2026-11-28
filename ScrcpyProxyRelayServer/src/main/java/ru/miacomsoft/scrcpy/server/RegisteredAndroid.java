package ru.miacomsoft.scrcpy.server;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Подключённое Android-устройство.
 * <p>
 * Один экземпляр = одна регистрация с уникальным именем. При переподключении
 * с тем же именем создаётся новый экземпляр, а старый выкидывается из реестра.
 */
public final class RegisteredAndroid {

    private final String name;
    private final String passHash;
    private final ControlConnection control;
    private final long connectedAt = System.currentTimeMillis();
    private final AtomicLong lastActivity = new AtomicLong(connectedAt);

    /** Активные сессии этого Android-а: sessionId -> Session. */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** Если ждём ответа на conn_request: sessionId -> true. */
    private final Map<String, Boolean> pendingConnRequests = new ConcurrentHashMap<>();

    public RegisteredAndroid(String name, String passHash, ControlConnection control) {
        this.name = name;
        this.passHash = passHash;
        this.control = control;
    }

    public String name() {
        return name;
    }

    public String passHash() {
        return passHash;
    }

    public ControlConnection control() {
        return control;
    }

    public long connectedAt() {
        return connectedAt;
    }

    public void touch() {
        lastActivity.set(System.currentTimeMillis());
    }

    public long lastActivity() {
        return lastActivity.get();
    }

    // -------- сессии --------

    public void addSession(Session s) {
        sessions.put(s.id(), s);
    }

    public Session removeSession(String sessionId) {
        return sessions.remove(sessionId);
    }

    public Session getSession(String sessionId) {
        return sessions.get(sessionId);
    }

    public Map<String, Session> sessions() {
        return sessions;
    }

    // -------- ожидающие conn_request --------

    public void markPendingConnRequest(String sessionId) {
        pendingConnRequests.put(sessionId, Boolean.TRUE);
    }

    public boolean consumePendingConnRequest(String sessionId) {
        return pendingConnRequests.remove(sessionId) != null;
    }

    /**
     * Принудительно очищает pending-запись (без проверки факта потребления).
     * Нужно при любом закрытии сессии, чтобы не копить утечку, если Android
     * не ответил на conn_request.
     */
    public void clearPendingConnRequest(String sessionId) {
        pendingConnRequests.remove(sessionId);
    }

    @Override
    public String toString() {
        return "Android[" + name + "]";
    }
}