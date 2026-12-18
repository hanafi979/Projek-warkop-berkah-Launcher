package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MariaDbAdministratorCredentialServiceTest {
    private static final Path DATA = Path.of("C:/test/warkop-data").toAbsolutePath().normalize();
    private static final int PORT = PortableMariaDbManager.PRODUCTION_PORT;

    @Test
    void freshInstallStoresStrongCredentialBeforeChangingRootAndReturnsCopy() throws Exception {
        java.util.List<String> events = new java.util.ArrayList<>();
        MemoryStore store = new MemoryStore(events);
        FakeAccess access = new FakeAccess(DATA, PORT, null, events);
        try (var result = service(store, access).ensureCredential()) {
            char[] password = result.passwordCopy();
            try {
                assertTrue(password.length >= 40);
                assertEquals("root", store.username);
                assertArrayEquals(password, store.password);
                assertArrayEquals(password, access.password);
                assertEquals("identify", events.get(0));
                assertEquals("save", events.get(1));
                assertEquals("change", events.get(2));
                assertEquals("identify", events.get(3));
            } finally { Arrays.fill(password, '\0'); }
        }
        store.clear();
        access.clear();
    }

    @Test
    void completeInstallationWithStoredCredentialIsValidatedWithoutRotation() throws Exception {
        MemoryStore store = new MemoryStore();
        char[] existing = "already-rotated-secret".toCharArray();
        store.save("root", existing);
        FakeAccess access = new FakeAccess(DATA, PORT, existing);
        try (var result = service(store, access).ensureCredential()) {
            char[] copy = result.passwordCopy();
            try { assertArrayEquals(existing, copy); }
            finally { Arrays.fill(copy, '\0'); }
            assertFalse(access.events.contains("change"));
            assertEquals(1, access.events.stream().filter("identify"::equals).count());
        } finally { Arrays.fill(existing, '\0'); store.clear(); access.clear(); }
    }

    @Test
    void savedCredentialResumesInterruptedRotationFromVerifiedBlankRoot() throws Exception {
        MemoryStore store = new MemoryStore();
        char[] pending = "saved-before-database-change".toCharArray();
        store.save("root", pending);
        FakeAccess access = new FakeAccess(DATA, PORT, null);
        try (var result = service(store, access).ensureCredential()) {
            char[] copy = result.passwordCopy();
            try { assertArrayEquals(pending, copy); assertArrayEquals(pending, access.password); }
            finally { Arrays.fill(copy, '\0'); }
            assertTrue(access.events.contains("change"));
        } finally { Arrays.fill(pending, '\0'); store.clear(); access.clear(); }
    }

    @Test
    void nonblankRootWithoutStoredCredentialFailsClosedAndDoesNotChangePassword() {
        MemoryStore store = new MemoryStore();
        char[] unknown = "existing-unknown-secret".toCharArray();
        FakeAccess access = new FakeAccess(DATA, PORT, unknown);
        try {
            assertThrows(MariaDbAdministratorCredentialService.AuthenticationException.class,
                    () -> service(store, access).ensureCredential());
            assertFalse(store.exists());
            assertFalse(access.events.contains("change"));
        } finally { Arrays.fill(unknown, '\0'); store.clear(); access.clear(); }
    }

    @Test
    void credentialStoreFailureLeavesDatabaseRootUnchanged() {
        MemoryStore store = new MemoryStore();
        store.failSave = true;
        FakeAccess access = new FakeAccess(DATA, PORT, null);
        assertThrows(IllegalStateException.class, () -> service(store, access).ensureCredential());
        assertFalse(access.events.contains("change"));
        access.clear();
    }

    @Test
    void wrongStoredCredentialAndNonblankDatabaseAreNeverReset() {
        MemoryStore store = new MemoryStore();
        char[] saved = "credential-from-another-install".toCharArray();
        char[] actual = "different-existing-secret".toCharArray();
        store.save("root", saved);
        FakeAccess access = new FakeAccess(DATA, PORT, actual);
        try {
            assertThrows(IllegalStateException.class, () -> service(store, access).ensureCredential());
            assertFalse(access.events.contains("change"));
        } finally {
            Arrays.fill(saved, '\0'); Arrays.fill(actual, '\0'); store.clear(); access.clear();
        }
    }

    @Test
    void serverIdentityMismatchPreventsCredentialWriteAndPasswordChange() {
        MemoryStore store = new MemoryStore();
        FakeAccess access = new FakeAccess(DATA, PORT + 1, null);
        assertThrows(IllegalStateException.class, () -> service(store, access).ensureCredential());
        assertFalse(store.exists());
        assertFalse(access.events.contains("change"));
        access.clear();
    }

    private static MariaDbAdministratorCredentialService service(MemoryStore store, FakeAccess access) {
        return new MariaDbAdministratorCredentialService(store, access, DATA, PORT);
    }

    private static final class FakeAccess implements MariaDbAdministratorCredentialService.Access {
        private final Path data;
        private final int port;
        private char[] password;
        private java.util.List<String> events;
        FakeAccess(Path data, int port, char[] password) {
            this(data, port, password, new java.util.ArrayList<>());
        }
        FakeAccess(Path data, int port, char[] password, java.util.List<String> events) {
            this.data = data; this.port = port; this.password = password == null ? null : password.clone();
            this.events = events;
        }
        @Override public MariaDbAdministratorCredentialService.ServerIdentity identify(char[] supplied) throws Exception {
            events.add("identify");
            if (!Arrays.equals(password == null ? new char[0] : password, supplied))
                throw new MariaDbAdministratorCredentialService.AuthenticationException(null);
            return new MariaDbAdministratorCredentialService.ServerIdentity("11.8.10-MariaDB", port, data, "root@localhost");
        }
        @Override public void changePassword(char[] current, char[] replacement) throws Exception {
            events.add("change");
            if (!Arrays.equals(password == null ? new char[0] : password, current))
                throw new MariaDbAdministratorCredentialService.AuthenticationException(null);
            if (password != null) Arrays.fill(password, '\0');
            password = replacement.clone();
        }
        @Override public void shutdown(char[] supplied) { }
        void clear() { if (password != null) Arrays.fill(password, '\0'); password = null; }
    }

    private static final class MemoryStore implements CredentialStore {
        private final java.util.List<String> events;
        private String username;
        private char[] password;
        private boolean failSave;
        MemoryStore() { this(new java.util.ArrayList<>()); }
        MemoryStore(java.util.List<String> events) { this.events = events; }
        @Override public void save(String username, char[] password) {
            if (failSave) throw new IllegalStateException("credential store unavailable");
            events.add("save");
            this.username = username;
            if (this.password != null) Arrays.fill(this.password, '\0');
            this.password = password.clone();
        }
        @Override public Optional<? extends Credential> read() {
            if (password == null) return Optional.empty();
            return Optional.of(new Credential() {
                private char[] copy = password.clone();
                @Override public String username() { return username; }
                @Override public char[] passwordCopy() { return copy.clone(); }
                @Override public void close() { if (copy != null) { Arrays.fill(copy, '\0'); copy = null; } }
            });
        }
        @Override public boolean exists() { return password != null; }
        @Override public boolean delete() { if (password == null) return false; clear(); return true; }
        void clear() { if (password != null) Arrays.fill(password, '\0'); password = null; username = null; }
    }
}
