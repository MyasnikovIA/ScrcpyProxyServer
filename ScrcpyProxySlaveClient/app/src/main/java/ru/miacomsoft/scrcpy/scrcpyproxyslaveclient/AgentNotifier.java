package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

/**
 * Уведомления Android-агента.
 * <p>
 * Два канала:
 * <ul>
 *   <li>{@link #CHANNEL_STATUS} — низкий приоритет, постоянное уведомление
 *       foreground-сервиса «Scrcpy Agent работает: подключено к …». Без звука,
 *       не отвлекает, висит всегда, пока сервис жив.</li>
 *   <li>{@link #CHANNEL_REQUESTS} — высокий приоритет, с actions
 *       «Разрешить/Отклонить». Используется для {@code conn_request} от relay,
 *       когда Windows-клиент хочет подключиться к этому устройству.</li>
 * </ul>
 * Каналы создаются один раз через {@link #ensureChannels(Context)}.
 * <p>
 * Все action'ы {@link PendingIntent} идут в {@link AgentService} с
 * {@code action = ACTION_CONN_ACK} и extras {@code session} / {@code allow}.
 */
public final class AgentNotifier {

    /** Action, который слушает {@link AgentService#onStartCommand}. */
    public static final String ACTION_CONN_ACK = "ru.miacomsoft.scrcpy.CONN_ACK";

    /** Extras для ACTION_CONN_ACK. */
    public static final String EXTRA_SESSION = "session";
    public static final String EXTRA_ALLOW   = "allow";
    public static final String EXTRA_FROM    = "from";

    public static final String CHANNEL_STATUS   = "agent_status";
    public static final String CHANNEL_REQUESTS = "agent_requests";

    public static final int NOTIF_ID_STATUS       = 1001;
    public static final int NOTIF_ID_REQUEST_BASE = 2000; // + hash(session) для уникальности

    private AgentNotifier() {
    }

    // ==================================================================
    // Каналы
    // ==================================================================

    /** Создаёт оба NotificationChannel (на Android 8+). Безопасно вызывать многократно. */
    public static void ensureChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;

        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel status = new NotificationChannel(
                CHANNEL_STATUS,
                ctx.getString(R.string.notif_channel_status_name),
                NotificationManager.IMPORTANCE_LOW);
        status.setDescription(ctx.getString(R.string.notif_channel_status_desc));
        status.setShowBadge(false);
        status.setSound(null, null);
        status.enableVibration(false);
        status.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);

        NotificationChannel requests = new NotificationChannel(
                CHANNEL_REQUESTS,
                ctx.getString(R.string.notif_channel_requests_name),
                NotificationManager.IMPORTANCE_HIGH);
        requests.setDescription(ctx.getString(R.string.notif_channel_requests_desc));
        requests.setShowBadge(true);
        requests.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

        nm.createNotificationChannel(status);
        nm.createNotificationChannel(requests);
    }

    // ==================================================================
    // Foreground-уведомление (статус)
    // ==================================================================

    /**
     * Запускает foreground с уведомлением «Подключение к …».
     * На Android 14 обязателен {@code foregroundServiceType}, переданный
     * в манифесте как {@code connectedDevice}.
     */
    public static void startForegroundConnecting(Service service,
                                                 String host, int port) {
        String text = service.getString(R.string.notif_text_connecting, host, port);
        Notification n = buildStatusNotification(service, text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // В манифесте уже указан только connectedDevice, Android 14
            // разрешает явное указание типа в startForeground.
            service.startForeground(NOTIF_ID_STATUS, n);
        } else {
            service.startForeground(NOTIF_ID_STATUS, n);
        }
    }

    public static void startForegroundConnected(Service service, String host) {
        String text = service.getString(R.string.notif_text_connected, host);
        Notification n = buildStatusNotification(service, text);
        service.startForeground(NOTIF_ID_STATUS, n);
    }

    public static void startForegroundDisconnected(Service service) {
        String text = service.getString(R.string.notif_text_disconnected);
        Notification n = buildStatusNotification(service, text);
        service.startForeground(NOTIF_ID_STATUS, n);
    }

    private static Notification buildStatusNotification(Context ctx, String text) {
        PendingIntent openApp = PendingIntent.getActivity(
                ctx,
                0,
                new Intent(ctx, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | pendingFlagsImmutable());

        return new NotificationCompat.Builder(ctx, CHANNEL_STATUS)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(ctx.getString(R.string.notif_title))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(openApp)
                .build();
    }

    // ==================================================================
    // Запрос на подключение (высокий приоритет, actions)
    // ==================================================================

    /**
     * Показывает уведомление «Клиент X хочет подключиться, разрешить?»
     * с двумя action'ами. При тапе на action {@link AgentService} получит
     * {@code onStartCommand} с action {@link #ACTION_CONN_ACK}.
     */
    public static void showConnRequest(Context ctx, String session, String from) {
        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        if (!nm.areNotificationsEnabled()) {
            // Без разрешения на уведомления пользователь не увидит запрос.
            // Логируем в логкат — сервис увидит это через Log.
            android.util.Log.w("AgentNotifier",
                    "POST_NOTIFICATIONS не разрешено; conn_request не показан");
            return;
        }

        int notifId = notifIdForSession(session);

        PendingIntent allowPi = buildAckPendingIntent(ctx, session, from, true, 1);
        PendingIntent denyPi  = buildAckPendingIntent(ctx, session, from, false, 2);

        PendingIntent openApp = PendingIntent.getActivity(
                ctx,
                3,
                new Intent(ctx, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("pending_session", session)
                        .putExtra("pending_from", from),
                PendingIntent.FLAG_UPDATE_CURRENT | pendingFlagsImmutable());

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_REQUESTS)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(ctx.getString(R.string.confirm_title))
                .setContentText(ctx.getString(R.string.confirm_message, from))
                .setStyle(new NotificationCompat.BigTextStyle()
                        .bigText(ctx.getString(R.string.confirm_message, from)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .addAction(0, ctx.getString(R.string.confirm_deny), denyPi)
                .addAction(0, ctx.getString(R.string.confirm_allow), allowPi);

        nm.notify(notifId, b.build());
    }

    /** Убирает уведомление о запросе (например, когда сервер прислал session_closed). */
    public static void cancelConnRequest(Context ctx, String session) {
        NotificationManagerCompat.from(ctx).cancel(notifIdForSession(session));
    }

    /** Убирает все уведомления о запросах — на случай, если сессий много. */
    public static void cancelAllRequests(Context ctx) {
        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        // Отменяем только диапазон request-уведомлений, чтобы не гасить статус.
        for (int i = 0; i < 1000; i++) {
            nm.cancel(NOTIF_ID_REQUEST_BASE + i);
        }
    }

    private static PendingIntent buildAckPendingIntent(Context ctx,
                                                       String session,
                                                       String from,
                                                       boolean allow,
                                                       int requestCode) {
        Intent i = new Intent(ctx, AgentService.class);
        i.setAction(ACTION_CONN_ACK);
        i.putExtra(EXTRA_SESSION, session);
        i.putExtra(EXTRA_ALLOW, allow);
        i.putExtra(EXTRA_FROM, from);
        return PendingIntent.getService(
                ctx,
                requestCode * 1000 + notifIdForSession(session),
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | pendingFlagsImmutable());
    }

    private static int notifIdForSession(String session) {
        if (session == null) return NOTIF_ID_REQUEST_BASE;
        return NOTIF_ID_REQUEST_BASE + Math.abs(session.hashCode() % 1000);
    }

    private static int pendingFlagsImmutable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return PendingIntent.FLAG_IMMUTABLE;
        }
        return 0;
    }
}