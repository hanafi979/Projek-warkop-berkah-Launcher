package com.warkop.launcher;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Creates and verifies the exact password-hash format used by the staged API. */
final class ApiCompatiblePasswordHasher {
    static final int ITERATIONS = 210_000;
    static final int SALT_BYTES = 16;
    static final int HASH_BYTES = 32;
    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiCompatiblePasswordHasher() { }

    static String hash(char[] password) {
        if (password == null || password.length == 0 || password.length > 1024) {
            throw new IllegalArgumentException("Password tidak valid untuk proses hashing.");
        }
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] derived = null;
        try {
            derived = derive(password, salt, ITERATIONS);
            return "pbkdf2$" + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                    + "$" + Base64.getEncoder().encodeToString(derived);
        } finally {
            Arrays.fill(salt, (byte) 0);
            if (derived != null) Arrays.fill(derived, (byte) 0);
        }
    }

    static boolean verify(char[] password, String storedHash) {
        if (password == null || password.length > 1024 || storedHash == null) return false;
        String[] parts = storedHash.split("\\$", -1);
        if (parts.length != 4 || !"pbkdf2".equals(parts[0])
                || !Integer.toString(ITERATIONS).equals(parts[1])) return false;
        byte[] salt = null;
        byte[] expected = null;
        try {
            salt = Base64.getDecoder().decode(parts[2]);
            expected = Base64.getDecoder().decode(parts[3]);
        } catch (IllegalArgumentException malformed) {
            if (salt != null) Arrays.fill(salt, (byte) 0);
            if (expected != null) Arrays.fill(expected, (byte) 0);
            return false;
        }
        if (salt.length != SALT_BYTES || expected.length != HASH_BYTES) {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(expected, (byte) 0);
            return false;
        }
        byte[] actual = derive(password, salt, ITERATIONS);
        try {
            return MessageDigest.isEqual(expected, actual);
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(expected, (byte) 0);
            Arrays.fill(actual, (byte) 0);
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, HASH_BYTES * 8);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Provider hashing password tidak tersedia.", failure);
        } finally {
            spec.clearPassword();
        }
    }
}
