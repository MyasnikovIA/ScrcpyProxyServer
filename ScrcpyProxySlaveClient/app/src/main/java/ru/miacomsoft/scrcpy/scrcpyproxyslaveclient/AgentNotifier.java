package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
 * <p>
 * Совместимость с Android 7..13 и Android 14+:
 * <ul>
 *   <li>На Android 7..13 FGS-тип {@code connectedDevice} никаких дополнительных
 *       разрешений не требует — сервис работает как раньше.</li>
 *   <li>На Android 14+ (API 34) помимо {@code FOREGROUND_SERVICE_CONNECTED_DEVICE}
 *       требуется хотя бы одно "connected device" разрешение. В манифесте
 *       объявлено {@code CHANGE_NETWORK_STATE} — оно install-time (normal),
 *       никаких диалогов не показывает и работает на всех версиях.</li>
 *   <li>{@link #safeStartForeground(Service, int, Notification)} дополнительно
 *       страхует от {@code SecurityException} / {@code ForegroundServiceStartNotAllowedException}:
 *       если платформа всё-таки откажется запускать FGS, мы не валим процесс,
 *       а возвращаем {@code false} — caller (AgentService) корректно завершится.</li>
 *   <li>Для {@code ACTION_CONN_ACK} используется {@link PendingIntent#getForegroundService}
 *       на API 26+, чтобы соблюсти контракт {@code startForegroundService}.</li>
 *   <li>{@code POST_NOTIFICATIONS} проверяется и при показе, и оборачивается
 *       в try/catch — на случай гонки между {@code areNotificationsEnabled()}
 *       и {@code notify()}.</li>
 * </ul>
 */
public final class AgentNotifier {

    private static final String TAG = "AgentNotifier";

    /** Action, который слушает {@link AgentService#onStartCommand}. */
    public static final String ACTION_CONN_ACK = "ru.miacomsoft.scrcpy.CONN_ACK";

    /** Extras для ACTION_CONN_ACK. */
    public static final String EXTRA_SESSION = "session";
    public static final String EXTRA_ALLOW   = "allow";
    public static final String EXTRA_FROM    = "from";

    public static final String CHANNEL_STATUS   = "agent_status";
    public static final String CHANNEL_REQUESTS = "agent_requests";

    public static final int NOTIF_ID_STATUS       = 1001;
    public static final int NOTIF_ID_REQUEST_BASE = 2000;

    /**
     * Диапазон id для уведомлений о запросах.
     * Хэш сессии сворачивается в {@code [0..REQUEST_ID_RANGE)}; при коллизии
     * уведомление одной сессии заменит уведомление другой (допустимо: сессия,
     * потерявшая нотификацию, всё ещё может быть подтверждена через диалог
     * в MainActivity или через autoapprove на сервисе). 2000 слотов с запасом
     * покрывают любые реалистичные сценарии.
     */
    private static final int REQUEST_ID_RANGE = 1000;

    /**
     * Активные request-id. Используется вместо слепого цикла
     * {@code for(i=0;i<1000;i++) cancel(i)} — на каждый {@code cancel} идёт
     * отдельный IPC в NotificationManager, и старый вариант давал
     * до 1000 синхронных вызовов подряд при каждом обрыве control-канала.
     */
    private static final Set<Integer> activeRequestIds = ConcurrentHashMap.newKeySet();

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
     *
     * @return {@code true}, если {@link Service#startForeground(int, Notification)}
     *         отработал успешно; {@code false} — если платформа бросила исключение
     *         (тогда caller должен корректно завершить сервис через stopSelf).
     */
    public static boolean startForegroundConnecting(Service service,
                                                    String host, int port) {
        String text = service.getString(R.string.notif_text_connecting, host, port);
        Notification n = buildStatusNotification(service, text);
        return safeStartForeground(service, NOTIF_ID_STATUS, n);
    }

    public static boolean startForegroundConnected(Service service, String host) {
        String text = service.getString(R.string.notif_text_connected, host);
        Notification n = buildStatusNotification(service, text);
        return safeStartForeground(service, NOTIF_ID_STATUS, n);
    }

    public static boolean startForegroundDisconnected(Service service) {
        String text = service.getString(R.string.notif_text_disconnected);
        Notification n = buildStatusNotification(service, text);
        return safeStartForeground(service, NOTIF_ID_STATUS, n);
    }

    /**
     * Единая точка вызова {@link Service#startForeground(int, Notification)}
     * с защитой от падения процесса.
     * <p>
     * Ловим:
     * <ul>
     *   <li>{@link SecurityException} — на Android 14+ это типовая ошибка,
     *       если не выполнены требования к типу FGS (например, отсутствует
     *       {@code CHANGE_NETWORK_STATE} для {@code connectedDevice});</li>
     *   <li>{@link RuntimeException} — сюда попадает
     *       {@code ForegroundServiceStartNotAllowedException} (API 31+),
     *       {@code IllegalStateException} и возможные OEM-баги.</li>
     * </ul>
     * Возвращаемое значение caller использует, чтобы не запускать worker,
     * а корректно завершить сервис через {@code stopSelf()}.
     * <p>
     * На Android 7..13 исключений не бывает — метод всегда возвращает {@code true}.
     */
    private static boolean safeStartForeground(Service service, int id, Notification n) {
        try {
            service.startForeground(id, n);
            return true;
        } catch (SecurityException se) {
            Log.e(TAG, "startForeground SecurityException: " + se.getMessage(), se);
            return false;
        } catch (RuntimeException re) {
            Log.e(TAG, "startForeground failed: " + re.getMessage(), re);
            return false;
        }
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
     * <p>
     * Если POST_NOTIFICATIONS отозвано — уведомление не показывается, а в лог
     * пишется предупреждение. Пользователь может ответить через диалог в
     * {@link MainActivity} (он получит {@code pending_session}), либо через
     * autoapprove в самом сервисе.
     */
    public static void showConnRequest(Context ctx, String session, String from) {
        if (session == null || session.isEmpty()) return;

        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "POST_NOTIFICATIONS не разрешено; conn_request не показан");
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
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .addAction(0, ctx.getString(R.string.confirm_deny), denyPi)
                .addAction(0, ctx.getString(R.string.confirm_allow), allowPi);

        // Запоминаем id ДО notify(): если параллельно придёт cancelConnRequest
        // для той же сессии, cancel увидит id в Set и погасит уведомление.
        activeRequestIds.add(notifId);
        try {
            nm.notify(notifId, b.build());
        } catch (SecurityException se) {
            // Разрешение могли отозвать между areNotificationsEnabled() и notify().
            activeRequestIds.remove(notifId);
            Log.w(TAG, "notify failed (permission revoked?): " + se.getMessage());
        } catch (RuntimeException re) {
            activeRequestIds.remove(notifId);
            Log.w(TAG, "notify failed: " + re.getMessage(), re);
        }
    }

    /** Убирает уведомление о запросе (например, когда сервер прислал session_closed). */
    public static void cancelConnRequest(Context ctx, String session) {
        if (session == null || session.isEmpty()) return;
        int notifId = notifIdForSession(session);
        activeRequestIds.remove(notifId);
        NotificationManagerCompat.from(ctx).cancel(notifId);
    }

    /**
     * Убирает все уведомления о запросах.
     * Отменяются только реально показанные id — не слепой цикл на 1000 cancel.
     */
    public static void cancelAllRequests(Context ctx) {
        NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
        for (Integer id : activeRequestIds) {
            if (id != null) nm.cancel(id);
        }
        activeRequestIds.clear();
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

        int rc = requestCode * 1000 + notifIdForSession(session);

        // На API 26+ используем getForegroundService: так соблюдается контракт
        // startForegroundService() даже если сервис уже не running.
        // AgentService.onStartCommand для этого случая уже вызывает
        // startForegroundDisconnected + stopSelf — RemoteServiceException не будет.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(
                    ctx, rc, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | pendingFlagsImmutable());
        }
        return PendingIntent.getService(
                ctx, rc, i,
                PendingIntent.FLAG_UPDATE_CURRENT | pendingFlagsImmutable());
    }

    /**
     * Стабильный id уведомления по сессии.
     * {@link Math#floorMod(int, int)} корректно обрабатывает {@link Integer#MIN_VALUE}.
     */
    private static int notifIdForSession(String session) {
        if (session == null) return NOTIF_ID_REQUEST_BASE;
        int h = session.hashCode();
        return NOTIF_ID_REQUEST_BASE + Math.floorMod(h, REQUEST_ID_RANGE);
    }

    private static int pendingFlagsImmutable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return PendingIntent.FLAG_IMMUTABLE;
        }
        return 0;
    }
}