package ru.miacomsoft.scrcpy.server;

/**
 * Настройки relay-сервера.
 * <p>
 * Значения по умолчанию рассчитаны на работу «из коробки» на белом IP.
 * Все параметры можно задать через аргументы {@link Main} или программно.
 */
public class ServerConfig {

    /** Порт, на котором слушает relay. По умолчанию 7000. */
    private int port = 7000;

    /** Адрес привязки. {@code 0.0.0.0} — слушать на всех интерфейсах. */
    private String bindAddress = "0.0.0.0";

    /** Размер backlog в {@code ServerSocket}. */
    private int backlog = 50;

    /** Минимальная длина пароля при регистрации (Android и Windows). */
    private int minPasswordLength = 1;

    /** Таймаут бездействия сессии, после которого она принудительно закрывается. */
    private long sessionIdleTimeoutMs = 30L * 60 * 1000; // 30 минут

    /**
     * Таймаут ожидания ответа Android-а на conn_request (conn_request_ack), мс.
     * Это отдельный короткий таймаут — не путать с idle-таймаутом сессии.
     */
    private long connectAckTimeoutMs = 30_000;

    /** Таймаут ожидания второго сокета data-канала (пары), мс. */
    private long channelPairTimeoutMs = 30_000;

    /** Таймаут TCP-connect к relay для data-каналов (клиентская сторона), мс. */
    private int dataConnectTimeoutMs = 8_000;

    /** SO_TIMEOUT для control-сокета при чтении строк, мс. */
    private int controlReadTimeoutMs = 0; // 0 = бесконечно (блокирующий read)

    // ---------- getters / setters ----------

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getBindAddress() { return bindAddress; }
    public void setBindAddress(String bindAddress) { this.bindAddress = bindAddress; }

    public int getBacklog() { return backlog; }
    public void setBacklog(int backlog) { this.backlog = backlog; }

    public int getMinPasswordLength() { return minPasswordLength; }
    public void setMinPasswordLength(int minPasswordLength) { this.minPasswordLength = minPasswordLength; }

    public long getSessionIdleTimeoutMs() { return sessionIdleTimeoutMs; }
    public void setSessionIdleTimeoutMs(long t) { this.sessionIdleTimeoutMs = t; }

    public long getConnectAckTimeoutMs() { return connectAckTimeoutMs; }
    public void setConnectAckTimeoutMs(long t) { this.connectAckTimeoutMs = t; }

    public long getChannelPairTimeoutMs() { return channelPairTimeoutMs; }
    public void setChannelPairTimeoutMs(long t) { this.channelPairTimeoutMs = t; }

    public int getDataConnectTimeoutMs() { return dataConnectTimeoutMs; }
    public void setDataConnectTimeoutMs(int t) { this.dataConnectTimeoutMs = t; }

    public int getControlReadTimeoutMs() { return controlReadTimeoutMs; }
    public void setControlReadTimeoutMs(int t) { this.controlReadTimeoutMs = t; }
}