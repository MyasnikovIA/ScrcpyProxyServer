package ru.miacomsoft.scrcpy.util;

import org.json.JSONObject;

/**
 * Помощник для построения/разбора сообщений протокола relay-сервера.
 * Все сообщения — однострочный JSON, разделитель фреймов в TCP — \n.
 */
public final class MessageUtil {

    // ---- типы сообщений (клиент -> сервер) ----
    public static final String T_REGISTER_WIN = "register_win";  // {name, pass, role:"win"}
    public static final String T_LIST         = "list";          // {} -> {devices:[...]}
    public static final String T_CONNECT      = "connect";       // {target, pass}
    public static final String T_DISCONNECT   = "disconnect";    // {session}
    public static final String T_OPEN_CHANNEL = "open_channel";  // {session, channel}

    // ---- типы сообщений (сервер -> клиент) ----
    public static final String T_REGISTER_OK      = "register_ok";
    public static final String T_REGISTER_ERR     = "register_err";
    public static final String T_DEVICES          = "devices";
    public static final String T_CONNECT_OK       = "connect_ok";     // {session}
    public static final String T_CONNECT_ERR      = "connect_err";    // {reason}
    public static final String T_CONNECT_PENDING  = "connect_pending";// android ещё не ответил
    public static final String T_CHANNEL_OK       = "channel_ok";
    public static final String T_CHANNEL_ERR      = "channel_err";
    /**
     * Сессия завершена на сервере (user_disconnect, idle_timeout, rejected_by_user,
     * replaced_by_new_connect, android_disconnected и т. п.). Relay-соединение
     * при этом остаётся живым — это НЕ потеря связи с сервером.
     */
    public static final String T_DISCONNECTED     = "disconnected";
    public static final String T_DEVICE_LIST_CHANGED = "device_list_changed"; // push

    private MessageUtil() {
    }

    // ---------- построение ----------
    public static JSONObject registerWin(String name, String pass) {
        JSONObject o = new JSONObject();
        o.put("type", T_REGISTER_WIN);
        o.put("name", name);
        o.put("pass", pass);
        o.put("role", "win");
        return o;
    }

    public static JSONObject list() {
        JSONObject o = new JSONObject();
        o.put("type", T_LIST);
        return o;
    }

    public static JSONObject connect(String target, String pass) {
        JSONObject o = new JSONObject();
        o.put("type", T_CONNECT);
        o.put("target", target);
        o.put("pass", pass);
        return o;
    }

    public static JSONObject disconnect(String session) {
        JSONObject o = new JSONObject();
        o.put("type", T_DISCONNECT);
        o.put("session", session);
        return o;
    }

    public static JSONObject openChannel(String session, int channel) {
        JSONObject o = new JSONObject();
        o.put("type", T_OPEN_CHANNEL);
        o.put("session", session);
        o.put("channel", channel);
        return o;
    }

    // ---------- разбор ----------
    public static String type(JSONObject o) {
        return o.optString("type", "");
    }

    public static String optString(JSONObject o, String key, String def) {
        return o.optString(key, def);
    }

    public static int optInt(JSONObject o, String key, int def) {
        return o.optInt(key, def);
    }

    public static JSONObject parse(String line) {
        try {
            return new JSONObject(line);
        } catch (Exception e) {
            return null;
        }
    }
}