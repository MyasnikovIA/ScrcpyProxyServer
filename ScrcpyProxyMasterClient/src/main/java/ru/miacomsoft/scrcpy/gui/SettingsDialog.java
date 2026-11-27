package ru.miacomsoft.scrcpy.gui;

import ru.miacomsoft.scrcpy.util.Config;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.io.File;

/**
 * Модальное окно настроек Windows-клиента.
 */
public class SettingsDialog extends JDialog {

    private final Config config;

    private final JTextField hostField = new JTextField(24);
    private final JSpinner portSpinner = new JSpinner(new SpinnerNumberModel(7000, 1, 65535, 1));
    private final JTextField clientNameField = new JTextField(24);
    private final JPasswordField clientPasswordField = new JPasswordField(24);
    private final JSpinner localPortSpinner = new JSpinner(new SpinnerNumberModel(5038, 1024, 65535, 1));
    private final JTextField scrcpyPathField = new JTextField(24);
    private final JTextField scrcpyArgsField = new JTextField(24);

    private boolean saved = false;

    public SettingsDialog(Window owner, Config config) {
        super(owner, "Настройки", ModalityType.APPLICATION_MODAL);
        this.config = config;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        buildUi();
        loadFromConfig();
        pack();
        setLocationRelativeTo(owner);
    }

    public boolean showDialog() {
        setVisible(true);
        return saved;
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
        addRow(form, c, row++, "Relay-сервер (хост):", hostField);
        addRow(form, c, row++, "Relay-сервер (порт):", portSpinner);
        addRow(form, c, row++, "Имя Windows-клиента:", clientNameField);
        addRow(form, c, row++, "Пароль Windows-клиента:", clientPasswordField);
        addRow(form, c, row++, "Локальный порт ADB:", localPortSpinner);

        // Путь к scrcpy + кнопка обзора
        JPanel scrcpyRow = new JPanel(new BorderLayout(4, 0));
        scrcpyRow.add(scrcpyPathField, BorderLayout.CENTER);
        JButton browseBtn = new JButton("…");
        browseBtn.setPreferredSize(new Dimension(30, 26));
        browseBtn.addActionListener(e -> chooseScrcpy());
        scrcpyRow.add(browseBtn, BorderLayout.EAST);

        JLabel scrcpyLabel = new JLabel("Путь к scrcpy.exe:");
        c.gridx = 0; c.gridy = row; c.weightx = 0; form.add(scrcpyLabel, c);
        c.gridx = 1; c.weightx = 1; form.add(scrcpyRow, c);

        // Дополнительные аргументы scrcpy
        row++;
        addRow(form, c, row, "Доп. аргументы scrcpy:", scrcpyArgsField);

        // Кнопки
        JButton okBtn = new JButton("Сохранить");
        JButton cancelBtn = new JButton("Отмена");
        okBtn.addActionListener(e -> onSave());
        cancelBtn.addActionListener(e -> dispose());

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(okBtn);
        buttons.add(cancelBtn);

        JPanel root = new JPanel(new BorderLayout());
        root.add(form, BorderLayout.CENTER);
        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setBorder(BorderFactory.createEmptyBorder(0, 12, 12, 12));
        bottom.add(buttons, BorderLayout.EAST);
        root.add(bottom, BorderLayout.SOUTH);

        setContentPane(root);
        getRootPane().setDefaultButton(okBtn);
    }

    private void addRow(JPanel form, GridBagConstraints c, int row, String label, java.awt.Component field) {
        c.gridx = 0; c.gridy = row; c.weightx = 0;
        form.add(new JLabel(label), c);
        c.gridx = 1; c.weightx = 1;
        form.add(field, c);
    }

    // ------------------------------------------------------------------
    // Загрузка / сохранение
    // ------------------------------------------------------------------

    private void loadFromConfig() {
        hostField.setText(config.getRelayHost());
        portSpinner.setValue(config.getRelayPort());
        clientNameField.setText(config.getClientName());
        clientPasswordField.setText(config.getClientPassword());
        localPortSpinner.setValue(config.getLocalPort());
        scrcpyPathField.setText(config.getScrcpyPath());
        scrcpyArgsField.setText(config.getScrcpyArgs());
    }

    private void onSave() {
        String host = hostField.getText().trim();
        int port = ((Number) portSpinner.getValue()).intValue();
        String name = clientNameField.getText().trim();
        String pass = new String(clientPasswordField.getPassword());
        int localPort = ((Number) localPortSpinner.getValue()).intValue();
        String scrcpy = scrcpyPathField.getText().trim();
        String scrcpyArgs = scrcpyArgsField.getText().trim();

        if (host.isEmpty()) {
            warn("Укажите адрес relay-сервера.");
            return;
        }
        if (name.isEmpty()) {
            warn("Укажите имя Windows-клиента.");
            return;
        }
        if (pass.isEmpty()) {
            warn("Укажите пароль Windows-клиента.");
            return;
        }
        if (scrcpy.isEmpty()) {
            scrcpy = "scrcpy"; // предполагаем, что в PATH
        }

        config.setRelayHost(host);
        config.setRelayPort(port);
        config.setClientName(name);
        config.setClientPassword(pass);
        config.setLocalPort(localPort);
        config.setScrcpyPath(scrcpy);
        config.setScrcpyArgs(scrcpyArgs);
        config.save();

        saved = true;
        dispose();
    }

    // ------------------------------------------------------------------
    // Выбор файла scrcpy.exe
    // ------------------------------------------------------------------

    private void chooseScrcpy() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Выберите scrcpy.exe");
        String current = scrcpyPathField.getText();
        if (!current.isEmpty()) {
            File f = new File(current);
            if (f.isFile()) chooser.setSelectedFile(f);
            else if (f.isDirectory()) chooser.setCurrentDirectory(f);
        }
        int res = chooser.showOpenDialog(this);
        if (res == JFileChooser.APPROVE_OPTION) {
            scrcpyPathField.setText(chooser.getSelectedFile().getAbsolutePath());
        }
    }

    private void warn(String message) {
        JOptionPane.showMessageDialog(this, message, "Проверьте настройки",
                JOptionPane.WARNING_MESSAGE);
    }

    // ------------------------------------------------------------------
    // Удобный статический шорткат
    // ------------------------------------------------------------------

    public static boolean openAndSave(Window owner, Config config) {
        SettingsDialog dlg = new SettingsDialog(owner, config);
        return dlg.showDialog();
    }
}