package ru.miacomsoft.scrcpy.server;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Обёртка над control-сокетом (JSON-lines).
 * <p>
 * Один экземпляр = одно TCP-соединение, зарегистрированное как control
 * (Android или Windows). Метод {@link #send(JSONObject)} потокобезопасен.
 * Чтение выполняет отдельный поток в {@code ControlSession}, он же вызывает {@link #close()}.
 */
public final class ControlConnection {

    private final Socket socket;
    private final BufferedWriter writer;
    private final BufferedReader reader;
    private final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
    private volatile boolean closed = false;

    public ControlConnection(Socket socket) throws IOException {
        this.socket = socket;
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        this.writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    public BufferedReader reader() {
        return reader;
    }

    public void touch() {
        lastActivity.set(System.currentTimeMillis());
    }

    public long lastActivity() {
        return lastActivity.get();
    }

    public boolean isClosed() {
        return closed || socket.isClosed();
    }

    /**
     * Потокобезопасная отправка JSON-строки. Возвращает false, если сокет уже закрыт.
     */
    public boolean send(JSONObject obj) {
        if (obj == null) return false;
        synchronized (this) {
            if (closed || socket.isClosed()) return false;
            try {
                writer.write(obj.toString());
                writer.write('\n');
                writer.flush();
                return true;
            } catch (IOException e) {
                close();
                return false;
            }
        }
    }

    public void close() {
        if (closed) return;
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    public Socket socket() {
        return socket;
    }

    @Override
    public String toString() {
        return "control@" + (socket.getRemoteSocketAddress() == null
                ? "?" : socket.getRemoteSocketAddress().toString());
    }
}