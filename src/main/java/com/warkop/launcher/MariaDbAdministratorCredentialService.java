package com.warkop.launcher;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.security.SecureRandom;

/** Creates or recovers the portable MariaDB administrator secret without putting it in process arguments. */
final class MariaDbAdministratorCredentialService {
    static final String ADMIN_USERNAME = "root";
    static final String EXPECTED_CURRENT_USER = "root@localhost";
    private static final String VERSION_PREFIX = "11.8.10";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final CredentialStore store;
    private final Access access;
    private final Path expectedDataDirectory;
    private final int expectedPort;

    static MariaDbAdministratorCredentialService forProduction(Path dataDirectory) {
        int port = PortableMariaDbManager.PRODUCTION_PORT;
        String url = MariaDbEndpoints.PRODUCTION_ADMIN_URL;
        return new MariaDbAdministratorCredentialService(
                WindowsCredentialStore.forMariaDbAdministrator(),
                jdbcAccess(dataDirectory, port), dataDirectory, port);
    }

    static Access jdbcAccess(Path dataDirectory, int port) {
        if (port != PortableMariaDbManager.PRODUCTION_PORT) {
            throw new IllegalArgumentException("Port administrator MariaDB tidak diizinkan.");
        }
        return new JdbcAccess(MariaDbEndpoints.PRODUCTION_ADMIN_URL, dataDirectory, port);
    }

    MariaDbAdministratorCredentialService(CredentialStore store, Access access,
                                          Path expectedDataDirectory, int expectedPort) {
        this.store = Objects.requireNonNull(store);
        this.access = Objects.requireNonNull(access);
        this.expectedDataDirectory = Objects.requireNonNull(expectedDataDirectory).toAbsolutePath().normalize();
        this.expectedPort = expectedPort;
    }

    AdminCredential ensureCredential() throws Exception {
        Optional<? extends CredentialStore.Credential> stored = store.read();
        if (stored.isPresent()) {
            try (CredentialStore.Credential credential = stored.orElseThrow()) {
                if (!ADMIN_USERNAME.equals(credential.username())) {
                    throw new IllegalStateException("Credential administrator portable tidak cocok. Database tidak diubah.");
                }
                char[] password = credential.passwordCopy();
                try {
                    try (SensitiveLogRedactor.Registration ignored = SensitiveLogRedactor.register(password)) {
                        try {
                            verifyExpectedIdentity(access.identify(password));
                        } catch (AuthenticationException staleCredential) {
                            recoverPendingRotation(password);
                        }
                        return new AdminCredential(password);
                    }
                } finally {
                    Arrays.fill(password, '\0');
                }
            }
        }

        char[] emptyPassword = new char[0];
        verifyExpectedIdentity(access.identify(emptyPassword));
        char[] generatedPassword = createStrongPassword();
        try (SensitiveLogRedactor.Registration ignored = SensitiveLogRedactor.register(generatedPassword)) {
            // Persist first: if the process stops before ALTER USER, the next launch can safely resume.
            store.save(ADMIN_USERNAME, generatedPassword);
            access.changePassword(emptyPassword, generatedPassword);
            verifyExpectedIdentity(access.identify(generatedPassword));
            return new AdminCredential(generatedPassword);
        } finally {
            Arrays.fill(generatedPassword, '\0');
        }
    }

    static AdminCredential readStoredCredential(CredentialStore store) {
        Optional<? extends CredentialStore.Credential> stored = store.read();
        if (stored.isEmpty()) throw new IllegalStateException("Credential administrator MariaDB tidak tersedia.");
        try (CredentialStore.Credential credential = stored.orElseThrow()) {
            if (!ADMIN_USERNAME.equals(credential.username())) {
                throw new IllegalStateException("Credential administrator MariaDB tidak cocok.");
            }
            char[] password = credential.passwordCopy();
            try (SensitiveLogRedactor.Registration ignored = SensitiveLogRedactor.register(password)) {
                return new AdminCredential(password);
            }
            finally { Arrays.fill(password, '\0'); }
        }
    }

    private void recoverPendingRotation(char[] savedPassword) throws Exception {
        char[] blank = new char[0];
        try {
            verifyExpectedIdentity(access.identify(blank));
        } catch (AuthenticationException noPendingRotation) {
            throw new IllegalStateException("Credential administrator tidak dapat membuka MariaDB. Tidak ada password yang direset; diperlukan pemulihan manual.", noPendingRotation);
        }
        // A saved secret plus a verified blank-root login means a previous rotation stopped before completion.
        access.changePassword(blank, savedPassword);
        verifyExpectedIdentity(access.identify(savedPassword));
    }

    private void verifyExpectedIdentity(ServerIdentity identity) {
        Path actualData = identity.dataDirectory().toAbsolutePath().normalize();
        if (!identity.version().startsWith(VERSION_PREFIX) || identity.port() != expectedPort
                || !actualData.equals(expectedDataDirectory)
                || !EXPECTED_CURRENT_USER.equalsIgnoreCase(identity.currentUser())) {
            throw new IllegalStateException("Identitas server MariaDB tidak sesuai. Kredensial dan database tidak diubah.");
        }
    }

    private static char[] createStrongPassword() {
        byte[] entropy = new byte[32];
        byte[] encoded = null;
        try {
            RANDOM.nextBytes(entropy);
            encoded = Base64.getUrlEncoder().withoutPadding().encode(entropy);
            char[] password = new char[encoded.length];
            for (int i = 0; i < encoded.length; i++) password[i] = (char) (encoded[i] & 0xff);
            return password;
        } finally {
            Arrays.fill(entropy, (byte) 0);
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
        }
    }

