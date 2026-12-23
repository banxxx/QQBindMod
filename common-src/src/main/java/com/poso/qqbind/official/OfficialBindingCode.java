package com.poso.qqbind.official;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * Six-character official binding code: two routing-tag characters followed by
 * four random characters in Crockford Base32 (I, L, O and U are not emitted).
 * The routing tag is derived from the configured serverId so a chat plugin can
 * select candidate servers without probing every server in the group.
 */
public final class OfficialBindingCode {
    public static final String ALPHABET = alphabet();
    public static final int LENGTH = 6;
    public static final int TAG_LENGTH = 2;
    public static final int RANDOM_LENGTH = 4;
    private static final int TAG_SPACE = 32 * 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private OfficialBindingCode() { }

    private static String alphabet() {
        StringBuilder value = new StringBuilder(32);
        for (char c = '0'; c <= '9'; c++) value.append(c);
        for (char c = 'A'; c <= 'Z'; c++) {
            if ("ILOU".indexOf(c) < 0) value.append(c);
        }
        return value.toString();
    }

    /** Returns the canonical uppercase code, or null when the input is not a valid six-character code. */
    public static String normalize(String value) {
        if (value == null || value.length() != LENGTH) return null;
        char[] result = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') c = (char) (c - ('a' - 'A'));
            if (c == 'O') c = '0';
            else if (c == 'I' || c == 'L') c = '1';
            if (ALPHABET.indexOf(c) < 0) return null;
            result[i] = c;
        }
        return new String(result);
    }

    public static boolean isValid(String value) {
        return normalize(value) != null;
    }

    /** Deterministic two-character routing tag for a serverId. */
    public static String tagForServer(String serverId) {
        if (serverId == null) throw new IllegalArgumentException("serverId");
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                    .digest(serverId.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        int value = (((digest[0] & 0xFF) << 8) | (digest[1] & 0xFF)) & (TAG_SPACE - 1);
        return new String(new char[]{
                ALPHABET.charAt(value >>> 5),
                ALPHABET.charAt(value & 31)
        });
    }

    /** Generates a complete code carrying this server's routing tag and a random suffix. */
    public static String randomCode(String serverId) {
        int value = RANDOM.nextInt(1 << 20);
        char[] suffix = new char[RANDOM_LENGTH];
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            suffix[i] = ALPHABET.charAt((value >>> (15 - i * 5)) & 31);
        }
        return tagForServer(serverId) + new String(suffix);
    }
}
