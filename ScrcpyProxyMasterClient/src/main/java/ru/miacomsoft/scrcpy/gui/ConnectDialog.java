package ru.miacomsoft.scrcpy.gui;

import ru.miacomsoft.scrcpy.net.RelayClient;
import ru.miacomsoft.scrcpy.util.Config;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Модальное окно подключения к Android-устройству.
 * <p>
 * Сценарий:
 * <ol>
 *   <li>пользователь вводит пароль устройства (или он подставлен из запомненных);</li>
 *   <li>нажимает «Подключиться» → уходит {@code connect(target, pass)};</li>
 *   <li>пока сервер ждёт ответа Android-а — показывается «Ожидание подтверждения на устройстве…»;</li>
 *   <li>при успехе диалог закрывается и {@link #getSessionId()} возвращает id сессии;</li>
 *   <li>при ошибке — показывается сообщение, можно попробовать снова.</li>
 * </ol>
 * Если пользователь ставит чекбокс «Запомнить» — пароль сохраняется в {@link Config}
 * под именем устройства и подставится в следующий раз.
 * <p>
 * Отмена во время полёта: TCP-запрос уже ушёл, прервать его нельзя. Вместо
 * мгновенного {@code dispose()} ставим {@code cancelRequested}, дожидаемся
 * ответа и, если сервер успел создать сессию, сразу её закрываем
 * ({@link RelayClient#requestDisconnect()}). Иначе на сервере оставалась
 * бы «висящая» активная сессия.
 */
public class ConnectDialog extends JDialog {

    private final RelayClient relay;
    private final Config config;
    private final String targetDevice;

    private final JPasswordField passwordField = new JPasswordField(24);
    private final JCheckBox rememberCheck = new JCheckBox("Запомнить пароль");
    private final JCheckBox showPasswordCheck = new JCheckBox("Показать");
    private final JButton connectBtn = new JButton("Подключиться");
    private final JButton cancelBtn = new JButton("Отмена");
    private final JProgressBar progress = new JProgressBar();
    private final JLabel statusLabel = new JLabel(" ");

    private volatile String sessionId;
    private volatile boolean inFlight = false;

    /**
     * Пользователь нажал «Отмена»/крестик, пока запрос был в полёте.
     * По приходу ответа закроем сессию и диалог.
     */
    private volatile boolean cancelRequested = false;

    public ConnectDialog(Window owner, RelayClient relay, Config config, String targetDevice) {
        super(owner, "Подключение к " + targetDevice, ModalityType.APPLICATION_MODAL);
        this.relay = relay;
        this.config = config;
        this.targetDevice = targetDevice;
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        buildUi();
        prefill();
        pack();
        setLocationRelativeTo(owner);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                onCancel();
            }
        });
    }

    /** Показывает диалог; возвращает id сессии или null, если пользователь отменил. */
    public String showDialog() {
        setVisible(true);
        return sessionId;
    }

    public String getSessionId() {
        return sessionId;
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;

        c.gridx = 0; c.gridy = row; c.weightx = 0;
        form.add(new JLabel("Устройство:"), c);
        c.gridx = 1; c.weightx = 1;
        JLabel deviceLabel = new JLabel(targetDevice);
        deviceLabel.setFont(deviceLabel.getFont().deriveFont(java.awt.Font.BOLD));
        form.add(deviceLabel, c);

        row++;
        c.gridx = 0; c.gridy = row; c.weightx = 0;
        form.add(new JLabel("Пароль устройства:"), c);
        c.gridx = 1; c.weightx = 1;
        form.add(passwordField, c);

        row++;
        JPanel opts = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        opts.add(rememberCheck);
        opts.add(javax.swing.Box.createHorizontalStrut(12));
        opts.add(showPasswordCheck);
        c.gridx = 0; c.gridy = row; c.gridwidth = 2; c.weightx = 1;
        form.add(opts, c);

        row++;
        progress.setIndeterminate(true);
        progress.setVisible(false);
        progress.setPreferredSize(new Dimension(240, 14));
        c.gridx = 0; c.gridy = row; c.gridwidth = 2; c.weightx = 1;
        form.add(progress, c);

        row++;
        statusLabel.setForeground(new java.awt.Color(0x666666));
        c.gridx = 0; c.gridy = row; c.gridwidth = 2; c.weightx = 1;
        form.add(statusLabel, c);

        // Кнопки
        connectBtn.addActionListener(e -> onConnect());
        cancelBtn.addActionListener(e -> onCancel());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(connectBtn);
        buttons.add(cancelBtn);

        JPanel root = new JPanel(new BorderLayout());
        root.add(form, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(BorderFactory.createEmptyBorder(0, 12, 12, 12));
        bottom.add(buttons, BorderLayout.EAST);
        root.add(bottom, BorderLayout.SOUTH);

        setContentPane(root);
        getRootPane().setDefaultButton(connectBtn);

        showPasswordCheck.addActionListener(e -> {
            if (showPasswordCheck.isSelected()) {
                passwordField.setEchoChar((char) 0);
            } else {
                passwordField.setEchoChar('\u2022');
            }
        });
    }

    /** Подставляет сохранённый пароль, если он есть; иначе включает «Запомнить» по умолчанию. */
    private void prefill() {
        String saved = config.getDevicePassword(targetDevice);
        if (saved != null && !saved.isEmpty()) {
            passwordField.setText(saved);
            rememberCheck.setSelected(true);
        } else {
            rememberCheck.setSelected(false);
        }
    }

    // ------------------------------------------------------------------
    // Действия
    // ------------------------------------------------------------------

    private void onConnect() {
        if (inFlight) return;
        String pass = new String(passwordField.getPassword());
        if (pass.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "Введите пароль устройства.", "Пароль пустой",
                    JOptionPane.WARNING_MESSAGE);
            return;
        }

        cancelRequested = false;
        setBusy(true);
        statusLabel.setText("Отправка запроса на сервер…");

        relay.requestConnect(targetDevice, pass).whenComplete((session, ex) ->
                SwingUtilities.invokeLater(() -> {
                    if (cancelRequested) {
                        // Пользователь отменил, пока запрос был в полёте.
                        // Если сервер успел создать сессию — сразу её закрываем,
                        // иначе на сервере осталась бы «висящая» активная сессия.
                        if (ex == null && session != null && !session.isEmpty()) {
                            relay.requestDisconnect();
                        }
                        sessionId = null;
                        setBusy(false);
                        dispose();
                        return;
                    }
                    if (ex != null) {
                        handleError(ex);
                    } else {
                        handleSuccess(session, pass);
                    }
                }));
    }

    private void handleSuccess(String session, String pass) {
        setBusy(false);
        if (rememberCheck.isSelected()) {
            config.rememberDevicePassword(targetDevice, pass);
        } else {
            config.rememberDevicePassword(targetDevice, null);
        }
        this.sessionId = session;
        dispose();
    }

    private void handleError(Throwable ex) {
        setBusy(false);

        Throwable cause = ex;
        if (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof ExecutionException && cause.getCause() != null) {
            cause = cause.getCause();
        }

        String msg = cause == null ? "неизвестная ошибка" : cause.getMessage();
        if (msg == null || msg.isEmpty()) msg = "неизвестная ошибка";

        statusLabel.setText("Ошибка: " + msg);
        JOptionPane.showMessageDialog(this,
                "Не удалось подключиться к «" + targetDevice + "»:\n" + msg,
                "Ошибка подключения", JOptionPane.ERROR_MESSAGE);
        passwordField.requestFocusInWindow();
    }

    /**
     * Отмена.
     * <p>
     * Если запрос уже в полёте — нельзя прервать TCP, но можно дождаться
     * ответа и закрыть сессию. Ставим {@link #cancelRequested} и ждём
     * завершения future; {@code whenComplete} сделает {@code dispose()}.
     * <p>
     * Если запрос не в полёте — закрываем диалог сразу.
     */
    private void onCancel() {
        if (inFlight) {
            if (cancelRequested) {
                // Повторное нажатие — игнорируем, ждём ответа сервера.
                return;
            }
            cancelRequested = true;
            cancelBtn.setEnabled(false);
            statusLabel.setText("Отмена, ожидание ответа сервера…");
            return;
        }
        dispose();
    }

    private void setBusy(boolean busy) {
        inFlight = busy;
        connectBtn.setEnabled(!busy);
        passwordField.setEnabled(!busy);
        rememberCheck.setEnabled(!busy);
        showPasswordCheck.setEnabled(!busy);
        // При busy кнопка «Отмена» остаётся доступной, но обрабатывается
        // особым образом (см. onCancel): ждём ответа, затем закрываем сессию.
        cancelBtn.setEnabled(!cancelRequested);
        progress.setVisible(busy);
        if (busy) {
            statusLabel.setText("Ожидание подтверждения на устройстве…");
        } else {
            progress.setVisible(false);
        }
    }

    // ------------------------------------------------------------------
    // Реакция на connect_pending — вызывается из MainWindow
    // ------------------------------------------------------------------

    /** Показать промежуточное состояние «жду ответа Android». */
    public void showPendingState() {
        SwingUtilities.invokeLater(() -> {
            if (isDisplayable() && inFlight && !cancelRequested) {
                statusLabel.setText("Ожидание подтверждения на устройстве…");
            }
        });
    }
}