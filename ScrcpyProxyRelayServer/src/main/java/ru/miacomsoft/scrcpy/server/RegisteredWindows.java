package ru.miacomsoft.scrcpy.server;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Подключённый Windows-клиент.
 * <p>
 * У одного Windows-клиента одновременно может быть только одна активная сессия —
 * этого достаточно для scrcpy. Если нужна мультисессионность, заменяем
 * {@code currentSession} на {@code Map<String, Session>}, как у Android.
 */
public final class RegisteredWindows {

    private final String name;
    private final String passHash;
    private final ControlConnection control;
    private final long connectedAt = System.currentTimeMillis();
    private final AtomicLong lastActivity = new AtomicLong(connectedAt);

    private final AtomicReference<Session> currentSession = new AtomicReference<>();
    /** Если запрос в полёте — не разрешаем второй параллельно. */
    private final AtomicReference<String> pendingConnectTarget = new AtomicReference<>();

    public RegisteredWindows(String name, String passHash, ControlConnection control) {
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

    // -------- текущая сессия --------

    public Session currentSession() {
        return currentSession.get();
    }

    /** Возвращает предыдущую сессию (если была), чтобы вызывающий мог её закрыть. */
    public Session setCurrentSession(Session s) {
        return currentSession.getAndSet(s);
    }

    public Session clearCurrentSession() {
        return currentSession.getAndSet(null);
    }

    // -------- запрос в полёте --------

    public boolean beginConnect(String target) {
        return pendingConnectTarget.compareAndSet(null, target);
    }

    public void endConnect() {
        pendingConnectTarget.set(null);
    }

    public String pendingConnectTarget() {
        return pendingConnectTarget.get();
    }

    @Override
    public String toString() {
        return "Windows[" + name + "]";
    }
}