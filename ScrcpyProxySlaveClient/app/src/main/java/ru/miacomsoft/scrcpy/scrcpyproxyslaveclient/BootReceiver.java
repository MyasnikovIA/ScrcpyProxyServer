package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Автозапуск агента после перезагрузки / обновления приложения.
 * <p>
 * Условия для запуска {@link AgentService}:
 * <ul>
 *   <li>{@link AgentPreferences#isAutostart()} == {@code true} —
 *       пользователь включил чекбокс «Запускать автоматически после
 *       перезагрузки» в UI;</li>
 *   <li>{@link AgentPreferences#isConfigured()} == {@code true} —
 *       заполнены все обязательные настройки (host/port/name/pass/adbd-port).</li>
 * </ul>
 * Шлём {@code ACTION_START}: сервис в {@code onStartCommand} взведёт
 * {@code autoConnect = true} и начнёт подключение к relay.
 * <p>
 * На Android 8+ фоновый старт сервиса запрещён, но для BOOT_COMPLETED сделано
 * исключение через {@code startForegroundService()}.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        AgentPreferences prefs = AgentPreferences.of(context);
        boolean autostart  = prefs.isAutostart();
        boolean configured = prefs.isConfigured();
        Log.i(TAG, "action=" + action + " autostart=" + autostart
                + " configured=" + configured);

        if (!autostart) {
            Log.i(TAG, "autostart=false — сервис не запускаем");
            return;
        }
        if (!configured) {
            Log.w(TAG, "autostart=true, но настройки не заполнены — пропускаем");
            return;
        }

        Intent svc = new Intent(context, AgentService.class);
        svc.setAction(AgentService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc);
        } else {
            context.startService(svc);
        }
        Log.i(TAG, "AgentService ACTION_START отправлен по автозапуску");
    }
}