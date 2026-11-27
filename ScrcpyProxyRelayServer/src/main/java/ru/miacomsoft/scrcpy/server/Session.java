package ru.miacomsoft.scrcpy.server;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Логическая сессия Windows ↔ Android.
 * <p>
 * Жизненный цикл:
 * <pre>
 *   PENDING_CONFIRM  — сервер отправил conn_request Android-у, ждёт ответа
 *   ACTIVE           — Android подтвердил, сессия работает; открываются каналы
 *   CLOSED           — сессия закрыта (disconnect, обрыв, ошибка)
 * </pre>
 */
public final class Session {

    public enum State {
        PENDING_CONFIRM,
        ACTIVE,
        CLOSED
    }

    private final String id;
    private final RegisteredAndroid android;
    private final RegisteredWindows windows;
    private final long createdAt = System.currentTimeMillis();
    private final AtomicLong lastActivity = new AtomicLong(createdAt);

    private volatile State state = State.PENDING_CONFIRM;

    /** Открытые каналы: channelNumber -> ChannelSlot. */
    private final Map<Integer, ChannelSlot> channels = new ConcurrentHashMap<>();

    public Session(String id, RegisteredAndroid android, RegisteredWindows windows) {
        this.id = id;
        this.android = android;
        this.windows = windows;
    }

    public String id() {
        return id;
    }

    public RegisteredAndroid android() {
        return android;
    }

    public RegisteredWindows windows() {
        return windows;
    }

    public long createdAt() {
        return createdAt;
    }

    public void touch() {
        lastActivity.set(System.currentTimeMillis());
    }

    public long lastActivity() {
        return lastActivity.get();
    }

    public State state() {
        return state;
    }

    public void setState(State s) {
        this.state = s;
    }

    public boolean isClosed() {
        return state == State.CLOSED;
    }

    // -------- каналы --------

    public ChannelSlot getOrCreateChannel(int channelNumber) {
        return channels.computeIfAbsent(channelNumber, n -> new ChannelSlot(this, n));
    }

    public ChannelSlot getChannel(int channelNumber) {
        return channels.get(channelNumber);
    }

    public void removeChannel(int channelNumber) {
        channels.remove(channelNumber);
    }

    public Map<Integer, ChannelSlot> channels() {
        return channels;
    }

    @Override
    public String toString() {
        return "Session[" + id + ", " + android.name() + "<->" + windows.name() + ", " + state + "]";
    }
}