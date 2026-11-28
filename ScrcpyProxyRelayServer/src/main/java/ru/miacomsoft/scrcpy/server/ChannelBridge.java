package ru.miacomsoft.scrcpy.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

/**
 * Прозрачный мост между двумя data-сокетами одного ADB-канала.
 * <p>
 * Запускается <b>один раз</b> на {@link ChannelSlot} в момент, когда оба сокета
 * (Windows и Android) уже прикреплены. Два потока — по одному на направление.
 * <p>
 * Корректный EOF: после вычитывания входного потока вызывается
 * {@code shutdownOutput()} на выходном сокете, чтобы противоположная сторона
 * получила EOF и разблокировала свой встречный {@code read()}. Входной поток
 * сокета <b>не закрывается</b> (закрытие входного потока сокета закрывает
 * весь сокет по контракту Java — это ломает half-close). Сокеты целиком
 * закрываются в {@code finally} после завершения обоих потоков.
 */
public final class ChannelBridge {

    private static final int BUFFER_SIZE = 32 * 1024;

    private final ChannelSlot slot;
    private final Session session;

    public ChannelBridge(ChannelSlot slot) {
        this.slot = slot;
        this.session = slot.owner();
    }

    /**
     * Запускает два потока перекачки и блокируется, пока оба не завершатся.
     * <b>Вызывать</b> из отдельного потока (в {@code RelayServer} это делает пул).
     */
    public void run() {
        Socket win = slot.windowsSocket();
        Socket andr = slot.androidSocket();
        if (win == null || andr == null) {
            slot.close();
            return;
        }

        Thread t1 = new Thread(() -> copy(win, andr, "win->andr#"), "bridge-win-andr");
        Thread t2 = new Thread(() -> copy(andr, win, "andr->win#"), "bridge-andr-win");
        t1.setDaemon(true);
        t2.setDaemon(true);

        t1.start();
        t2.start();

        try {
            t1.join();
            t2.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            slot.close();
            session.removeChannel(slot.channelNumber());
        }
    }

    // ------------------------------------------------------------------
    // Одно направление
    // ------------------------------------------------------------------

    private void copy(Socket from, Socket to, String tag) {
        byte[] buf = new byte[BUFFER_SIZE];
        try {
            // ВАЖНО: InputStream не оборачиваем в try-with-resources и не закрываем.
            // Закрытие входного потока сокета закрывает весь сокет (контракт Java),
            // что ломает half-close и может оборвать встречное направление.
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                out.write(buf, 0, n);
                out.flush();
                session.touch();
            }
        } catch (IOException ignored) {
            // Штатный обрыв (RST, закрытие с другой стороны) — не считаем ошибкой.
        } finally {
            // Даём противоположной стороне узнать, что дальше данных не будет.
            try {
                to.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
    }
}