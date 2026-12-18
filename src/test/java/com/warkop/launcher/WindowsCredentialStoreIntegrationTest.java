package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Opt-in native integration tests. They touch only a fresh dummy credential target. */
@EnabledIfSystemProperty(named = "warkop.credential.store.live", matches = "true")
class WindowsCredentialStoreIntegrationTest {
    private WindowsCredentialStore store;

    @BeforeEach
    void createIsolatedTarget() {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .startsWith("windows"), "Windows Credential Manager integration test requires Windows.");
        String target = "WarkopTestCredential-" + UUID.randomUUID().toString().replace("-", "");
        store = new WindowsCredentialStore(target);
    }

    @AfterEach
    void removeOnlyDummyCredentialCreatedByThisTest() {
        if (store != null) store.delete();
    }

    @Test
    void savesAndReadsOnlyDummyCredential() {
        char[] expected = "test-only-not-a-database-password".toCharArray();
        try {
            store.save("test-user", expected);
            Optional<WindowsCredentialStore.Credential> result = store.read();
            assertTrue(result.isPresent());
            try (WindowsCredentialStore.Credential credential = result.orElseThrow()) {
                assertEquals("test-user", credential.username());
                char[] actual = credential.passwordCopy();
                try { assertArrayEquals(expected, actual); }
                finally { Arrays.fill(actual, '\0'); }
            }
        } finally { Arrays.fill(expected, '\0'); }
    }

    @Test
    void missingDummyCredentialReturnsEmpty() {
        assertFalse(store.exists());
        assertTrue(store.read().isEmpty());
    }

    @Test
    void explicitlyDeletesOnlyDummyCredential() {
        char[] password = "temporary-test-value".toCharArray();
        try {
            store.save("test-user", password);
            assertTrue(store.delete());
            assertFalse(store.exists());
            assertFalse(store.delete());
        } finally { Arrays.fill(password, '\0'); }
    }
}
