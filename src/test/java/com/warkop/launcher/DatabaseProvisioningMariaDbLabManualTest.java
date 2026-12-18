package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Opt-in real MariaDB lab provisioning test. This test intentionally leaves its lab DB intact. */
class DatabaseProvisioningMariaDbLabManualTest {
    private static final String DATABASE = "warkop_mariadb_lab_validation_20261211";
    private static final String EXPECTED_DATADIR =
            "D:\\NetBeansProjects\\SistemInformasiWarkopLauncher\\mariadb-lab\\data";
    private static final String EXPECTED_VERSION_PREFIX = "11.8.10";
    private static final String ADMIN_USERNAME_ENV = "WARKOP_MARIADB_LAB_ADMIN_USERNAME";
    private static final String ADMIN_PASSWORD_ENV = "WARKOP_MARIADB_LAB_ADMIN_PASSWORD";
    private static final String ADMIN_PASSWORD_MODE_ENV = "WARKOP_MARIADB_LAB_ADMIN_PASSWORD_MODE";
    private static final String EMPTY_PASSWORD_MARKER = "__WARKOP_LAB_EMPTY_ADMIN_PASSWORD__";
    private static final List<String> EXPECTED_TABLES = List.of("detail_penjualan", "kategori", "pegawai",
            "pembayaran", "penjualan", "produk", "refresh_token_session");

