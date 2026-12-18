package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Opt-in real MariaDB test. It is enabled only by the manual PowerShell script. */
class DatabaseProvisioningMariaDbManualTest {
    private static final String DATABASE = DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02;
    private static final String USERNAME = DatabaseProvisioningService.PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME_02;
    private static final String CREDENTIAL_TARGET = WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02;
    private static final List<String> EXPECTED_TABLES = List.of("detail_penjualan", "kategori", "pegawai",
            "pembayaran", "penjualan", "produk", "refresh_token_session");
    private static final String ADMIN_URL = "jdbc:mariadb://localhost:3306/?sslMode=disable";
    private static final String ADMIN_PASSWORD_MODE_ENV = "WARKOP_PROVISION_ADMIN_PASSWORD_MODE";
    private static final String ADMIN_PASSWORD_ENV = "WARKOP_PROVISION_ADMIN_PASSWORD";
    private static final String EMPTY_PASSWORD_TRANSPORT_VALUE = "__WARKOP_EMPTY_ADMIN_PASSWORD__";

    @Test
    void emptyAndNonemptyAdministratorPasswordsAreDistinguishedFromMissingInput() {
        assertEquals("", resolveAdminPassword("EMPTY", EMPTY_PASSWORD_TRANSPORT_VALUE));
        assertEquals("dummy-password", resolveAdminPassword("VALUE", "dummy-password"));
        assertEquals(EMPTY_PASSWORD_TRANSPORT_VALUE,
                resolveAdminPassword("VALUE", EMPTY_PASSWORD_TRANSPORT_VALUE));
        assertThrows(IllegalStateException.class, () -> resolveAdminPassword(null, null));
        assertThrows(IllegalStateException.class, () -> resolveAdminPassword("EMPTY", null));
        assertThrows(IllegalStateException.class, () -> resolveAdminPassword("EMPTY", ""));
        assertThrows(IllegalStateException.class, () -> resolveAdminPassword("VALUE", null));
        assertThrows(IllegalStateException.class, () -> resolveAdminPassword("VALUE", ""));
    }

    @Test
    void provisionsOnlyTheAllowlistedMariaDbAndVerifiesRepeatAndExistingPaths() throws Exception {
        assumeTrue(Boolean.getBoolean("warkop.provisioning.validation.live"),
                "Live provisioning test is opt-in and must be started with diagnostics/Test-DatabaseProvisioning.ps1");
        assumeTrue(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows"),
                "Provisioning diagnostic credential target requires Windows Credential Manager.");

        String adminUsername = System.getenv("WARKOP_PROVISION_ADMIN_USERNAME");
        String adminPassword = resolveAdminPassword(System.getenv(ADMIN_PASSWORD_MODE_ENV),
                System.getenv(ADMIN_PASSWORD_ENV));
        assertTrue(adminUsername != null && !adminUsername.isBlank(), "MariaDB administrator username is missing.");
        assertEquals("warkop_provision_validation_20261211_02", DATABASE);
        assertNotEquals(DatabaseSchemaValidator.TARGET_DATABASE, DATABASE);
        assertNotEquals("sistem_informasi_warkop_test", DATABASE);
        assertEquals("jdbc:mariadb://localhost:3306/?sslMode=disable", ADMIN_URL,
                "Admin DataSource must select no database and use only the diagnostic service's allowlisted target.");

        DataSource administrator = new AdminDataSource(adminUsername, adminPassword);
        WindowsCredentialStore store = WindowsCredentialStore.forProvisioningDiagnostic(DATABASE);
        assertEquals(CREDENTIAL_TARGET, store.target());
        assertNotEquals(WindowsCredentialStore.PRODUCTION_TARGET, store.target());
        assertNotEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET, store.target());
        ProvisioningJournal journal = diagnosticJournal();
        var credentialVault = new DatabaseProvisioningService.WindowsCredentialVault(store);
        List<String> phases = new ArrayList<>();
        DatabaseProvisioningService service = DatabaseProvisioningService.forProvisioningDiagnostic(
                new DatabaseSchemaValidator(), credentialVault, journal, phases::add, DATABASE);

