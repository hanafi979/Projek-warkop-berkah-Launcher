package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SensitiveLogRedactorTest {
    @Test
    void exactCredentialAndSecretValuesAreRemovedFromMessagesAndStackTraces() {
        char[] password = "test-only-password-!".toCharArray();
        String secret = "test-only-jwt-secret";
        try (var passwordRegistration = SensitiveLogRedactor.register(password);
             var secretRegistration = SensitiveLogRedactor.register(secret)) {
            RuntimeException failure = new IllegalStateException("password=" + new String(password)
                    + "; jwt secret=" + secret);
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            String redacted = SensitiveLogRedactor.redact(trace.toString());
            assertFalse(redacted.contains(new String(password)));
            assertFalse(redacted.contains(secret));
            assertTrue(redacted.contains("[REDACTED]"));
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
        assertTrue(SensitiveLogRedactor.redact("ordinary launcher event").contains("ordinary"));
    }
}
