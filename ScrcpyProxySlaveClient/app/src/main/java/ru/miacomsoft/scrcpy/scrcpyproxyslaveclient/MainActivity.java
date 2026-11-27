package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.checkbox.MaterialCheckBox;

/**
 * Единственная Activity агента.
 */
public class MainActivity extends AppCompatActivity {

    private static final int REQ_POST_NOTIFICATIONS = 1;

    // --- UI ---
    private EditText hostEt, portEt, nameEt, passEt, localPortEt;
    private MaterialCheckBox cbAutoApprove;
    private Button saveBtn, connectBtn, disconnectBtn, btnBatteryOpt, btnAutostart;
    private TextView statusTv, autoStateTv;

    // --- Данные ---
    private AgentPreferences prefs;

    // --- Подписка на статус ---
    private final AgentService.StatusListener statusListener = this::onAgentStatus;

    // --- Отложенный диалог подтверждения ---
    private String pendingSession;
    private String pendingFrom;

    // ==================================================================
    // Lifecycle
    // ==================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = AgentPreferences.of(this);

        bindViews();
        loadSettings();
        bindActions();
        handleIntentExtras(getIntent());
        requestNotificationsPermissionIfNeeded();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntentExtras(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentService.setStatusListener(statusListener);
        updateAutoState();
        updateButtonsState();
    }

    @Override
    protected void onPause() {
        AgentService.setStatusListener(null);
        super.onPause();
    }

    // ==================================================================
    // Привязка UI
    // ==================================================================

    private void bindViews() {
        hostEt          = findViewById(R.id.et_relay_host);
        portEt          = findViewById(R.id.et_relay_port);
        nameEt          = findViewById(R.id.et_device_name);
        passEt          = findViewById(R.id.et_device_password);
        localPortEt     = findViewById(R.id.et_local_adbd_port);
        cbAutoApprove   = findViewById(R.id.cb_auto_approve);
        saveBtn         = findViewById(R.id.btn_save);
        connectBtn      = findViewById(R.id.btn_connect);
        disconnectBtn   = findViewById(R.id.btn_disconnect);
        btnBatteryOpt   = findViewById(R.id.btn_battery_opt);
        btnAutostart    = findViewById(R.id.btn_autostart);
        statusTv        = findViewById(R.id.tv_status);
        autoStateTv     = findViewById(R.id.tv_auto_state);
    }

    private void bindActions() {
        saveBtn.setOnClickListener(v -> onSave());
        connectBtn.setOnClickListener(v -> onConnect());
        disconnectBtn.setOnClickListener(v -> onDisconnect());
        btnBatteryOpt.setOnClickListener(v -> openBatterySettings());
        btnAutostart.setOnClickListener(v -> openAutostartSettings());
    }

    // ==================================================================
    // Загрузка / сохранение настроек
    // ==================================================================

    private void loadSettings() {
        hostEt.setText(prefs.getRelayHost());
        portEt.setText(String.valueOf(prefs.getRelayPort()));
        nameEt.setText(prefs.getDeviceName());
        passEt.setText(prefs.getDevicePassword());
        localPortEt.setText(String.valueOf(prefs.getLocalAdbdPort()));
        cbAutoApprove.setChecked(prefs.isAutoApprove());
        updateAutoState();
    }

    private void onSave() {
        String host = hostEt.getText().toString().trim();
        int port    = parseIntOr(portEt.getText().toString(), -1);
        String name = nameEt.getText().toString().trim();
        String pass = passEt.getText().toString();
        int localPort = parseIntOr(localPortEt.getText().toString(), -1);

        String err = AgentPreferences.validate(host, port, name, pass, localPort);
        if (err != null) {
            toast(err);
            return;
        }

        prefs.setRelayHost(host);
        prefs.setRelayPort(port);
        prefs.setDeviceName(name);
        prefs.setDevicePassword(pass);
        prefs.setLocalAdbdPort(localPort);
        prefs.setAutoApprove(cbAutoApprove.isChecked());

        toast(getString(R.string.saved_ok));
        updateButtonsState();
    }

    // ==================================================================
    // Подключение / отключение
    // ==================================================================