    @Test
    void provisionsOnlyTheNewMariaDbLabAndVerifiesRepeatIsNonDestructive() throws Exception {
        assumeTrue(Boolean.getBoolean("warkop.mariadb.lab.live"),
                "Real lab test is opt-in; run diagnostics/Test-MariaDbLabProvisioning.ps1.");
        assumeTrue(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows"),
                "Lab credential target requires Windows Credential Manager.");

        assertEquals(DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE, DATABASE);
        assertNotEquals(DatabaseSchemaValidator.TARGET_DATABASE, DATABASE);
        assertNotEquals("sistem_informasi_warkop_test", DATABASE);
        assertEquals("127.0.0.1", MariaDbEndpoints.LAB_HOST);
        assertEquals(33117, MariaDbEndpoints.LAB_PORT);
        assertEquals("jdbc:mariadb://127.0.0.1:33117/?sslMode=disable&connectTimeout=5000&socketTimeout=5000",
                MariaDbAdminDataSource.LAB_DIAGNOSTIC_JDBC_URL);

        String adminUsername = System.getenv(ADMIN_USERNAME_ENV);
        assertTrue(adminUsername != null && !adminUsername.isBlank(), "Lab MariaDB admin username is missing.");
        char[] adminPassword = resolveAdminPassword(System.getenv(ADMIN_PASSWORD_MODE_ENV),
                System.getenv(ADMIN_PASSWORD_ENV)).toCharArray();
        WindowsCredentialStore store = WindowsCredentialStore.forProvisioningDiagnostic(DATABASE);
        assertEquals("WarkopMariaDbLabValidation_20261211", store.target());
        assertNotEquals(WindowsCredentialStore.PRODUCTION_TARGET, store.target());
        assertNotEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET, store.target());
        assertNotEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02, store.target());

        char[] runtimePassword = null;
        try (MariaDbAdminDataSource administrator = MariaDbAdminDataSource.forLabDiagnostic(
                MariaDbEndpoints.LAB_HOST, MariaDbEndpoints.LAB_PORT, adminUsername, adminPassword)) {
            assertLabServerIdentity(administrator);
            assertFalse(databaseExists(administrator),
                    "Target database already exists; refusing to initialize or modify it.");

            String localAppData = System.getenv("LOCALAPPDATA");
            assertTrue(localAppData != null && !localAppData.isBlank(), "LOCALAPPDATA is unavailable.");
            Path journalPath = Path.of(localAppData, "Warkop", "diagnostics", DATABASE + ".properties");
            ProvisioningJournal journal = FileProvisioningJournal.forProvisioningDiagnostic(journalPath, DATABASE);
            assertEquals(ProvisioningJournal.State.NONE, journal.read(),
                    "A journal already exists; refusing to repeat first-run provisioning.");
            assertFalse(store.exists(),
                    "Lab credential already exists without its new database; refusing to replace or reuse it.");

            runtimePassword = randomPassword();
            List<String> firstRunPhases = new ArrayList<>();
            DatabaseProvisioningService service = DatabaseProvisioningService.forProvisioningDiagnostic(
                    new DatabaseSchemaValidator(), new DatabaseProvisioningService.WindowsCredentialVault(store),
                    journal, firstRunPhases::add, DATABASE);
            var first = service.provision(administrator, runtimePassword);

            assertEquals(DatabaseProvisioningService.Status.DATABASE_CREATED, first.status());
            assertNotNull(first.inspection());
            assertTrue(first.inspection().isValid(), first.inspection().issues().toString());
            assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
            assertEquals(new java.util.LinkedHashSet<>(EXPECTED_TABLES), tableNames(administrator));
            assertEquals(7, constraintCount(administrator, "PRIMARY KEY"));
            assertEquals(4, constraintCount(administrator, "UNIQUE"));
            assertEquals(7, constraintCount(administrator, "FOREIGN KEY"));
            assertEquals(6, constraintCount(administrator, "CHECK"));
            List<String> grantsBeforeRepeat = showRuntimeGrants(administrator);
            assertTrue(DatabaseProvisioningService.hasLeastPrivilegeGrants(grantsBeforeRepeat, DATABASE));
            verifyRuntimeCredentialConnects(store);

            char[] savedPasswordBeforeRepeat = readRuntimePassword(store);
            try {
                List<String> secondRunPhases = new ArrayList<>();
                var secondService = DatabaseProvisioningService.forProvisioningDiagnostic(
                        new DatabaseSchemaValidator(), new DatabaseProvisioningService.WindowsCredentialVault(store),
                        journal, secondRunPhases::add, DATABASE);
                var second = secondService.provision(administrator, null);
                assertEquals(DatabaseProvisioningService.Status.SETUP_ALREADY_COMPLETE, second.status());
                assertFalse(secondRunPhases.stream().anyMatch(phase -> phase.startsWith("Membuat database")
                                || phase.startsWith("Membuat tujuh tabel")),
                        "Second invocation must not repeat DDL.");
                assertEquals(new java.util.LinkedHashSet<>(EXPECTED_TABLES), tableNames(administrator));
                assertEquals(grantsBeforeRepeat, showRuntimeGrants(administrator));
                char[] savedPasswordAfterRepeat = readRuntimePassword(store);
                try {
                    assertArrayEquals(savedPasswordBeforeRepeat, savedPasswordAfterRepeat,
                            "Second invocation must not replace runtime password.");
                } finally {
                    Arrays.fill(savedPasswordAfterRepeat, '\0');
                }
            } finally {
                Arrays.fill(savedPasswordBeforeRepeat, '\0');
            }
        } finally {
            Arrays.fill(adminPassword, '\0');
            if (runtimePassword != null) Arrays.fill(runtimePassword, '\0');
        }
    }

    private static void assertLabServerIdentity(MariaDbAdminDataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT VERSION(), @@port, @@datadir")) {
            assertTrue(rows.next());
            assertTrue(rows.getString(1).startsWith(EXPECTED_VERSION_PREFIX),
                    "Unexpected MariaDB server version; no provisioning was attempted.");
            assertEquals(33117, rows.getInt(2), "Unexpected server port; no provisioning was attempted.");
            Path actual = Path.of(rows.getString(3)).toAbsolutePath().normalize();
            Path expected = Path.of(EXPECTED_DATADIR).toAbsolutePath().normalize();
            assertEquals(expected.toString().toLowerCase(java.util.Locale.ROOT),
                    actual.toString().toLowerCase(java.util.Locale.ROOT),
                    "Unexpected MariaDB data directory; no provisioning was attempted.");
        }
    }

    private static boolean databaseExists(MariaDbAdminDataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            query.setString(1, DATABASE);
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        }
    }

    private static java.util.Set<String> tableNames(MariaDbAdminDataSource dataSource) throws Exception {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? "
                             + "AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME")) {
            query.setString(1, DATABASE);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) names.add(rows.getString(1)); }
        }
        return names;
    }

    private static int constraintCount(MariaDbAdminDataSource dataSource, String type) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS "
                             + "WHERE CONSTRAINT_SCHEMA = ? AND CONSTRAINT_TYPE = ?")) {
            query.setString(1, DATABASE);
            query.setString(2, type);
            try (ResultSet rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
        }
    }

    private static List<String> showRuntimeGrants(MariaDbAdminDataSource dataSource) throws Exception {
        List<String> grants = new ArrayList<>();
        String username = DatabaseProvisioningService.MARIADB_LAB_RUNTIME_USERNAME;
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SHOW GRANTS FOR '" + username + "'@'127.0.0.1'")) {
            while (rows.next()) grants.add(rows.getString(1));
        }
        return grants;
    }

    private static void verifyRuntimeCredentialConnects(WindowsCredentialStore store) throws Exception {
        char[] password = readRuntimePassword(store);
        Properties properties = new Properties();
        properties.setProperty("user", DatabaseProvisioningService.MARIADB_LAB_RUNTIME_USERNAME);
        properties.setProperty("password", new String(password));
        try (Connection connection = java.sql.DriverManager.getConnection(MariaDbEndpoints.LAB_RUNTIME_URL, properties);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT DATABASE()")) {
            assertTrue(rows.next());
            assertEquals(DATABASE, rows.getString(1));
        } finally {
            properties.remove("password");
            Arrays.fill(password, '\0');
        }
    }

    private static char[] readRuntimePassword(WindowsCredentialStore store) {
        try (WindowsCredentialStore.Credential credential = store.read().orElseThrow(
                () -> new AssertionError("Lab runtime credential was not saved."))) {
            return credential.passwordCopy();
        }
    }

    private static char[] randomPassword() {
        char[] alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%_-".toCharArray();
        try {
            SecureRandom random = new SecureRandom();
            char[] password = new char[28];
            for (int i = 0; i < password.length; i++) password[i] = alphabet[random.nextInt(alphabet.length)];
            return password;
        } finally {
            Arrays.fill(alphabet, '\0');
        }
    }

    private static String resolveAdminPassword(String mode, String transportedValue) {
        if ("EMPTY".equals(mode) && EMPTY_PASSWORD_MARKER.equals(transportedValue)) return "";
        if ("VALUE".equals(mode) && transportedValue != null && !transportedValue.isEmpty()) return transportedValue;
        throw new IllegalStateException("Lab administrator password input is missing or invalid.");
    }
}
