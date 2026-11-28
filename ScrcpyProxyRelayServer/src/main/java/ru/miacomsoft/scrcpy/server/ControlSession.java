package ru.miacomsoft.scrcpy.server;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Обработчик одного зарегистрированного control-соединения.
 * <p>
 * Первое сообщение ({@code register_android} или {@code register_win}) уже прочитано
 * вызывающим и передано в {@link #firstMsg}. Дальше цикл читает JSON-lines и
 * диспетчит по типу.
 */
public final class ControlSession implements Runnable {

    private final RelayServer server;
    private final DeviceRegistry registry;
    private final ServerConfig config;
    private final ControlConnection control;
    private final JSONObject firstMsg;

    private volatile RegisteredAndroid android;
    private volatile RegisteredWindows windows;
    private volatile boolean closed = false;
    private volatile ScheduledFuture<?> connectTimeoutFuture;

    public ControlSession(RelayServer server, ControlConnection control, JSONObject firstMsg) {
        this.server = server;
        this.registry = server.registry();
        this.config = server.config();
        this.control = control;
        this.firstMsg = firstMsg;
    }

    public void start() {
        String role = MessageUtil.optString(firstMsg, "role", "?");
        Thread t = new Thread(this, "control-" + role + "-" + control);
        t.setDaemon(true);
        t.start();
    }

    public void close(String reason) {
        if (closed) return;
        closed = true;
        cancelConnectTimeout();
        control.close();
        if (windows != null) {
            server.registry().removeWindows(windows, reason);
        }
        if (android != null) {
            server.registry().removeAndroid(android, reason);
        }
    }

    // ==================================================================
    // Цикл
    // ==================================================================

    @Override
    public void run() {
        try {
            if (!handleRegister()) return;
            String line;
            while (!closed && (line = control.reader().readLine()) != null) {
                control.touch();
                if (line.isEmpty()) continue;
                JSONObject msg = MessageUtil.parse(line);
                if (msg != null) {
                    try {
                        dispatch(msg);
                    } catch (RuntimeException e) {
                        control.send(MessageUtil.error("internal: " + e.getMessage()));
                    }
                }
            }
        } catch (IOException ignored) {
            // штатное закрытие
        } finally {
            closed = true;
            cancelConnectTimeout();
            if (windows != null) {
                registry.removeWindows(windows, "control_closed");
            } else if (android != null) {
                registry.removeAndroid(android, "control_closed");
            }
            control.close();
        }
    }

    // ==================================================================
    // Регистрация
    // ==================================================================

    private boolean handleRegister() {
        String type = MessageUtil.type(firstMsg);
        String name = MessageUtil.optString(firstMsg, "name", "").trim();
        String pass = MessageUtil.optString(firstMsg, "pass", "");

        if (name.isEmpty() || pass.isEmpty()) {
            control.send(MessageUtil.registerErr("empty_name_or_pass"));
            return false;
        }
        if (pass.length() < config.getMinPasswordLength()) {
            control.send(MessageUtil.registerErr("weak_password"));
            return false;
        }

        String passHash = AuthUtil.hash(pass);

        if (MessageUtil.T_REGISTER_ANDROID.equals(type)) {
            RegisteredAndroid prev = registry.registerAndroid(name, passHash, control);
            if (prev != null) {
                // Старый экземпляр уже вычищен; текущий клиент занимает имя.
                server.log("Android '" + name + "' переподключился, старый закрыт");
            }
            this.android = registry.findAndroid(name);
            if (android == null || android.control() != control) {
                control.send(MessageUtil.registerErr("register_failed"));
                return false;
            }
            control.send(MessageUtil.registerOk());
            server.log("Android зарегистрирован: " + name + " from " + control);
            return true;
        }

        if (MessageUtil.T_REGISTER_WIN.equals(type)) {
            RegisteredWindows prev = registry.registerWindows(name, passHash, control);
            if (prev != null) {
                server.log("Windows '" + name + "' переподключился, старый закрыт");
            }
            this.windows = registry.findWindows(name);
            if (windows == null || windows.control() != control) {
                control.send(MessageUtil.registerErr("register_failed"));
                return false;
            }
            control.send(MessageUtil.registerOk());
            control.send(MessageUtil.devices(registry.snapshotDevices()));
            server.log("Windows зарегистрирован: " + name + " from " + control);
            return true;
        }

        control.send(MessageUtil.registerErr("unknown_register_type"));
        return false;
    }

    // ==================================================================
    // Диспетчеризация
    // ==================================================================

    private void dispatch(JSONObject msg) {
        if (windows != null) {
            dispatchWindows(msg);
        } else if (android != null) {
            dispatchAndroid(msg);
        }
    }

    private void dispatchWindows(JSONObject msg) {
        switch (MessageUtil.type(msg)) {
            case MessageUtil.T_LIST -> control.send(MessageUtil.devices(registry.snapshotDevices()));
            case MessageUtil.T_CONNECT -> handleConnect(msg);
            case MessageUtil.T_DISCONNECT -> handleDisconnect(msg);
            default -> control.send(MessageUtil.error("unknown_type"));
        }
    }

    private void dispatchAndroid(JSONObject msg) {
        switch (MessageUtil.type(msg)) {
            case MessageUtil.T_CONN_REQUEST_ACK -> handleConnRequestAck(msg);
            default -> control.send(MessageUtil.error("unknown_type"));
        }
    }

    // ==================================================================
    // Windows: connect
    // ==================================================================

    private void handleConnect(JSONObject msg) {
        String target = MessageUtil.optString(msg, "target", "").trim();
        String presentedPass = MessageUtil.optString(msg, "pass", "");

        if (target.isEmpty()) {
            control.send(MessageUtil.connectErr("empty_target"));
            return;
        }
        if (!windows.beginConnect(target)) {
            control.send(MessageUtil.connectErr("already_pending"));
            return;
        }

        try {
            RegisteredAndroid targetAndroid = registry.findAndroid(target);
            if (targetAndroid == null) {
                control.send(MessageUtil.connectErr("target_not_found"));
                windows.endConnect();
                return;
            }
            if (!AuthUtil.verify(presentedPass, targetAndroid.passHash())) {
                control.send(MessageUtil.connectErr("wrong_password"));
                windows.endConnect();
                return;
            }

            // Закрываем предыдущую активную сессию — новая замена.
            Session old = windows.clearCurrentSession();
            if (old != null) {
                registry.closeSession(old, "replaced_by_new_connect");
            }

            Session session = registry.createSession(targetAndroid, windows);
            windows.setCurrentSession(session);
            targetAndroid.markPendingConnRequest(session.id());
            session.touch();

            control.send(MessageUtil.connectPending());

            // Отправляем запрос на подтверждение Android-у.
            boolean sent = targetAndroid.control().send(
                    MessageUtil.connRequest(session.id(), windows.name()));
            if (!sent) {
                // Сессия ещё PENDING — Android ничего не получил, ему session_closed не нужен,
                // но registry.closeSessionInternal отправит его всегда (это безопасно, Android
                // проигнорирует неизвестный sessionId).
                targetAndroid.clearPendingConnRequest(session.id());
                registry.closeSession(session, "android_unreachable");
                windows.endConnect();
                control.send(MessageUtil.connectErr("android_unreachable"));
                return;
            }

            server.log("connect: " + windows.name() + " -> " + target
                    + " (session=" + session.id() + "), ждём подтверждения…");

            // Watchdog на случай, если Android не ответит. Отдельный короткий таймаут.
            connectTimeoutFuture = server.scheduler().schedule(
                    () -> onConnectTimeout(session),
                    config.getConnectAckTimeoutMs(), TimeUnit.MILLISECONDS);

        } catch (RuntimeException e) {
            windows.endConnect();
            control.send(MessageUtil.connectErr("internal_error"));
            server.log("connect error: " + e);
        }
    }

    private void onConnectTimeout(Session session) {
        // Атомарный переход PENDING_CONFIRM → CLOSED. Если ack уже успел
        // перевести сессию в ACTIVE — просто выходим.
        if (!session.markClosedFromPending()) return;

        server.log("connect timeout для session=" + session.id());
        session.windows().control().send(MessageUtil.connectErr("connect_timeout"));
        session.windows().endConnect();
        // Закрытие идемпотентно, дубликатов disconnected не будет
        // (previous уже CLOSED после markClosedFromPending).
        registry.closeSession(session, "connect_timeout");
    }

    // ==================================================================
    // Windows: disconnect
    // ==================================================================

    private void handleDisconnect(JSONObject msg) {
        String sessionId = MessageUtil.optString(msg, "session", "");
        Session s = registry.findSession(sessionId);
        if (s == null) {
            control.send(MessageUtil.error("session_not_found"));
            return;
        }
        if (s.windows() != windows) {
            control.send(MessageUtil.error("not_owner"));
            return;
        }
        registry.closeSession(s, "user_disconnect");
        windows.endConnect();
        server.log("disconnect: " + windows.name() + " session=" + sessionId);
    }

    // ==================================================================
    // Android: conn_request_ack
    // ==================================================================

    private void handleConnRequestAck(JSONObject msg) {
        String sessionId = MessageUtil.optString(msg, "session", "");
        boolean allow = MessageUtil.optBoolean(msg, "allow", false);

        Session s = registry.findSession(sessionId);
        if (s == null) {
            control.send(MessageUtil.error("session_not_found"));
            return;
        }
        if (s.android() != android) {
            control.send(MessageUtil.error("not_owner"));
            return;
        }
        if (!android.consumePendingConnRequest(sessionId)) {
            control.send(MessageUtil.error("no_pending_request"));
            return;
        }

        // Пытаемся атомарно перевести в ACTIVE. Если не получилось — сессия
        // уже не PENDING_CONFIRM (закрыта по таймауту/отмене/дисконнекту).
        if (!s.markActive()) {
            control.send(MessageUtil.error("session_not_pending"));
            return;
        }

        cancelConnectTimeout();
        s.touch();

        if (allow) {
            s.windows().control().send(MessageUtil.connectOk(sessionId));
            s.windows().endConnect();
            server.log("session " + sessionId + " ACTIVE (" + android.name() + " approved)");
        } else {
            s.windows().control().send(MessageUtil.connectErr("rejected_by_user"));
            s.windows().endConnect();
            registry.closeSession(s, "rejected_by_user");
            server.log("session " + sessionId + " отклонена Android-ом");
        }
    }

    private void cancelConnectTimeout() {
        ScheduledFuture<?> f = connectTimeoutFuture;
        if (f != null) {
            f.cancel(false);
            connectTimeoutFuture = null;
        }
    }
}