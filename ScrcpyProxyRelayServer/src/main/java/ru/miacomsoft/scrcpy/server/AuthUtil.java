package ru.miacomsoft.scrcpy.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Хранение и проверка паролей.
 * <p>
 * Пароли в открытом виде сервер не хранит: на входе — хэш SHA-256 (Base64),
 * сравнение — constant-time, чтобы исключить timing-атаки.
 * <p>
 * Простая схема: без соли и итераций. Для реального продакшена стоит заменить
 * на PBKDF2/Argon2, но для учебной задачи этого достаточно и не требует
 * сторонних библиотек (только JDK).
 */
public final class AuthUtil {

    private AuthUtil() {
    }

    /** SHA-256 в Base64 (без переносов). */
    public static String hash(String password) {
        if (password == null) password = "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }

    /** Constant-time сравнение двух хэшей. */
    public static boolean safeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        if (x.length != y.length) return false;
        int diff = 0;
        for (int i = 0; i < x.length; i++) {
            diff |= x[i] ^ y[i];
        }
        return diff == 0;
    }

    /**
     * Проверка: соответствует ли предъявленный пароль сохранённому хэшу.
     * {@code storedHash} — то, что лежит в реестре; {@code presentedPassword} — что прислал клиент.
     */
    public static boolean verify(String presentedPassword, String storedHash) {
        if (storedHash == null || storedHash.isEmpty()) return false;
        return safeEquals(hash(presentedPassword), storedHash);
    }
}