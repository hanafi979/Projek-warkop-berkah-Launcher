package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.junit.jupiter.api.Test;

class ApiCompatiblePasswordHasherTest {
    @Test
    void launcherHashMatchesTheStagedApiVerifierFormatAndAlgorithm() throws Exception {
        char[] password = "CoffeeAdmin2026".toCharArray();
        try {
            String stored = ApiCompatiblePasswordHasher.hash(password);
            String[] fields = stored.split("\\$", -1);
            assertEquals(4, fields.length);
            assertEquals("pbkdf2", fields[0]);
            assertEquals("210000", fields[1]);
            assertEquals(16, Base64.getDecoder().decode(fields[2]).length);
            assertEquals(32, Base64.getDecoder().decode(fields[3]).length);
            assertTrue(verifyUsingStagedApiAlgorithm(new String(password), stored));
            assertFalse(verifyUsingStagedApiAlgorithm("DifferentPassword2026", stored));
            assertTrue(ApiCompatiblePasswordHasher.verify(password, stored));
        } finally { Arrays.fill(password, '\0'); }
    }

    /** Mirrors Pbkdf2PasswordVerifier in staging/api: same parsing, JCA parameters and constant-time compare. */
    private static boolean verifyUsingStagedApiAlgorithm(String password, String storedHash) throws Exception {
        if (password == null || password.length() > 1024 || storedHash == null) return false;
        String[] parts = storedHash.split("\\$", -1);
        if (parts.length != 4 || !"pbkdf2".equals(parts[0]) || !"210000".equals(parts[1])) return false;
        byte[] salt;
        byte[] expected;
        try {
            salt = Base64.getDecoder().decode(parts[2]);
            expected = Base64.getDecoder().decode(parts[3]);
            if (salt.length != 16 || expected.length != 32) return false;
        } catch (IllegalArgumentException malformed) { return false; }
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 210000, 256);
        byte[] actual = null;
        try {
            actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
            return MessageDigest.isEqual(expected, actual);
        } finally {
            spec.clearPassword();
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(expected, (byte) 0);
            if (actual != null) Arrays.fill(actual, (byte) 0);
        }
    }
}