    interface Access {
        ServerIdentity identify(char[] password) throws Exception;
        void changePassword(char[] currentPassword, char[] replacementPassword) throws Exception;
        void shutdown(char[] password) throws Exception;
    }

    record ServerIdentity(String version, int port, Path dataDirectory, String currentUser) { }

    static final class AuthenticationException extends Exception {
        AuthenticationException(Throwable cause) { super("Autentikasi administrator MariaDB gagal.", cause); }
    }

    static final class AdminCredential implements AutoCloseable {
        private char[] password;
        AdminCredential(char[] password) { this.password = password.clone(); }
        synchronized char[] passwordCopy() {
            if (password == null) throw new IllegalStateException("Credential administrator telah dibersihkan.");
            return password.clone();
        }
        @Override public synchronized void close() {
            if (password != null) { Arrays.fill(password, '\0'); password = null; }
        }
    }

    private static final class JdbcAccess implements Access {
        private final String jdbcUrl;
        private final Path expectedDataDirectory;
        private final int expectedPort;

        JdbcAccess(String jdbcUrl, Path expectedDataDirectory, int expectedPort) {
            if (!MariaDbEndpoints.PRODUCTION_ADMIN_URL.equals(jdbcUrl)
                    || expectedPort != PortableMariaDbManager.PRODUCTION_PORT) {
                throw new IllegalArgumentException("Endpoint administrator MariaDB tidak diizinkan.");
            }
            this.jdbcUrl = jdbcUrl;
            this.expectedDataDirectory = expectedDataDirectory.toAbsolutePath().normalize();
            this.expectedPort = expectedPort;
        }

        @Override public ServerIdentity identify(char[] password) throws Exception {
            try (Connection connection = connect(password);
                 Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT VERSION(), @@port, @@datadir, CURRENT_USER()")) {
                if (!row.next()) throw new IllegalStateException("Identitas MariaDB tidak dapat dibaca.");
                return new ServerIdentity(row.getString(1), row.getInt(2), Path.of(row.getString(3)), row.getString(4));
            } catch (SQLException failure) {
                if (isAuthenticationFailure(failure)) throw new AuthenticationException(failure);
                throw new IllegalStateException("MariaDB administrator tidak dapat diverifikasi.", failure);
            }
        }

        @Override public void changePassword(char[] currentPassword, char[] replacementPassword) throws Exception {
            // Check identity before changing only the intended local root account.
            ServerIdentity identity = identify(currentPassword);
            Path data = identity.dataDirectory().toAbsolutePath().normalize();
            if (!identity.version().startsWith(VERSION_PREFIX) || identity.port() != expectedPort
                    || !expectedDataDirectory.equals(data)
                    || !EXPECTED_CURRENT_USER.equalsIgnoreCase(identity.currentUser())) {
                throw new IllegalStateException("Identitas MariaDB berubah; password administrator tidak diubah.");
            }
            try (Connection connection = connect(currentPassword);
                 PreparedStatement update = connection.prepareStatement(
                         "SET PASSWORD FOR 'root'@'localhost' = PASSWORD(?)")) {
                update.setString(1, new String(replacementPassword));
                update.execute();
            } catch (SQLException failure) {
                throw new IllegalStateException("Password administrator MariaDB tidak dapat diperbarui. Credential tersimpan untuk pemulihan aman.", failure);
            }
        }

        @Override public void shutdown(char[] password) throws Exception {
            try (Connection connection = connect(password);
                 Statement statement = connection.createStatement()) {
                ServerIdentity identity;
                try (ResultSet row = statement.executeQuery("SELECT VERSION(), @@port, @@datadir, CURRENT_USER()")) {
                    if (!row.next()) throw new IllegalStateException("Identitas MariaDB tidak dapat dibaca untuk shutdown.");
                    identity = new ServerIdentity(row.getString(1), row.getInt(2), Path.of(row.getString(3)), row.getString(4));
                }
                Path data = identity.dataDirectory().toAbsolutePath().normalize();
                if (!identity.version().startsWith(VERSION_PREFIX) || identity.port() != expectedPort
                        || !expectedDataDirectory.equals(data)
                        || !EXPECTED_CURRENT_USER.equalsIgnoreCase(identity.currentUser())) {
                    throw new IllegalStateException("Server port portable berbeda; shutdown tidak dikirim.");
                }
                statement.execute("SHUTDOWN");
            } catch (SQLException failure) {
                // MariaDB may close the socket as soon as SHUTDOWN is accepted; the owner waits for its child process.
                if (isAuthenticationFailure(failure)) throw new AuthenticationException(failure);
                throw failure;
            }
        }

        private Connection connect(char[] password) throws SQLException {
            Properties properties = new Properties();
            properties.setProperty("user", ADMIN_USERNAME);
            properties.setProperty("password", new String(password));
            try { return DriverManager.getConnection(jdbcUrl, properties); }
            finally { properties.remove("password"); }
        }

        private static boolean isAuthenticationFailure(SQLException failure) {
            for (SQLException current = failure; current != null; current = current.getNextException()) {
                if (current.getErrorCode() == 1045 || "28000".equals(current.getSQLState())) return true;
            }
            return false;
        }
    }
}
