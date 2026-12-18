package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Exercises the credential adapter using an in-memory fake, never the user's credential store. */
class CredentialVaultTest {
    @Test
    void vaultCopiesAndClosesCredentialsThroughFakeStore() {
        FakeStore fake = new FakeStore();
        var vault = new DatabaseProvisioningService.WindowsCredentialVault(fake);
        char[] input = "unit-test-only".toCharArray();
        try {
            vault.save("fake-user", input);
            Arrays.fill(input, '\0');
            try (DatabaseProvisioningService.StoredCredential stored = vault.read().orElseThrow()) {
                assertEquals("fake-user", stored.username());
                char[] actual = stored.passwordCopy();
                try { assertArrayEquals("unit-test-only".toCharArray(), actual); }
                finally { Arrays.fill(actual, '\0'); }
            }
        } finally {
            Arrays.fill(input, '\0');
            fake.close();
        }
    }

    @Test
    void closingReturnedVaultCredentialClearsItsPassword() {
        FakeStore fake = new FakeStore();
        fake.save("fake-user", "fake-secret".toCharArray());
        try {
            var stored = new DatabaseProvisioningService.WindowsCredentialVault(fake).read().orElseThrow();
            stored.close();
            assertThrows(IllegalStateException.class, stored::passwordCopy);
        } finally { fake.close(); }
    }

    @Test
    void vaultZerosIntermediatePasswordCopyAfterStoredCredentialClonesIt() {
        final char[][] returnedCopy = {null};
        CredentialStore store = new CredentialStore() {
            @Override public void save(String username, char[] password) { }
            @Override public Optional<? extends Credential> read() {
                return Optional.of(new Credential() {
                    @Override public String username() { return "fake-user"; }
                    @Override public char[] passwordCopy() {
                        returnedCopy[0] = "temporary-only".toCharArray();
                        return returnedCopy[0];
                    }
                    @Override public void close() { }
                });
            }
            @Override public boolean exists() { return true; }
            @Override public boolean delete() { return true; }
        };
        try (var stored = new DatabaseProvisioningService.WindowsCredentialVault(store).read().orElseThrow()) {
            char[] actual = stored.passwordCopy();
            char[] expected = "temporary-only".toCharArray();
            try { assertArrayEquals(expected, actual); }
            finally { Arrays.fill(actual, '\0'); Arrays.fill(expected, '\0'); }
            assertArrayEquals(new char["temporary-only".length()], returnedCopy[0]);
        }
    }

    private static final class FakeStore implements CredentialStore, AutoCloseable {
        private String username;
        private char[] password;
        @Override public void save(String username, char[] value) {
            this.username = username;
            if (password != null) Arrays.fill(password, '\0');
            password = value.clone();
        }
        @Override public Optional<? extends Credential> read() {
            if (password == null) return Optional.empty();
            return Optional.of(new Credential() {
                private char[] copy = password.clone();
                @Override public String username() { return username; }
                @Override public char[] passwordCopy() {
                    if (copy == null) throw new IllegalStateException("Credential fake sudah dibersihkan.");
                    return copy.clone();
                }
                @Override public void close() {
                    if (copy != null) { Arrays.fill(copy, '\0'); copy = null; }
                }
            });
        }
        @Override public boolean exists() { return password != null; }
        @Override public boolean delete() {
            if (password == null) return false;
            Arrays.fill(password, '\0'); password = null; username = null; return true;
        }
        @Override public void close() { delete(); }
    }
}
