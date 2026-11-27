package ru.miacomsoft.scrcpy.util;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Хранение настроек и запомненных паролей в %USERPROFILE%\.scrcpy-proxy\.
 * Два файла: config.json (общие настройки) и passwords.json (пароли по имени устройства).
 */
public final class Config {

    private static final Path BASE_DIR =
            Paths.get(System.getProperty("user.home"), ".scrcpy-proxy");
    private static final Path CONFIG_FILE = BASE_DIR.resolve("config.json");
    private static final Path PASSWORDS_FILE = BASE_DIR.resolve("passwords.json");

    private String scrcpyArgs = "";

    // ---------- общие настройки ----------
    private String relayHost = "";
    private int relayPort = 7000;
    private String clientName = "";
    private String clientPassword = "";
    private int localPort = 5038;
    private String scrcpyPath = "scrcpy";

    // ---------- запомненные пароли Android-устройств ----------
    private final Map<String, String> savedDevicePasswords = new HashMap<>();

    private Config() {
    }

    public static Config load() {
        Config cfg = new Config();
        try {
            Files.createDirectories(BASE_DIR);
        } catch (IOException ignored) {
        }
        if (Files.exists(CONFIG_FILE)) {
            try {
                String text = Files.readString(CONFIG_FILE, StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(text);
                cfg.relayHost = o.optString("relayHost", "");
                cfg.relayPort = o.optInt("relayPort", 7000);
                cfg.clientName = o.optString("clientName", "");
                cfg.clientPassword = o.optString("clientPassword", "");
                cfg.localPort = o.optInt("localPort", 5038);
                cfg.scrcpyPath = o.optString("scrcpyPath", "scrcpy");
                cfg.scrcpyArgs = o.optString("scrcpyArgs", "");
            } catch (Exception ignored) {
            }
        }
        if (Files.exists(PASSWORDS_FILE)) {
            try {
                String text = Files.readString(PASSWORDS_FILE, StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(text);
                for (String key : o.keySet()) {
                    cfg.savedDevicePasswords.put(key, o.optString(key, ""));
                }
            } catch (Exception ignored) {
            }
        }
        return cfg;
    }

    public void save() {
        try {
            Files.createDirectories(BASE_DIR);
            JSONObject o = new JSONObject();
            o.put("relayHost", relayHost);
            o.put("relayPort", relayPort);
            o.put("clientName", clientName);
            o.put("clientPassword", clientPassword);
            o.put("localPort", localPort);
            o.put("scrcpyPath", scrcpyPath);
            o.put("scrcpyArgs", scrcpyArgs);
            Files.writeString(CONFIG_FILE, o.toString(2), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    public void saveDevicePasswords() {
        try {
            Files.createDirectories(BASE_DIR);
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : savedDevicePasswords.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            Files.writeString(PASSWORDS_FILE, o.toString(2), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    // ---------- геттеры / сеттеры ----------
    public String getRelayHost() { return relayHost; }
    public void setRelayHost(String v) { relayHost = v; }

    public int getRelayPort() { return relayPort; }
    public void setRelayPort(int v) { relayPort = v; }

    public String getClientName() { return clientName; }
    public void setClientName(String v) { clientName = v; }

    public String getClientPassword() { return clientPassword; }
    public void setClientPassword(String v) { clientPassword = v; }

    public int getLocalPort() { return localPort; }
    public void setLocalPort(int v) { localPort = v; }

    public String getScrcpyPath() { return scrcpyPath; }
    public void setScrcpyPath(String v) { scrcpyPath = v; }

    public String getDevicePassword(String deviceName) {
        return savedDevicePasswords.get(deviceName);
    }

    public void rememberDevicePassword(String deviceName, String password) {
        if (password == null || password.isEmpty()) {
            savedDevicePasswords.remove(deviceName);
        } else {
            savedDevicePasswords.put(deviceName, password);
        }
        saveDevicePasswords();
    }
    public String getScrcpyArgs() { return scrcpyArgs; }
    public void setScrcpyArgs(String v) { scrcpyArgs = v; }

    public boolean isConfigured() {
        return !relayHost.isBlank() && relayPort > 0
                && !clientName.isBlank() && !clientPassword.isBlank();
    }
}