    private void onConnect() {
        onSaveIfValid();
        if (!prefs.isConfigured()) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestNotificationsPermissionIfNeeded();
                return;
            }
        }

        prefs.setAutoConnect(true);
        AgentService.requestStart(this);
        setStatus(AgentService.Status.CONNECTING, getString(R.string.status_connecting));
        updateAutoState();
        updateButtonsState();
    }

    private void onDisconnect() {
        prefs.setAutoConnect(false);
        AgentService.requestStop(this);
        setStatus(AgentService.Status.DISCONNECTED, getString(R.string.status_disconnected));
        updateAutoState();
        updateButtonsState();
    }

    private void onSaveIfValid() {
        String host = hostEt.getText().toString().trim();
        int port = parseIntOr(portEt.getText().toString(), -1);
        String name = nameEt.getText().toString().trim();
        String pass = passEt.getText().toString();
        int localPort = parseIntOr(localPortEt.getText().toString(), -1);
        if (AgentPreferences.validate(host, port, name, pass, localPort) != null) return;

        prefs.setRelayHost(host);
        prefs.setRelayPort(port);
        prefs.setDeviceName(name);
        prefs.setDevicePassword(pass);
        prefs.setLocalAdbdPort(localPort);
        prefs.setAutoApprove(cbAutoApprove.isChecked());
    }

    // ==================================================================
    // Системные разрешения (Батарея и Автозапуск)
    // ==================================================================

    private void openBatterySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("Оптимизация батареи уже отключена");
                return;
            }
            try {
                Intent intent = new Intent();
                intent.setAction(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception e) {
                // Если производитель заблокировал этот экран, открываем общий список
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } else {
            toast("На этой версии Android оптимизация батареи не требуется");
        }
    }

    private void openAutostartSettings() {
        // Массив известных Intent'ов для разных производителей
        Intent[] intents = {
                // Xiaomi / Redmi / POCO
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                // Huawei / Honor
                new Intent().setComponent(new ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
                // Oppo / Realme
                new Intent().setComponent(new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
                // Vivo
                new Intent().setComponent(new ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
                // Letv / LeEco (часто на ТВ-приставках)
                new Intent().setComponent(new ComponentName("com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity")),
                // Asus
                new Intent().setComponent(new ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"))
        };

        boolean found = false;
        for (Intent intent : intents) {
            try {
                if (getPackageManager().resolveActivity(intent, 0) != null) {
                    startActivity(intent);
                    found = true;
                    break;
                }
            } catch (Exception ignored) {}
        }

        if (!found) {
            // Если ничего не нашли (например, чистый Android TV), открываем настройки приложения.
            // Пользователь сможет вручную найти пункт "Автозапуск" или "Разрешения".
            toast("Спец. настройки не найдены. Открываем настройки приложения.");
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        }
    }

    // ==================================================================
    // Статус
    // ==================================================================

    private void onAgentStatus(AgentService.Status status, String detail) {
        runOnUiThread(() -> {
            setStatus(status, detail);
            if (status == AgentService.Status.ERROR
                    && detail != null
                    && detail.contains("adbd не слушает")) {
                showAdbdHelpDialog(detail);
            }
        });
    }

    private void setStatus(AgentService.Status status, String detail) {
        String text;
        int color;
        switch (status) {
            case CONNECTED -> {
                text = getString(R.string.status_connected)
                        + (detail != null && !detail.isEmpty() ? ": " + detail : "");
                color = ContextCompat.getColor(this, R.color.status_green);
            }
            case CONNECTING -> {
                text = getString(R.string.status_connecting)
                        + (detail != null && !detail.isEmpty() ? ": " + detail : "");
                color = ContextCompat.getColor(this, R.color.status_orange);
            }
            case ERROR -> {
                text = getString(R.string.status_error, detail == null ? "" : detail);
                color = ContextCompat.getColor(this, R.color.status_red);
            }
            default -> {
                text = getString(R.string.status_disconnected)
                        + (detail != null && !detail.isEmpty() ? " (" + detail + ")" : "");
                color = ContextCompat.getColor(this, R.color.status_gray);
            }
        }
        statusTv.setText(text);
        statusTv.setTextColor(color);
        updateButtonsState();
    }

    private void updateAutoState() {
        if (prefs.isAutoConnect()) {
            autoStateTv.setText(getString(R.string.status_auto_connect_armed));
            autoStateTv.setTextColor(ContextCompat.getColor(this, R.color.status_green));
        } else {
            autoStateTv.setText(getString(R.string.status_auto_connect_disarmed));
            autoStateTv.setTextColor(ContextCompat.getColor(this, R.color.status_gray));
        }
    }

    private void updateButtonsState() {
        boolean auto = prefs.isAutoConnect();
        connectBtn.setEnabled(!auto);
        disconnectBtn.setEnabled(auto);
    }

    private void showAdbdHelpDialog(String detail) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.diag_adbd_help_title)
                .setMessage(getString(R.string.diag_adbd_help_body) + "\n\nДетали: " + detail)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    // ==================================================================
    // Разрешение POST_NOTIFICATIONS
    // ==================================================================

    private void requestNotificationsPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;

        ActivityCompat.requestPermissions(this,
                new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQ_POST_NOTIFICATIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_POST_NOTIFICATIONS) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (prefs.isAutoConnect() && prefs.isConfigured()) {
                AgentService.requestStart(this);
            }
        } else {
            toast(getString(R.string.permission_notifications_denied));
        }
    }

    // ==================================================================
    // Обработка pending_session из уведомления
    // ==================================================================

    private void handleIntentExtras(Intent intent) {
        if (intent == null) return;
        String session = intent.getStringExtra("pending_session");
        String from    = intent.getStringExtra("pending_from");
        intent.removeExtra("pending_session");
        intent.removeExtra("pending_from");
        if (TextUtils.isEmpty(session)) return;
        this.pendingSession = session;
        this.pendingFrom = from == null ? "" : from;
        showConfirmDialog();
    }

    private void showConfirmDialog() {
        if (TextUtils.isEmpty(pendingSession)) return;
        final String session = pendingSession;
        final String from = pendingFrom;
        new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_title)
                .setMessage(getString(R.string.confirm_message, from))
                .setCancelable(true)
                .setPositiveButton(R.string.confirm_allow, (d, w) ->
                        sendConnAck(session, from, true))
                .setNegativeButton(R.string.confirm_deny, (d, w) ->
                        sendConnAck(session, from, false))
                .show();
        pendingSession = null;
        pendingFrom = null;
    }

    private void sendConnAck(String session, String from, boolean allow) {
        Intent i = new Intent(this, AgentService.class);
        i.setAction(AgentNotifier.ACTION_CONN_ACK);
        i.putExtra(AgentNotifier.EXTRA_SESSION, session);
        i.putExtra(AgentNotifier.EXTRA_ALLOW, allow);
        i.putExtra(AgentNotifier.EXTRA_FROM, from);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    // ==================================================================
    // Мелочи
    // ==================================================================

    private static int parseIntOr(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}