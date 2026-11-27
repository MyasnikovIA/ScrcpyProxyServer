package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Константы и фабрики протокола Android ↔ relay.
 * <p>
 * Имена типов — <b>байт-в-байт</b> совпадают с серверным
 * {@code ru.miacomsoft.scrcpy.server.MessageUtil}.
 * <p>
 * ВАЖНО: в Android SDK {@link JSONObject#put(String, Object)} объявлен как
 * {@code throws JSONException}, в отличие от Maven-библиотеки org.json.
 * Поэтому все фабрики оборачивают {@code put()} в try/catch и переупаковывают
 * в {@link RuntimeException} — физически JSONException не произойдёт для
 * String/int/boolean-значений.
 * <p>
 * Формат сообщений: однострочный JSON в UTF-8, разделитель {@code \n}.
 */
public final class AgentProtocol {

    private AgentProtocol() {
    }

    // ---------------- Android → сервер ----------------
    public static final String T_REGISTER_ANDROID  = "register_android";   // {name, pass, role:"android"}
    public static final String T_CONN_REQUEST_ACK  = "conn_request_ack";   // {session, allow:bool}
    public static final String T_OPEN_CHANNEL      = "open_channel";       // {session, channel, side:"android"}

    // ---------------- сервер → Android ----------------
    public static final String T_REGISTER_OK       = "register_ok";
    public static final String T_REGISTER_ERR      = "register_err";       // {reason}
    public static final String T_CONN_REQUEST      = "conn_request";       // {session, from}
    public static final String T_CHANNEL_REQUEST   = "channel_request";    // {session, channel}
    public static final String T_SESSION_CLOSED    = "session_closed";     // {session, reason}
    public static final String T_CHANNEL_OK        = "channel_ok";         // {session, channel}
    public static final String T_CHANNEL_ERR       = "channel_err";        // {reason}
    public static final String T_ERROR             = "error";              // {reason}

    // ==================================================================
    // Фабрики (Android → сервер)
    // ==================================================================

    public static JSONObject registerAndroid(String name, String pass) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", T_REGISTER_ANDROID);
            o.put("name", name);
            o.put("pass", pass);
            o.put("role", "android");
        } catch (JSONException e) {
            throw new RuntimeException("registerAndroid: " + e.getMessage(), e);
        }
        return o;
    }

    public static JSONObject connRequestAck(String session, boolean allow) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", T_CONN_REQUEST_ACK);
            o.put("session", session);
            o.put("allow", allow);
        } catch (JSONException e) {
            throw new RuntimeException("connRequestAck: " + e.getMessage(), e);
        }
        return o;
    }

    public static JSONObject openChannel(String session, int channel) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", T_OPEN_CHANNEL);
            o.put("session", session);
            o.put("channel", channel);
            o.put("side", "android");
        } catch (JSONException e) {
            throw new RuntimeException("openChannel: " + e.getMessage(), e);
        }
        return o;
    }

    // ==================================================================
    // Разбор (сервер → Android)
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
        } catch (JSONException e) {
            return null;
        }
    }
}