        boolean existedBefore = databaseExists(administrator);
        boolean diagnosticCredentialExists = store.exists();
        if (existedBefore) {
            assertEquals(ProvisioningJournal.State.COMPLETE, journal.read(),
                    "An existing target is accepted only when its diagnostic journal is COMPLETE.");
            assertTrue(diagnosticCredentialExists,
                    "An existing completed target requires its separate _02 diagnostic credential.");
        } else {
            assertEquals(ProvisioningJournal.State.NONE, journal.read());
            assertFalse(diagnosticCredentialExists,
                    "The _02 credential exists without its database; no provisioning was attempted.");
        }
        char[] newRuntimePassword = existedBefore ? null : randomPassword();
        try {
            DatabaseProvisioningService.Result first;
            try {
                first = service.provision(administrator, newRuntimePassword);
            } catch (DatabaseProvisioningService.ProvisioningException error) {
                String lastPhase = phases.isEmpty() ? "belum tercatat" : phases.get(phases.size() - 1);
                throw new AssertionError("Provisioning berhenti pada fase " + error.phase()
                        + "; catatan fase terakhir: " + lastPhase + ". Tidak ada credential yang dicetak.", error);
            }
            assertTrue(first.inspection() == null || first.inspection().isValid(),
                    "Diagnostic database schema did not validate.");
            assertEquals(existedBefore ? DatabaseProvisioningService.Status.SETUP_ALREADY_COMPLETE
                    : DatabaseProvisioningService.Status.DATABASE_CREATED, first.status());
            assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
            assertTrue(first.inspection().isValid(), first.inspection().issues().toString());
            assertEquals(new java.util.LinkedHashSet<>(EXPECTED_TABLES), tableNames(administrator));
            assertEquals(7, constraintCount(administrator, "PRIMARY KEY"));
            assertEquals(4, constraintCount(administrator, "UNIQUE"));
            assertEquals(7, constraintCount(administrator, "FOREIGN KEY"));
            assertEquals(6, constraintCount(administrator, "CHECK"));
            assertTrue(DatabaseProvisioningService.hasLeastPrivilegeGrants(showRuntimeGrants(administrator), DATABASE));
            verifyRuntimeCredentialConnects(store);

            char[] savedPasswordBeforeRepeat = readRuntimePassword(store);
            int tablesBeforeRepeat = tableNames(administrator).size();
            List<String> grantsBeforeRepeat = showRuntimeGrants(administrator);
            phases.clear();
            var second = service.provision(administrator, null);
            assertEquals(DatabaseProvisioningService.Status.SETUP_ALREADY_COMPLETE, second.status());
            assertFalse(phases.stream().anyMatch(phase -> phase.startsWith("Membuat database")
                    || phase.startsWith("Membuat tujuh tabel")), "Second run attempted DDL.");
            assertEquals(tablesBeforeRepeat, tableNames(administrator).size());
            assertEquals(grantsBeforeRepeat, showRuntimeGrants(administrator));
            char[] savedPasswordAfterRepeat = readRuntimePassword(store);
            try {
                assertTrue(Arrays.equals(savedPasswordBeforeRepeat, savedPasswordAfterRepeat),
                        "Second run must not replace the runtime password.");
            } finally {
                Arrays.fill(savedPasswordBeforeRepeat, '\0');
                Arrays.fill(savedPasswordAfterRepeat, '\0');
            }

            // Exercise the latest IN_PROGRESS recovery path against the real, valid database.
            List<String> recoveryPhases = new ArrayList<>();
            MemoryJournal inProgressJournal = new MemoryJournal(ProvisioningJournal.State.IN_PROGRESS);
            var recoveryService = DatabaseProvisioningService.forProvisioningDiagnostic(
                    new DatabaseSchemaValidator(), credentialVault, inProgressJournal, recoveryPhases::add, DATABASE);
            var recovered = recoveryService.provision(administrator, null);
            assertEquals(DatabaseProvisioningService.Status.SETUP_RESUMED, recovered.status());
            assertEquals(ProvisioningJournal.State.COMPLETE, inProgressJournal.read());
            assertFalse(recoveryPhases.stream().anyMatch(phase -> phase.startsWith("Membuat database")
                    || phase.startsWith("Membuat tujuh tabel")), "Recovery replayed DDL on a valid database.");

            // Simulate an existing database without a setup journal: it must only validate read-only.
            List<String> existingPhases = new ArrayList<>();
            String beforeExistingReadOnly = databaseSnapshot(administrator);
            var unjournaled = DatabaseProvisioningService.forProvisioningDiagnostic(
                    new DatabaseSchemaValidator(), credentialVault, new EmptyJournal(), existingPhases::add, DATABASE);
            var existingResult = unjournaled.provision(administrator, null);
            assertEquals(DatabaseProvisioningService.Status.EXISTING_DATABASE_VALID, existingResult.status());
            assertTrue(existingResult.inspection().isValid());
            assertFalse(existingPhases.stream().anyMatch(phase -> phase.startsWith("Membuat database")
                    || phase.startsWith("Membuat tujuh tabel")));
            assertEquals(beforeExistingReadOnly, databaseSnapshot(administrator),
                    "Existing valid database changed during read-only validation.");
        } finally {
            if (newRuntimePassword != null) Arrays.fill(newRuntimePassword, '\0');
        }
    }

    private static ProvisioningJournal diagnosticJournal() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) throw new IllegalStateException("LOCALAPPDATA is unavailable.");
        Path path = Path.of(localAppData, "Warkop", "diagnostics", DATABASE + ".properties");
        return FileProvisioningJournal.forProvisioningDiagnostic(path, DATABASE);
    }

    private static java.util.Set<String> tableNames(DataSource dataSource) throws Exception {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME")) {
            query.setString(1, DATABASE);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) names.add(rows.getString(1)); }
        }
        return names;
    }

    private static int constraintCount(DataSource dataSource, String type) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ? AND CONSTRAINT_TYPE = ?")) {
            query.setString(1, DATABASE);
            query.setString(2, type);
            try (ResultSet rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
        }
    }

    private static String databaseSnapshot(DataSource dataSource) throws Exception {
        StringBuilder snapshot = new StringBuilder();
        for (String table : EXPECTED_TABLES) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM `" + DATABASE + "`.`" + table + "`")) {
                assertTrue(rows.next()); snapshot.append(table).append('=').append(rows.getLong(1)).append(';');
            }
        }
        snapshot.append("tables=").append(tableNames(dataSource));
        snapshot.append(";constraints=").append(constraintCount(dataSource, "PRIMARY KEY"))
                .append(',').append(constraintCount(dataSource, "UNIQUE"))
                .append(',').append(constraintCount(dataSource, "FOREIGN KEY"))
                .append(',').append(constraintCount(dataSource, "CHECK"));
        return snapshot.toString();
    }

    private static void verifyRuntimeCredentialConnects(WindowsCredentialStore store) throws Exception {
        char[] password = readRuntimePassword(store);
        Properties properties = new Properties();
        properties.setProperty("user", USERNAME);
        properties.setProperty("password", new String(password));
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mariadb://localhost:3306/" + DATABASE + "?sslMode=disable", properties);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT DATABASE()")) {
            assertTrue(rows.next());
            assertEquals(DATABASE, rows.getString(1));
        } finally {
            properties.remove("password");
            Arrays.fill(password, '\0');
        }
    }

    private static boolean databaseExists(DataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            query.setString(1, DATABASE);
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException error) {
            fail("MariaDB preflight failed (SQLState=" + safe(error.getSQLState())
                    + ", errorCode=" + error.getErrorCode() + ").");
            return false;
        }
    }

    private static List<String> showRuntimeGrants(DataSource dataSource) throws Exception {
        List<String> grants = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SHOW GRANTS FOR '" + USERNAME + "'@'localhost'")) {
            while (rows.next()) grants.add(rows.getString(1));
        } catch (SQLException error) {
            fail("SHOW GRANTS failed (SQLState=" + safe(error.getSQLState())
                    + ", errorCode=" + error.getErrorCode() + ").");
        }
        return grants;
    }

    private static char[] readRuntimePassword(WindowsCredentialStore store) {
        try (WindowsCredentialStore.Credential credential = store.read().orElseThrow(
                () -> new AssertionError("Diagnostic runtime credential is missing."))) {
            return credential.passwordCopy();
        }
    }

    private static char[] randomPassword() {
        final char[] alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%_-".toCharArray();
        SecureRandom random = new SecureRandom();
        char[] password = new char[28];
        for (int i = 0; i < password.length; i++) password[i] = alphabet[random.nextInt(alphabet.length)];
        Arrays.fill(alphabet, '\0');
        return password;
    }

    static String resolveAdminPassword(String mode, String transportedValue) {
        if ("EMPTY".equals(mode)) {
            if (!EMPTY_PASSWORD_TRANSPORT_VALUE.equals(transportedValue)) {
                throw new IllegalStateException("Intentional empty MariaDB password was not marked correctly.");
            }
            return "";
        }
        if ("VALUE".equals(mode) && transportedValue != null && !transportedValue.isEmpty()) {
            return transportedValue;
        }
        throw new IllegalStateException("MariaDB administrator password input is missing or invalid.");
    }

    private static String safe(String sqlState) {
        return sqlState == null ? "unknown" : sqlState.replaceAll("[^A-Za-z0-9]", "?");
    }

    private static final class AdminDataSource implements DataSource {
        private final String username;
        private final String password;
        private AdminDataSource(String username, String password) { this.username = username; this.password = password; }
        @Override public Connection getConnection() throws SQLException {
            Properties properties = new Properties();
            properties.setProperty("user", username);
            properties.setProperty("password", password);
            return DriverManager.getConnection(ADMIN_URL, properties);
        }
        @Override public Connection getConnection(String user, String pass) throws SQLException {
            if (!username.equals(user)) throw new SQLException("Unexpected diagnostic admin identity.", "28000");
            Properties properties = new Properties();
            properties.setProperty("user", user);
            properties.setProperty("password", pass);
            return DriverManager.getConnection(ADMIN_URL, properties);
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getLogger("global"); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) return iface.cast(this);
            throw new SQLException("Not a wrapper for requested type.");
        }
        @Override public boolean isWrapperFor(Class<?> iface) { return iface.isInstance(this); }
    }

    private static final class EmptyJournal implements ProvisioningJournal {
        @Override public State read() { return State.NONE; }
        @Override public void begin() { throw new IllegalStateException("Existing database must not begin provisioning."); }
        @Override public void complete() { throw new IllegalStateException("Existing database must not complete provisioning."); }
    }

    private static final class MemoryJournal implements ProvisioningJournal {
        private State state;
        private MemoryJournal(State initialState) { state = initialState; }
        @Override public State read() { return state; }
        @Override public void begin() { if (state != State.NONE) throw new IllegalStateException(); state = State.IN_PROGRESS; }
        @Override public void complete() { if (state != State.IN_PROGRESS) throw new IllegalStateException(); state = State.COMPLETE; }
    }
}
