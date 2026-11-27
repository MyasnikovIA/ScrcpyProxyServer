package ru.miacomsoft.scrcpy.server;

import java.net.Socket;

/**
 * Пара data-сокетов для одного ADB-канала внутри сессии.
 * <p>
 * Когда Windows открывает канал через {@code open_channel}, сервер:
 * <ol>
 *   <li>создаёт {@code ChannelSlot} в сессии;</li>
 *   <li>шлёт Android-у {@code channel_request};</li>
 *   <li>Android инициирует data-соединение с тем же {@code (session, channel)};</li>
 *   <li>второй пришедший сокет завершает пару — сервер запускает {@link ChannelBridge}.</li>
 * </ol>
 * Кто первым пришёл — тот и планирует watchdog на таймаут ожидания пары.
 */
public final class ChannelSlot {

    /** Результат attach-вызова. */
    public enum AttachResult {
        /** Сокет добавлен, пара ещё не полная — вызвавший должен запустить watchdog. */
        WAITING,
        /** Сокет добавлен, второй уже был — можно стартовать bridge. */
        PAIRED,
        /** Канал закрыт или этот слот уже занят этой стороной — сокет надо закрыть. */
        REJECTED
    }

    private final Session owner;
    private final int channelNumber;
    private final long createdAt = System.currentTimeMillis();

    private Socket windowsSocket;
    private Socket androidSocket;
    private volatile boolean closed = false;

    public ChannelSlot(Session owner, int channelNumber) {
        this.owner = owner;
        this.channelNumber = channelNumber;
    }

    public Session owner() {
        return owner;
    }

    public int channelNumber() {
        return channelNumber;
    }

    public long createdAt() {
        return createdAt;
    }

    public synchronized AttachResult attachWindows(Socket s) {
        if (closed || windowsSocket != null) return AttachResult.REJECTED;
        windowsSocket = s;
        return androidSocket != null ? AttachResult.PAIRED : AttachResult.WAITING;
    }

    public synchronized AttachResult attachAndroid(Socket s) {
        if (closed || androidSocket != null) return AttachResult.REJECTED;
        androidSocket = s;
        return windowsSocket != null ? AttachResult.PAIRED : AttachResult.WAITING;
    }

    public synchronized Socket windowsSocket() {
        return windowsSocket;
    }

    public synchronized Socket androidSocket() {
        return androidSocket;
    }

    public synchronized boolean isComplete() {
        return windowsSocket != null && androidSocket != null;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    /**
     * Закрывает слот и оба сокета. Используется watchdog-таймаутом и при завершении сессии.
     */
    public void close() {
        Socket w, a;
        synchronized (this) {
            if (closed) return;
            closed = true;
            w = windowsSocket;
            a = androidSocket;
        }
        closeSilently(w);
        closeSilently(a);
    }

    private static void closeSilently(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    @Override
    public String toString() {
        return "Channel[" + owner.id() + "#" + channelNumber + "]";
    }
    /**
     * Закрывает слот, только если пара ещё не сложилась.
     * Возвращает true, если слот был закрыт этим вызовом.
     */
    public synchronized boolean closeIfWaiting() {
        if (closed) return false;
        if (windowsSocket != null && androidSocket != null) return false;
        closed = true;
        Socket w = windowsSocket, a = androidSocket;
        // освобождаем лок перед закрытием
        new Thread(() -> {
            closeSilently(w);
            closeSilently(a);
        }, "channel-watchdog-close").start();
        return true;
    }
}