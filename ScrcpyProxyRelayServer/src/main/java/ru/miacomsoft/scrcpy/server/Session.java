package ru.miacomsoft.scrcpy.server;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Логическая сессия Windows ↔ Android.
 * <p>
 * Жизненный цикл:
 * <pre>
 *   PENDING_CONFIRM  — сервер отправил conn_request Android-у, ждёт ответа
 *   ACTIVE           — Android подтвердил, сессия работает; открываются каналы
 *   CLOSED           — сессия закрыта (disconnect, обрыв, ошибка)
 * </pre>
 * <p>
 * Переходы состояния выполняются атомарно через CAS/getAndSet — это защищает
 * от гонок «connect timeout vs conn_request_ack» и «disconnect vs закрытие
 * по ошибке»: сессию закроет ровно один поток, и уведомления уйдут один раз.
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

    private final AtomicReference<State> state = new AtomicReference<>(State.PENDING_CONFIRM);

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
        return state.get();
    }

    public boolean isClosed() {
        return state.get() == State.CLOSED;
    }

    /**
     * Атомарно переводит в CLOSED. Возвращает <b>предыдущее</b> состояние.
     * Если сессия уже была закрыта — вернёт CLOSED (идемпотентно).
     * Вызывающий по возвращённому значению понимает, нужно ли рассылать уведомления.
     */
    public State getAndSetClosed() {
        return state.getAndSet(State.CLOSED);
    }

    /**
     * Атомарный переход PENDING_CONFIRM → ACTIVE.
     * Возвращает true, если переход состоялся (сессия ещё была в PENDING_CONFIRM).
     */
    public boolean markActive() {
        return state.compareAndSet(State.PENDING_CONFIRM, State.ACTIVE);
    }

    /**
     * Атомарный переход PENDING_CONFIRM → CLOSED.
     * Возвращает true, если переход состоялся (сессия ещё была в PENDING_CONFIRM).
     */
    public boolean markClosedFromPending() {
        return state.compareAndSet(State.PENDING_CONFIRM, State.CLOSED);
    }

    /**
     * Атомарный переход ACTIVE → CLOSED. Используется, если нужно отличить
     * «была активна» от «была pending» без побочных эффектов.
     */
    public boolean markClosedFromActive() {
        return state.compareAndSet(State.ACTIVE, State.CLOSED);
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
        return "Session[" + id + ", " + android.name() + "<->" + windows.name() + ", " + state.get() + "]";
    }
}