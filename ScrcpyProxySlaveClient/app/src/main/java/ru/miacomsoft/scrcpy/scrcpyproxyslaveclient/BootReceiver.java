package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Автозапуск агента после перезагрузки / обновления приложения.
 * <p>
 * Единственное условие — {@link AgentPreferences#isAutoConnect()} == {@code true}.
 * Это флаг взводится, когда пользователь нажал «Подключиться к серверу», и
 * сбрасывается, когда нажал «Отключиться». Если настройки при этом ещё и валидны
 * ({@link AgentPreferences#isConfigured()}), поднимаем {@link AgentService}.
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
        boolean auto = prefs.isAutoConnect();
        boolean configured = prefs.isConfigured();
        Log.i(TAG, "action=" + action + " autoConnect=" + auto
                + " configured=" + configured);

        if (!auto) {
            Log.i(TAG, "autoConnect=false — сервис не запускаем");
            return;
        }
        if (!configured) {
            Log.w(TAG, "autoConnect=true, но настройки не заполнены — пропускаем");
            return;
        }

        Intent svc = new Intent(context, AgentService.class);
        svc.setAction(AgentService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc);
        } else {
            context.startService(svc);
        }
        Log.i(TAG, "AgentService.requestStart отправлен");
    }
}