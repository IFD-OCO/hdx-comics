package io.github.ifdoco.hdxcomics;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class Paths {
    private Paths() {}

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 15, 16));
            out.append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }

    static String key(String s) {
        return hex(digest().digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
