package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persistent-настройки Android-агента.
 * <p>
 * Хранятся в {@link SharedPreferences} (файл {@code agent_prefs}).
 * <p>
 * Два независимых флага:
 * <ul>
 *   <li>{@link #isAutoConnect()} — «сервис должен быть подключён к relay сейчас».
 *       Взводится кнопкой «Подключиться», сбрасывается кнопкой «Отключиться»
 *       и при {@code ACTION_STOP}.</li>
 *   <li>{@link #isAutostart()} — «сервис должен подниматься после перезагрузки ОС
 *       и автоматически подключаться». Управляется чекбоксом в UI, читается
 *       {@link BootReceiver}.</li>
 * </ul>
 * При включённом {@code autostart} {@link BootReceiver} шлёт
 * {@code AgentService.ACTION_START}, что приводит к {@code autoConnect = true}
 * и подключению к relay.
 */
public final class AgentPreferences {

    private static final String FILE = "agent_prefs";

    private static final String K_HOST            = "relay_host";
    private static final String K_PORT            = "relay_port";
    private static final String K_NAME            = "device_name";
    private static final String K_PASS            = "device_pass";
    private static final String K_LOCAL_ADBD_PORT = "local_adbd_port";
    private static final String K_AUTO_CONNECT    = "auto_connect";
    private static final String K_AUTOSTART       = "autostart";
    private static final String K_AUTO_APPROVE    = "auto_approve";
    private static final String K_LAST_SESSION    = "last_session";

    private static final int DEFAULT_RELAY_PORT      = 7000;
    private static final int DEFAULT_LOCAL_ADBD_PORT = 5555;

    private final SharedPreferences prefs;

    private AgentPreferences(Context ctx) {
        this.prefs = ctx.getApplicationContext()
                .getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static AgentPreferences of(Context ctx) {
        return new AgentPreferences(ctx);
    }

    // ------------------------------------------------------------------
    // Настройки подключения
    // ------------------------------------------------------------------

    public String getRelayHost() {
        return prefs.getString(K_HOST, "");
    }

    public void setRelayHost(String v) {
        prefs.edit().putString(K_HOST, v == null ? "" : v.trim()).apply();
    }

    public int getRelayPort() {
        return prefs.getInt(K_PORT, DEFAULT_RELAY_PORT);
    }

    public void setRelayPort(int v) {
        prefs.edit().putInt(K_PORT, v).apply();
    }

    public String getDeviceName() {
        return prefs.getString(K_NAME, "");
    }

    public void setDeviceName(String v) {
        prefs.edit().putString(K_NAME, v == null ? "" : v.trim()).apply();
    }

    public String getDevicePassword() {
        return prefs.getString(K_PASS, "");
    }

    public void setDevicePassword(String v) {
        prefs.edit().putString(K_PASS, v == null ? "" : v).apply();
    }

    public int getLocalAdbdPort() {
        return prefs.getInt(K_LOCAL_ADBD_PORT, DEFAULT_LOCAL_ADBD_PORT);
    }

    public void setLocalAdbdPort(int v) {
        prefs.edit().putInt(K_LOCAL_ADBD_PORT, v).apply();
    }

    // ------------------------------------------------------------------
    // Флаг «подключён сейчас»
    // ------------------------------------------------------------------

    /**
     * true — сервис должен быть подключён к relay прямо сейчас.
     * Взводится кнопкой «Подключиться», сбрасывается кнопкой «Отключиться»
     * и командой {@code ACTION_STOP}.
     */
    public boolean isAutoConnect() {
        return prefs.getBoolean(K_AUTO_CONNECT, false);
    }

    public void setAutoConnect(boolean v) {
        prefs.edit().putBoolean(K_AUTO_CONNECT, v).apply();
    }

    // ------------------------------------------------------------------
    // Флаг «автозапуск после перезагрузки»
    // ------------------------------------------------------------------

    /**
     * true — после перезагрузки ОС / обновления пакета {@link BootReceiver}
     * поднимет {@link AgentService}, который автоматически подключится к relay.
     * <p>
     * Миграция: если ключ {@code autostart} ещё не сохранялся (первый запуск
     * после обновления с версии без автозапуска), возвращаем текущее значение
     * {@link #isAutoConnect()} — чтобы старые пользователи, у которых уже стоял
     * {@code auto_connect = true}, не потеряли автозапуск.
     */
    public boolean isAutostart() {
        if (prefs.contains(K_AUTOSTART)) {
            return prefs.getBoolean(K_AUTOSTART, false);
        }
        // Миграция со старой версии, где отдельного флага не было.
        return prefs.getBoolean(K_AUTO_CONNECT, false);
    }

    public void setAutostart(boolean v) {
        prefs.edit().putBoolean(K_AUTOSTART, v).apply();
    }

    /**
     * Если true, Android-агент будет автоматически отвечать "allow: true"
     * на запросы подключения (conn_request) от Windows-клиентов без показа уведомления.
     */
    public boolean isAutoApprove() {
        return prefs.getBoolean(K_AUTO_APPROVE, false);
    }

    public void setAutoApprove(boolean v) {
        prefs.edit().putBoolean(K_AUTO_APPROVE, v).apply();
    }

    // ------------------------------------------------------------------
    // Последняя активная сессия (для UI)
    // ------------------------------------------------------------------

    public String getLastSession() {
        return prefs.getString(K_LAST_SESSION, "");
    }

    public void setLastSession(String session) {
        prefs.edit().putString(K_LAST_SESSION, session == null ? "" : session).apply();
    }

    // ------------------------------------------------------------------
    // Валидация
    // ------------------------------------------------------------------

    public boolean isConfigured() {
        return !getRelayHost().isEmpty()
                && getRelayPort() > 0
                && !getDeviceName().isEmpty()
                && !getDevicePassword().isEmpty()
                && getLocalAdbdPort() > 0;
    }

    public static String validate(String host, int port, String name, String pass, int localPort) {
        if (host == null || host.trim().isEmpty()) return "Укажите адрес relay-сервера.";
        if (port < 1 || port > 65535) return "Порт relay должен быть в диапазоне 1..65535.";
        if (name == null || name.trim().isEmpty()) return "Укажите имя устройства.";
        if (pass == null || pass.isEmpty()) return "Укажите пароль устройства.";
        if (localPort < 1 || localPort > 65535) return "Локальный порт adbd должен быть в диапазоне 1..65535.";
        return null;
    }
}