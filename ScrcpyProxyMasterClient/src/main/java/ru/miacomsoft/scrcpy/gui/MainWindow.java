package ru.miacomsoft.scrcpy.gui;

import ru.miacomsoft.scrcpy.net.LocalAdbBridge;
import ru.miacomsoft.scrcpy.net.RelayClient;
import ru.miacomsoft.scrcpy.util.Config;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JToolBar;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;

/**
 * Главное окно Windows-клиента.
 * <p>
 * Обязанности:
 * <ul>
 *   <li>отображение списка Android-устройств (JTable);</li>
 *   <li>кнопки: Настройки / Обновить / Подключиться / Отключиться;</li>
 *   <li>управление жизненным циклом {@link RelayClient} и {@link LocalAdbBridge};</li>
 *   <li>запуск {@code scrcpy.exe} после успешного подключения;</li>
 *   <li>лог операций в нижней панели.</li>
 * </ul>
 */
public class MainWindow extends JFrame {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    private final Config config = Config.load();

    private final DefaultTableModel tableModel = new DefaultTableModel(
            new Object[]{"Устройство", "Онлайн", "Инфо"}, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable deviceTable = new JTable(tableModel);

    private final JButton settingsBtn = new JButton("Настройки");
    private final JButton refreshBtn = new JButton("Обновить");
    private final JButton connectBtn = new JButton("Подключиться");
    private final JButton disconnectBtn = new JButton("Отключиться");

    private final JLabel statusLabel = new JLabel(" ");
    private final JTextArea logArea = new JTextArea(6, 80);

    // --- сетевые компоненты ---
    private RelayClient relay;
    private LocalAdbBridge bridge;
    private ConnectDialog activeConnectDialog;

    // --- состояние ---
    private final List<RelayClient.DeviceInfo> devices = new ArrayList<>();
    private volatile boolean suppressDisconnectEvent = false;

    public MainWindow() {
        super("Scrcpy Proxy — Windows Client");
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(720, 480));
        buildUi();
        setLocationRelativeTo(null);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                onExit();
            }
        });

        if (config.isConfigured()) {
            SwingUtilities.invokeLater(this::startupConnection);
        } else {
            setStatus("Настройте подключение (кнопка «Настройки»).");
            appendLog("Конфигурация не задана. Откройте «Настройки».");
        }
    }

    // ==================================================================
    // UI
    // ==================================================================

    private void buildUi() {
        // Toolbar
        JToolBar toolbar = new JToolBar();
        toolbar.setFloatable(false);
        toolbar.add(settingsBtn);
        toolbar.addSeparator();
        toolbar.add(refreshBtn);
        toolbar.addSeparator();
        toolbar.add(connectBtn);
        toolbar.add(disconnectBtn);

        settingsBtn.addActionListener(e -> onSettings());
        refreshBtn.addActionListener(e -> onRefresh());
        connectBtn.addActionListener(e -> onConnect());
        disconnectBtn.addActionListener(e -> onDisconnect());

        // Table
        deviceTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        deviceTable.setRowHeight(22);
        deviceTable.getSelectionModel().addListSelectionListener(e -> updateButtons());
        JScrollPane tableScroll = new JScrollPane(deviceTable);

        // Log
        logArea.setEditable(false);
        logArea.setFont(new java.awt.Font("Monospaced", java.awt.Font.PLAIN, 12));
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setBorder(BorderFactory.createTitledBorder("Лог"));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, logScroll);
        split.setDividerLocation(260);
        split.setResizeWeight(0.7);

        // Status bar
        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        statusBar.add(statusLabel, BorderLayout.WEST);

        // Root
        getContentPane().setLayout(new BorderLayout());
        getContentPane().add(toolbar, BorderLayout.NORTH);
        getContentPane().add(split, BorderLayout.CENTER);
        getContentPane().add(statusBar, BorderLayout.SOUTH);

        updateButtons();
    }

    private void updateButtons() {
        boolean connected = relay != null && relay.isConnected();
        boolean hasSession = connected && relay.getCurrentSession() != null;
        boolean hasSelection = deviceTable.getSelectedRow() >= 0;

        refreshBtn.setEnabled(connected);
        connectBtn.setEnabled(connected && hasSelection && !hasSession);
        disconnectBtn.setEnabled(hasSession);
        settingsBtn.setEnabled(true);
    }

    // ==================================================================
    // Запуск и остановка сети
    // ==================================================================

    private void startupConnection() {
        try {
            connectRelayAndBridge();
        } catch (Exception e) {
            setStatus("Не удалось подключиться к relay: " + e.getMessage());
            appendLog("Ошибка подключения к relay: " + e.getMessage());
            JOptionPane.showMessageDialog(this,
                    "Не удалось подключиться к relay:\n" + e.getMessage(),
                    "Ошибка", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void connectRelayAndBridge() throws Exception {
        closeNetwork();

        relay = new RelayClient(
                config.getRelayHost(),
                config.getRelayPort(),
                config.getClientName(),
                config.getClientPassword(),
                new RelayListener());

        setStatus("Подключение к relay " + config.getRelayHost() + ":" + config.getRelayPort() + "…");
        relay.connect();  // бросит IOException при провале регистрации

        bridge = new LocalAdbBridge(relay, config.getLocalPort(), new BridgeListener());
        bridge.start();

        setStatus("Подключено к relay. Локальный ADB: 127.0.0.1:" + config.getLocalPort());
        appendLog("Регистрация на relay прошла успешно.");
        appendLog("Локальный ADB-форвардер: 127.0.0.1:" + config.getLocalPort());

        onRefresh(); // запросим первичный список
    }

    private void closeNetwork() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
        if (relay != null) {
            suppressDisconnectEvent = true;
            try {
                relay.close();
            } finally {
                relay = null;
                suppressDisconnectEvent = false;
            }
        }
        updateButtons();
    }

    private void onExit() {
        int res = JOptionPane.showConfirmDialog(this,
                "Закрыть приложение и разорвать соединения?",
                "Выход", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (res != JOptionPane.OK_OPTION) return;

        if (relay != null && relay.getCurrentSession() != null) {
            relay.requestDisconnect();
        }
        closeNetwork();
        dispose();
        System.exit(0);
    }

    // ==================================================================
    // Кнопки
    // ==================================================================

    private void onSettings() {
        boolean saved = SettingsDialog.openAndSave(this, config);
        if (!saved) return;

        // Порт или адрес могли поменяться — переподключаемся.
        appendLog("Настройки сохранены, переподключение к relay…");
        SwingUtilities.invokeLater(() -> {
            try {
                connectRelayAndBridge();
            } catch (Exception e) {
                setStatus("Ошибка переподключения: " + e.getMessage());
                appendLog("Ошибка: " + e.getMessage());
            }
        });
    }

    private void onRefresh() {
        if (relay == null || !relay.isConnected()) {
            setStatus("Нет соединения с relay.");
            return;
        }
        setStatus("Запрос списка устройств…");
        relay.requestDevices().whenComplete((list, ex) ->
                SwingUtilities.invokeLater(() -> {
                    if (ex != null) {
                        setStatus("Не удалось получить список: " + msg(ex));
                        appendLog("Ошибка запроса списка: " + msg(ex));
                    } else {
                        setStatus("Список устройств обновлён (" + list.size() + ").");
                    }
                }));
    }

    private void onConnect() {
        int row = deviceTable.getSelectedRow();
        if (row < 0) {
            JOptionPane.showMessageDialog(this, "Выберите устройство в таблице.",
                    "Не выбрано", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        String target = String.valueOf(tableModel.getValueAt(row, 0));
        boolean online = "Да".equals(tableModel.getValueAt(row, 1));
        if (!online) {
            JOptionPane.showMessageDialog(this, "Устройство «" + target + "» offline.",
                    "Недоступно", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (relay == null || !relay.isConnected()) {
            JOptionPane.showMessageDialog(this, "Нет соединения с relay.",
                    "Ошибка", JOptionPane.WARNING_MESSAGE);
            return;
        }

        ConnectDialog dlg = new ConnectDialog(this, relay, config, target);
        activeConnectDialog = dlg;
        String session;
        try {
            session = dlg.showDialog();
        } finally {
            activeConnectDialog = null;
        }
        if (session == null) {
            appendLog("Подключение к «" + target + "» отменено.");
            updateButtons();
            return;
        }

        appendLog("Подключение к «" + target + "» установлено, session=" + session);
        setStatus("Сессия активна: " + target + " (session=" + session + ")");
        updateButtons();

        launchScrcpy();
    }

    private void onDisconnect() {
        if (relay == null) return;
        int res = JOptionPane.showConfirmDialog(this,
                "Отключиться от активной сессии?",
                "Отключение", JOptionPane.OK_CANCEL_OPTION);
        if (res != JOptionPane.OK_OPTION) return;

        relay.requestDisconnect();
        appendLog("Запрошено отключение сессии.");
        setStatus("Сессия закрыта. Локальный ADB остаётся доступным.");
        updateButtons();
    }

    // ==================================================================
    // Запуск scrcpy
    // ==================================================================

    private void launchScrcpy() {
        final String localAddr = "127.0.0.1:" + config.getLocalPort();

        Thread t = new Thread(() -> {
            try {
                // 1) Очищаем старые подключения, чтобы ADB не застревал в состоянии offline
                appendLog("Сброс старых подключений ADB для " + localAddr + "…");
                runProcess("adb", "disconnect", localAddr);

                // Небольшая пауза, чтобы ADB успел забыть старое соединение
                Thread.sleep(1000);

                // 2) Подключаемся заново
                appendLog("Подключение ADB к " + localAddr + "…");
                int rc = runProcess("adb", "connect", localAddr);
                if (rc != 0) {
                    appendLog("adb connect завершился с кодом " + rc);
                }

                // 3) Ждем, пока устройство перейдет в статус "device" (готово к работе)
                appendLog("Ожидание готовности устройства…");
                int waitRc = runProcess("adb", "-s", localAddr, "wait-for-device");
                if (waitRc != 0) {
                    appendLog("ВНИМАНИЕ: Устройство не ответило (offline). Проверьте, выполнен ли 'adb tcpip 5555' на самом Android.");
                }

                // 4) Запускаем scrcpy
                String scrcpy = config.getScrcpyPath();
                File scrcpyFile = new File(scrcpy);
                String command;
                if (scrcpyFile.isFile()) {
                    command = scrcpyFile.getAbsolutePath();
                } else {
                    command = scrcpy; // из PATH
                }

                ProcessBuilder pb = new ProcessBuilder(command, "-s", localAddr);
                pb.inheritIO();
                Process p = pb.start();
                appendLog("scrcpy запущен: " + command + " -s " + localAddr);
                int scrcpyRc = p.waitFor();
                appendLog("scrcpy завершился с кодом " + scrcpyRc);

                // 5) Аккуратно отключаемся
                SwingUtilities.invokeLater(() -> {
                    if (relay != null && relay.isConnected()) {
                        relay.requestDisconnect();
                    }
                    setStatus("scrcpy завершён, сессия закрыта.");
                    updateButtons();
                });
            } catch (Exception e) {
                appendLog("Ошибка запуска: " + e.getMessage());
                SwingUtilities.invokeLater(() -> setStatus("Ошибка запуска scrcpy: " + e.getMessage()));
            }
        }, "scrcpy-launcher");
        t.setDaemon(true);
        t.start();
    }

    private int runProcess(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            Process p = pb.start();
            return p.waitFor();
        } catch (Exception e) {
            appendLog("Не удалось выполнить " + String.join(" ", cmd) + ": " + e.getMessage());
            return -1;
        }
    }

    // ==================================================================
    // Слушатель RelayClient
    // ==================================================================

    private final class RelayListener implements RelayClient.Listener {

        @Override
        public void onRegistered() {
            SwingUtilities.invokeLater(() -> {
                appendLog("Регистрация на relay подтверждена.");
                updateButtons();
            });
        }

        @Override
        public void onRegisterError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Relay отклонил регистрацию: " + reason);
                setStatus("Регистрация отклонена: " + reason);
                updateButtons();
            });
        }

        @Override
        public void onDevices(List<RelayClient.DeviceInfo> list) {
            SwingUtilities.invokeLater(() -> updateDeviceTable(list));
        }

        @Override
        public void onDeviceListChanged() {
            // RelayClient сам перезапросит список — здесь только лог.
            SwingUtilities.invokeLater(() -> appendLog("Список устройств изменился, обновляем…"));
        }

        @Override
        public void onConnectPending() {
            SwingUtilities.invokeLater(() -> {
                setStatus("Ожидание подтверждения на устройстве…");
                appendLog("Сервер ждёт подтверждения от Android.");
                ConnectDialog dlg = activeConnectDialog;
                if (dlg != null) dlg.showPendingState();
            });
        }

        @Override
        public void onConnectOk(String session) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Сервер подтвердил сессию: " + session);
                updateButtons();
            });
        }

        @Override
        public void onConnectError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("Ошибка подключения: " + reason);
                setStatus("Ошибка подключения: " + reason);
                updateButtons();
            });
        }

        @Override
        public void onDisconnectedFromServer(String reason) {
            SwingUtilities.invokeLater(() -> {
                if (suppressDisconnectEvent) return;
                appendLog("Соединение с relay потеряно: " + reason);
                setStatus("Отключено от relay: " + reason);
                closeNetwork();
                // Автоматически пробуем переподключиться через 3 секунды.
                new Thread(() -> {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ignored) {
                    }
                    SwingUtilities.invokeLater(() -> {
                        if (!isDisplayable()) return;
                        appendLog("Попытка переподключения…");
                        startupConnection();
                    });
                }, "relay-reconnect").start();
            });
        }
    }

    // ==================================================================
    // Слушатель LocalAdbBridge
    // ==================================================================

    private final class BridgeListener implements LocalAdbBridge.Listener {

        @Override
        public void onLog(String message) {
            SwingUtilities.invokeLater(() -> appendLog("[bridge] " + message));
        }

        @Override
        public void onChannelOpened(int channelNumber) {
            // Уже логируется через onLog; дублирующие сообщения не нужны.
        }

        @Override
        public void onChannelClosed(int channelNumber) {
        }

        @Override
        public void onFatalError(String reason) {
            SwingUtilities.invokeLater(() -> {
                appendLog("[bridge] FATAL: " + reason);
                setStatus("Локальный форвардер остановлен: " + reason);
            });
        }
    }

    // ==================================================================
    // Таблица и лог
    // ==================================================================

    private void updateDeviceTable(List<RelayClient.DeviceInfo> list) {
        devices.clear();
        devices.addAll(list);
        tableModel.setRowCount(0);
        for (RelayClient.DeviceInfo d : list) {
            tableModel.addRow(new Object[]{
                    d.name,
                    d.online ? "Да" : "Нет",
                    d.info
            });
        }
        updateButtons();
    }

    private void appendLog(String message) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> appendLog(message));
            return;
        }
        String line = "[" + LocalTime.now().format(TS) + "] " + message + "\n";
        logArea.append(line);
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    private void setStatus(String text) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> setStatus(text));
            return;
        }
        statusLabel.setText(text);
    }

    private static String msg(Throwable ex) {
        if (ex == null) return "unknown";
        Throwable c = ex;
        if (c instanceof CompletionException && c.getCause() != null) c = c.getCause();
        String m = c.getMessage();
        return (m == null || m.isEmpty()) ? c.getClass().getSimpleName() : m;
    }
}