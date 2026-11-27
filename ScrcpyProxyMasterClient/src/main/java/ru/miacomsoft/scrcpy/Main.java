package ru.miacomsoft.scrcpy;

import ru.miacomsoft.scrcpy.gui.MainWindow;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/**
 * Точка входа Windows-клиента.
 * Запускает GUI в Event Dispatch Thread.
 */
public class Main {
    public static void main(String[] args) {
        // Системный Look&Feel (Windows-style), иначе — стандартный.
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // Не критично — оставляем дефолтный.
        }

        SwingUtilities.invokeLater(() -> {
            MainWindow window = new MainWindow();
            window.setVisible(true);
        });
    }
}