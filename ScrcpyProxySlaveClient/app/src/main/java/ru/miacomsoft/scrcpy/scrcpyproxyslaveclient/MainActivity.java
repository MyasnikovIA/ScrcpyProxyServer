package ru.miacomsoft.scrcpy.scrcpyproxyslaveclient;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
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

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Единственная Activity агента.
 * <p>
 * Отвечает за:
 * <ul>
 *   <li>ввод и сохранение настроек подключения к relay;</li>
 *   <li>старт/остановку {@link AgentService};</li>
 *   <li>запрос POST_NOTIFICATIONS (Android 13+);</li>
 *   <li>показ диалога подтверждения {@code conn_request};</li>
 *   <li>открытие системных настроек «Автозапуск» и «Оптимизация батареи»;</li>
 *   <li>диагностика сети до relay (кнопка «Проверить сеть»);</li>
 *   <li><b>попытка включить ADB TCP</b> через Root (кнопка «Включить ADB TCP»).</li>
 * </ul>
 */
public class MainActivity extends AppCompatActivity {

    private static final int REQ_POST_NOTIFICATIONS = 1;

    // --- UI ---
    private EditText hostEt, portEt, nameEt, passEt, localPortEt;
    private MaterialCheckBox cbAutostart, cbAutoApprove;
    private Button saveBtn, connectBtn, disconnectBtn, btnBatteryOpt, btnAutostart, btnTestNetwork, btnEnableAdbTcp;
    private TextView statusTv, autoStateTv;

    // --- Данные ---
    private AgentPreferences prefs;

    private boolean suppressAutostartCallback = false;
    private boolean pendingStartAfterPermission = false;

    private final AgentService.StatusListener statusListener = this::onAgentStatus;

