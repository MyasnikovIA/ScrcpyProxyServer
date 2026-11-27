package ru.miacomsoft.scrcpy.server;

import org.json.JSONObject;

/**
 * Константы и фабрики сообщений relay-протокола (серверная сторона).
 * <p>
 * Единый формат: однострочный JSON в UTF-8, разделитель фреймов {@code \n}.
 * Те же имена полей, что у Windows-клиента, плюс Android-специфичные.
 */
public final class MessageUtil {

    private MessageUtil() {
    }

    // ---------------- Android -> сервер ----------------
    public static final String T_REGISTER_ANDROID = "register_android"; // {name, pass, role:"android"}
    public static final String T_CONN_REQUEST_ACK = "conn_request_ack"; // {session, allow:true|false}

    // ---------------- Windows -> сервер ----------------
    public static final String T_REGISTER_WIN   = "register_win";      // {name, pass, role:"win"}
    public static final String T_LIST           = "list";              // {}
    public static final String T_CONNECT        = "connect";           // {target, pass}
    public static final String T_DISCONNECT     = "disconnect";        // {session}
    public static final String T_OPEN_CHANNEL   = "open_channel";      // {session, channel}

    // ---------------- сервер -> Android ----------------
    public static final String T_CONN_REQUEST     = "conn_request";      // {session, from}
    public static final String T_CHANNEL_REQUEST  = "channel_request";   // {session, channel}
    public static final String T_SESSION_CLOSED   = "session_closed";    // {session, reason}

    // ---------------- сервер -> Windows ----------------
    public static final String T_REGISTER_OK       = "register_ok";
    public static final String T_REGISTER_ERR      = "register_err";      // {reason}
    public static final String T_DEVICES           = "devices";           // {devices:[...]}
    public static final String T_DEVICE_LIST_CHANGED = "device_list_changed";
    public static final String T_CONNECT_PENDING   = "connect_pending";   // Android ещё не ответил
    public static final String T_CONNECT_OK        = "connect_ok";        // {session}
    public static final String T_CONNECT_ERR       = "connect_err";       // {reason}
    public static final String T_CHANNEL_OK        = "channel_ok";        // {session, channel}
    public static final String T_CHANNEL_ERR       = "channel_err";       // {reason}
    public static final String T_DISCONNECTED      = "disconnected";      // {reason}

    // ---------------- общие ошибки ----------------
    public static final String T_ERROR = "error"; // {reason}

    // ==================================================================
    // Фабрики серверных сообщений
    // ==================================================================

    public static JSONObject error(String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_ERROR);
        o.put("reason", reason == null ? "" : reason);
        return o;
    }

    public static JSONObject registerOk() {
        JSONObject o = new JSONObject();
        o.put("type", T_REGISTER_OK);
        return o;
    }

    public static JSONObject registerErr(String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_REGISTER_ERR);
        o.put("reason", reason == null ? "unknown" : reason);
        return o;
    }

    public static JSONObject devices(org.json.JSONArray devices) {
        JSONObject o = new JSONObject();
        o.put("type", T_DEVICES);
        o.put("devices", devices);
        return o;
    }

    public static JSONObject deviceListChanged() {
        JSONObject o = new JSONObject();
        o.put("type", T_DEVICE_LIST_CHANGED);
        return o;
    }

    public static JSONObject connectPending() {
        JSONObject o = new JSONObject();
        o.put("type", T_CONNECT_PENDING);
        return o;
    }

    public static JSONObject connectOk(String session) {
        JSONObject o = new JSONObject();
        o.put("type", T_CONNECT_OK);
        o.put("session", session);
        return o;
    }

    public static JSONObject connectErr(String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_CONNECT_ERR);
        o.put("reason", reason == null ? "unknown" : reason);
        return o;
    }

    public static JSONObject channelOk(String session, int channel) {
        JSONObject o = new JSONObject();
        o.put("type", T_CHANNEL_OK);
        o.put("session", session);
        o.put("channel", channel);
        return o;
    }

    public static JSONObject channelErr(String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_CHANNEL_ERR);
        o.put("reason", reason == null ? "unknown" : reason);
        return o;
    }

    public static JSONObject disconnected(String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_DISCONNECTED);
        o.put("reason", reason == null ? "" : reason);
        return o;
    }

    // ---------------- Android-специфичные ----------------

    public static JSONObject connRequest(String session, String from) {
        JSONObject o = new JSONObject();
        o.put("type", T_CONN_REQUEST);
        o.put("session", session);
        o.put("from", from);
        return o;
    }

    public static JSONObject channelRequest(String session, int channel) {
        JSONObject o = new JSONObject();
        o.put("type", T_CHANNEL_REQUEST);
        o.put("session", session);
        o.put("channel", channel);
        return o;
    }

    public static JSONObject sessionClosed(String session, String reason) {
        JSONObject o = new JSONObject();
        o.put("type", T_SESSION_CLOSED);
        o.put("session", session);
        o.put("reason", reason == null ? "" : reason);
        return o;
    }

    // ==================================================================
    // Разбор
    // ==================================================================

    public static String type(JSONObject o) {
        return o == null ? "" : o.optString("type", "");
    }

    public static String optString(JSONObject o, String key, String def) {
        return o == null ? def : o.optString(key, def);
    }

    public static int optInt(JSONObject o, String key, int def) {
        return o == null ? def : o.optInt(key, def);
    }

    public static boolean optBoolean(JSONObject o, String key, boolean def) {
        return o == null ? def : o.optBoolean(key, def);
    }

    public static JSONObject parse(String line) {
        try {
            return new JSONObject(line);
        } catch (Exception e) {
            return null;
        }
    }
}