    private static final class PendingSession {
        final String session;
        final String from;
        PendingSession(String s, String f) {
            this.session = s;
            this.from    = f;
        }
    }
    private final Deque<PendingSession> pendingSessions = new ArrayDeque<>();
    private AlertDialog currentConfirmDialog;
    private AlertDialog currentAdbdDialog;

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
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        handleIntentExtras(getIntent());
        maybeShowNextConfirmDialog();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!isFinishing() && !isDestroyed() && hasWindowFocus()) {
            handleIntentExtras(intent);
            maybeShowNextConfirmDialog();
        }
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

    @Override
    protected void onDestroy() {
        if (currentConfirmDialog != null && currentConfirmDialog.isShowing()) {
            currentConfirmDialog.dismiss();
        }
        currentConfirmDialog = null;

        if (currentAdbdDialog != null && currentAdbdDialog.isShowing()) {
            currentAdbdDialog.dismiss();
        }
        currentAdbdDialog = null;

        super.onDestroy();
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
        cbAutostart     = findViewById(R.id.cb_autostart);
        cbAutoApprove   = findViewById(R.id.cb_auto_approve);
        saveBtn         = findViewById(R.id.btn_save);
        connectBtn      = findViewById(R.id.btn_connect);
        disconnectBtn   = findViewById(R.id.btn_disconnect);
        btnBatteryOpt   = findViewById(R.id.btn_battery_opt);
        btnAutostart    = findViewById(R.id.btn_autostart);
        btnTestNetwork  = findViewById(R.id.btn_test_network);
        btnEnableAdbTcp = findViewById(R.id.btn_enable_adb_tcp);
        statusTv        = findViewById(R.id.tv_status);
        autoStateTv     = findViewById(R.id.tv_auto_state);
    }

    private void bindActions() {
        saveBtn.setOnClickListener(v -> onSave());
        connectBtn.setOnClickListener(v -> onConnect());
        disconnectBtn.setOnClickListener(v -> onDisconnect());
        btnBatteryOpt.setOnClickListener(v -> openBatterySettings());
        btnAutostart.setOnClickListener(v -> openAutostartSettings());
        btnTestNetwork.setOnClickListener(v -> onTestNetwork());
        btnEnableAdbTcp.setOnClickListener(v -> onEnableAdbTcp());

        cbAutostart.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressAutostartCallback) return;
            onAutostartToggled(isChecked);
        });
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
        cbAutostart.setChecked(prefs.isAutostart());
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
        prefs.setAutostart(cbAutostart.isChecked());
        prefs.setAutoApprove(cbAutoApprove.isChecked());

        toast(getString(R.string.saved_ok));
        updateButtonsState();
        updateAutoState();
    }

    // ==================================================================
    // Чекбокс «Автозапуск после перезагрузки»
    // ==================================================================

    private void onAutostartToggled(boolean enabled) {
        if (!enabled) {
            prefs.setAutostart(false);
            prefs.setAutoConnect(false);
            AgentService.requestStop(this);
            setStatus(AgentService.Status.DISCONNECTED, getString(R.string.status_disconnected));
            updateAutoState();
            updateButtonsState();
            return;
        }

        String host = hostEt.getText().toString().trim();
        int port    = parseIntOr(portEt.getText().toString(), -1);
        String name = nameEt.getText().toString().trim();
        String pass = passEt.getText().toString();
        int localPort = parseIntOr(localPortEt.getText().toString(), -1);

        String err = AgentPreferences.validate(host, port, name, pass, localPort);
        if (err != null) {
            suppressAutostartCallback = true;
            cbAutostart.setChecked(false);
            suppressAutostartCallback = false;
            prefs.setAutostart(false);
            toast(err);
            updateAutoState();
            return;
        }

        prefs.setRelayHost(host);
        prefs.setRelayPort(port);
        prefs.setDeviceName(name);
        prefs.setDevicePassword(pass);
        prefs.setLocalAdbdPort(localPort);
        prefs.setAutoApprove(cbAutoApprove.isChecked());
        prefs.setAutostart(true);
        prefs.setAutoConnect(true);

        if (needsNotificationPermission()) {
            pendingStartAfterPermission = true;
            requestNotificationsPermissionIfNeeded();
            updateAutoState();
            updateButtonsState();
            return;
        }

        AgentService.requestStart(this);
        setStatus(AgentService.Status.CONNECTING, getString(R.string.status_connecting));
        updateAutoState();
        updateButtonsState();
    }

    // ==================================================================
    // Подключение / отключение
    // ==================================================================

    private void onConnect() {
        onSaveIfValid();
        if (!prefs.isConfigured()) return;

        if (needsNotificationPermission()) {
            pendingStartAfterPermission = true;
            requestNotificationsPermissionIfNeeded();
            return;
        }

        prefs.setAutoConnect(true);
        AgentService.requestStart(this);
        setStatus(AgentService.Status.CONNECTING, getString(R.string.status_connecting));
        updateAutoState();
        updateButtonsState();
    }

    private void onDisconnect() {
        pendingStartAfterPermission = false;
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
        prefs.setAutostart(cbAutostart.isChecked());
        prefs.setAutoApprove(cbAutoApprove.isChecked());
    }

    // ==================================================================
    // ★ НОВОЕ: Включение ADB TCP
    // ==================================================================

    private void onEnableAdbTcp() {
        btnEnableAdbTcp.setEnabled(false);
        btnEnableAdbTcp.setText("Запрос Root...");

        new Thread(() -> {
            boolean isRooted = false;
            try {
                // Проверяем наличие root
                Process p = Runtime.getRuntime().exec("su -c id");
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    isRooted = true;
                }
            } catch (Exception ignored) {}

            if (!isRooted) {
                runOnUiThread(() -> {
                    btnEnableAdbTcp.setEnabled(true);
                    btnEnableAdbTcp.setText(R.string.btn_enable_adb_tcp);
                    showNoRootDialog();
                });
                return;
            }

            // Root есть, выполняем setprop и перезапускаем adbd
            try {
                Process p = Runtime.getRuntime().exec(
                        "su -c \"setprop service.adb.tcp.port 5555; stop adbd; start adbd\"");
                p.waitFor(10, TimeUnit.SECONDS);

                // Ждём, пока adbd поднимется
                Thread.sleep(2000);

                // Проверяем, слушает ли порт
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
                    runOnUiThread(() -> {
                        btnEnableAdbTcp.setEnabled(true);
                        btnEnableAdbTcp.setText(R.string.btn_enable_adb_tcp);
                        localPortEt.setText("5555");
                        prefs.setLocalAdbdPort(5555);
                        toast("ADB TCP успешно включен на порту 5555!");
                    });
                }
            } catch (Exception e) {
                runOnUiThread(() -> {
                    btnEnableAdbTcp.setEnabled(true);
                    btnEnableAdbTcp.setText(R.string.btn_enable_adb_tcp);
                    toast("Ошибка перезапуска adbd: " + e.getMessage());
                });
            }
        }).start();
    }

    private void showNoRootDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.diag_adb_tcpip_title)
                .setMessage(R.string.diag_adb_tcpip_no_root)
                .setPositiveButton("Настройки разработчика", (d, w) -> {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ==================================================================
    // ★ Диагностика сети до relay
    // ==================================================================

    private void onTestNetwork() {
        onSaveIfValid();
        String host = prefs.getRelayHost();
        int port    = prefs.getRelayPort();
        if (host.isEmpty() || port <= 0) {
            toast("Сначала заполните host и port");
            return;
        }

        btnTestNetwork.setEnabled(false);
        btnTestNetwork.setText("Проверка…");

        new Thread(() -> {
            String report = runNetworkDiagnostics(host, port);
            runOnUiThread(() -> {
                btnTestNetwork.setEnabled(true);
                btnTestNetwork.setText(R.string.btn_test_network);
                showDiagnosticsDialog(report);
            });
        }, "net-diag").start();
    }

    private String runNetworkDiagnostics(String host, int port) {
        StringBuilder sb = new StringBuilder();
        sb.append("Host: ").append(host).append(":").append(port).append("\n\n");

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
            sb.append("Резолв: OK\n");
            for (InetAddress a : addresses) {
                sb.append("  • ").append(a.getHostAddress())
                        .append(" (").append(a instanceof java.net.Inet6Address ? "IPv6" : "IPv4")
                        .append(")\n");
            }
        } catch (UnknownHostException e) {
            sb.append("Резолв: FAILED — ").append(e.getMessage()).append("\n");
            return sb.toString();
        }
        sb.append("\n");

        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        List<Network> networks = new ArrayList<>();
        List<String> netNames = new ArrayList<>();
        if (cm != null) {
            try {
                for (Network net : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps == null) continue;
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
                    networks.add(net);
                    StringBuilder n = new StringBuilder();
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) n.append("WIFI");
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) n.append("CELL");
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) n.append("ETH");
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) n.append("VPN");
                    else n.append("OTHER");
                    netNames.add(n.toString());
                }
            } catch (RuntimeException ignored) {}
        }

        if (networks.isEmpty()) {
            sb.append("Сети с INTERNET: нет\n");
        } else {
            sb.append("Сети с INTERNET:\n");
            for (String n : netNames) sb.append("  • ").append(n).append("\n");
        }
        sb.append("\n");

        final int timeoutMs = 3000;
        boolean anyOk = false;
        List<Network> networksToTry = networks.isEmpty() ? List.of((Network) null) : networks;

        sb.append("TCP-connect (timeout ").append(timeoutMs).append(" мс):\n");
        for (int ni = 0; ni < networksToTry.size(); ni++) {
            Network net = networksToTry.get(ni);
            String netName = networks.isEmpty() ? "(default)" : netNames.get(ni);
            for (InetAddress addr : addresses) {
                String line = "  • " + netName + " → " + addr.getHostAddress() + ": ";
                Socket sock = new Socket();
                long t0 = System.currentTimeMillis();
                try {
                    if (net != null) net.bindSocket(sock);
                    sock.connect(new InetSocketAddress(addr, port), timeoutMs);
                    long dt = System.currentTimeMillis() - t0;
                    line += "OK (" + dt + " мс)";
                    anyOk = true;
                } catch (SocketTimeoutException e) {
                    line += "TIMEOUT";
                } catch (ConnectException e) {
                    line += "REFUSED";
                } catch (NoRouteToHostException e) {
                    line += "NO ROUTE";
                } catch (IOException e) {
                    line += "IO " + e.getClass().getSimpleName();
                } catch (RuntimeException e) {
                    line += "RUNTIME " + e.getClass().getSimpleName();
                } finally {
                    try { sock.close(); } catch (IOException ignored) {}
                }
                sb.append(line).append("\n");
            }
        }

        sb.append("\nИтог: ");
        if (anyOk) {
            sb.append("OK — хотя бы одна сеть достучалась до relay.");
        } else if (!networks.isEmpty()) {
            sb.append("FAILED — ни одна сеть не достучалась.");
        } else {
            sb.append("FAILED — нет ни одной сети с INTERNET.");
        }
        return sb.toString();
    }

    private void showDiagnosticsDialog(String report) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.diag_network_title)
                .setMessage(report)
                .setPositiveButton(android.R.string.ok, null)
                .show();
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
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        } else {
            toast("На этой версии Android оптимизация батареи не требуется");
        }
    }

    private void openAutostartSettings() {
        Intent[] intents = {
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                new Intent().setComponent(new ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
                new Intent().setComponent(new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
                new Intent().setComponent(new ComponentName("com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity")),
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
        boolean autostart    = prefs.isAutostart();
        boolean autoConnect  = prefs.isAutoConnect();

        String autostartText = autostart
                ? getString(R.string.status_auto_connect_armed)
                : getString(R.string.status_auto_connect_disarmed);
        String connText = autoConnect ? "подключено" : "не подключено";

        autoStateTv.setText(autostartText + " · " + connText);
        autoStateTv.setTextColor(ContextCompat.getColor(this,
                autostart ? R.color.status_green : R.color.status_gray));
    }

    private void updateButtonsState() {
        boolean auto = prefs.isAutoConnect();
        connectBtn.setEnabled(!auto);
        disconnectBtn.setEnabled(auto);

        boolean autostart = prefs.isAutostart();
        if (cbAutostart.isChecked() != autostart) {
            suppressAutostartCallback = true;
            cbAutostart.setChecked(autostart);
            suppressAutostartCallback = false;
        }
    }

    private void showAdbdHelpDialog(String detail) {
        if (currentAdbdDialog != null && currentAdbdDialog.isShowing()) {
            return;
        }
        currentAdbdDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.diag_adbd_help_title)
                .setMessage(getString(R.string.diag_adbd_help_body) + "\n\nДетали: " + detail)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener(d -> currentAdbdDialog = null)
                .show();
    }

    // ==================================================================
    // Разрешение POST_NOTIFICATIONS
    // ==================================================================

    private boolean needsNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;
    }

    private void requestNotificationsPermissionIfNeeded() {
        if (!needsNotificationPermission()) return;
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
            if (pendingStartAfterPermission) {
                pendingStartAfterPermission = false;
                prefs.setAutoConnect(true);
                AgentService.requestStart(this);
                setStatus(AgentService.Status.CONNECTING, getString(R.string.status_connecting));
                updateAutoState();
                updateButtonsState();
                return;
            }
            if (prefs.isAutoConnect() && prefs.isConfigured()) {
                AgentService.requestStart(this);
                updateAutoState();
                updateButtonsState();
            }
        } else {
            pendingStartAfterPermission = false;
            toast(getString(R.string.permission_notifications_denied));
            if (prefs.isAutostart()) {
                suppressAutostartCallback = true;
                cbAutostart.setChecked(false);
                suppressAutostartCallback = false;
                prefs.setAutostart(false);
                prefs.setAutoConnect(false);
                updateAutoState();
                updateButtonsState();
            }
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

        pendingSessions.addLast(new PendingSession(session, from == null ? "" : from));
    }

    private void maybeShowNextConfirmDialog() {
        if (currentConfirmDialog != null && currentConfirmDialog.isShowing()) {
            return;
        }
        PendingSession next = pendingSessions.pollFirst();
        if (next == null) return;
        showConfirmDialog(next);
    }

    private void showConfirmDialog(final PendingSession ps) {
        currentConfirmDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_title)
                .setMessage(getString(R.string.confirm_message, ps.from))
                .setCancelable(true)
                .setPositiveButton(R.string.confirm_allow, (d, w) ->
                        sendConnAck(ps.session, ps.from, true))
                .setNegativeButton(R.string.confirm_deny, (d, w) ->
                        sendConnAck(ps.session, ps.from, false))
                .setOnDismissListener(d -> {
                    currentConfirmDialog = null;
                    maybeShowNextConfirmDialog();
                })
                .show();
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