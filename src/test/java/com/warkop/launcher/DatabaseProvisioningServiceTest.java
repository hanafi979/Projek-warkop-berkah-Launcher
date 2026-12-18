package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DatabaseProvisioningServiceTest {
    @Test
    void createsNewDatabaseSevenTablesAndMinimumRuntimeGrants() throws Exception {
        var backend = new FakeBackend();
        var journal = new MemoryJournal();
        var vault = new MemoryVault();
        var service = service(journal, vault);

        char[] password = testPassword();
        DatabaseProvisioningService.Result result;
        try { result = service.provision(backend, password); }
        finally { Arrays.fill(password, '\0'); }

        assertEquals(DatabaseProvisioningService.Status.DATABASE_CREATED, result.status());
        assertTrue(backend.databaseExists);
        assertEquals(7, backend.createdTables.size());
        assertTrue(backend.createdTables.stream().anyMatch(sql -> sql.contains("CREATE TABLE refresh_token_session")));
        assertTrue(backend.createdTables.stream().anyMatch(sql -> sql.contains("uq_pembayaran_penjualan")));
        assertTrue(backend.createdTables.stream().anyMatch(sql -> sql.contains("CHECK (harga >= 0)")));
        assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
        assertEquals(1, vault.saveCount);
        assertTrue(backend.runtimeAccountExists);
        assertTrue(DatabaseProvisioningService.hasLeastPrivilegeGrants(backend.grants));
        assertFalse(backend.createdTables.stream().anyMatch(DatabaseProvisioningServiceTest::containsForbiddenDdl));
    }

    @Test
    void existingDatabaseWithoutJournalIsValidatedReadOnly() throws Exception {
        var backend = new FakeBackend();
        backend.databaseExists = true;
        char[] password = testPassword();
        DatabaseProvisioningService.Result result;
        try { result = service(new MemoryJournal(), new MemoryVault()).provision(backend, password); }
        finally { Arrays.fill(password, '\0'); }

        assertEquals(DatabaseProvisioningService.Status.EXISTING_DATABASE_VALID, result.status());
        assertTrue(backend.createdTables.isEmpty());
        assertEquals(0, backend.createDatabaseCount);
        assertEquals(0, backend.runtimeAccountChecks);
    }

    @Test
    void secondSetupDoesNotRecreateTablesOrReplaceCredentialOrAccount() throws Exception {
        var backend = new FakeBackend();
        var journal = new MemoryJournal();
        var vault = new MemoryVault();
        var service = service(journal, vault);
        char[] firstPassword = testPassword();
        try { service.provision(backend, firstPassword); }
        finally { Arrays.fill(firstPassword, '\0'); }
        int createdTableCount = backend.createdTables.size();
        int grantCount = backend.grantCount;
        int savedCount = vault.saveCount;

        char[] differentPassword = "different-password-value".toCharArray();
        DatabaseProvisioningService.Result repeated;
        try { repeated = service.provision(backend, differentPassword); }
        finally { Arrays.fill(differentPassword, '\0'); }

        assertEquals(DatabaseProvisioningService.Status.SETUP_ALREADY_COMPLETE, repeated.status());
        assertEquals(createdTableCount, backend.createdTables.size());
        assertEquals(grantCount, backend.grantCount);
        assertEquals(savedCount, vault.saveCount);
        assertTrue(backend.runtimeLoginVerifiedWithStoredCredential);
    }

    @Test
    void interruptedPartialSchemaIsDetectedAndNeverReplayedAutomatically() throws Exception {
        var backend = new FakeBackend();
        backend.failAfterCreatedTables = 3;
        var journal = new MemoryJournal();
        var vault = new MemoryVault();
        var service = service(journal, vault);

        char[] password = testPassword();
        try {
            assertThrows(DatabaseProvisioningService.ProvisioningException.class,
                    () -> service.provision(backend, password));
        } finally { Arrays.fill(password, '\0'); }
        int beforeRetry = backend.createdTables.size();
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, journal.read());

        backend.failAfterCreatedTables = -1;
        backend.inspection = mismatch("Tabel hilang: pembayaran.");
        char[] retryPassword = testPassword();
        var retry = service.provision(backend, retryPassword);
        Arrays.fill(retryPassword, '\0');

        assertEquals(DatabaseProvisioningService.Status.RECOVERY_REQUIRED, retry.status());
        assertEquals(beforeRetry, backend.createdTables.size());
        assertEquals(1, backend.runtimeAccountChecks);
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, journal.read());
    }

    @Test
    void provisioningDiagnosticFactoryOnlyAcceptsTheExplicitValidationDatabase() {
        var validator = new DatabaseSchemaValidator();
        var vault = new MemoryVault();
        var journal = new MemoryJournal();
        assertDoesNotThrow(() -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { },
                DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE));
        assertDoesNotThrow(() -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { },
                DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02));
        assertDoesNotThrow(() -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { },
                DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE));
        assertThrows(IllegalArgumentException.class, () -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { }, DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { }, "sistem_informasi_warkop_test"));
        assertThrows(IllegalArgumentException.class, () -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, vault, journal, ignored -> { }, "other_database"));
    }

    @Test
    void provisioningDiagnosticFactoryRejectsProductionAndTestDatabasesForBothDiagnosticPaths() {
        var validator = new DatabaseSchemaValidator();
        assertThrows(IllegalArgumentException.class, () -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, new MemoryVault(), new MemoryJournal(), ignored -> { }, DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () -> DatabaseProvisioningService.forProvisioningDiagnostic(
                validator, new MemoryVault(), new MemoryJournal(), ignored -> { }, "sistem_informasi_warkop_test"));
    }

    @Test
    void secondDiagnosticDatabaseSelectsItsOwnRuntimeUsername() {
        assertEquals("warkop_provision_validation_20261211_02",
                DatabaseProvisioningService.provisioningDiagnosticRuntimeUsernameFor(
                        DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02));
        assertEquals(DatabaseProvisioningService.PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME,
                DatabaseProvisioningService.provisioningDiagnosticRuntimeUsernameFor(
                        DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE));
        assertThrows(IllegalArgumentException.class, () ->
                DatabaseProvisioningService.provisioningDiagnosticRuntimeUsernameFor(DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () ->
                DatabaseProvisioningService.provisioningDiagnosticRuntimeUsernameFor("sistem_informasi_warkop_test"));
        assertEquals("warkop_mariadb_lab_validation_20261211",
                DatabaseProvisioningService.provisioningDiagnosticRuntimeUsernameFor(
                        DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE));
        var labService = DatabaseProvisioningService.forProvisioningDiagnostic(new DatabaseSchemaValidator(),
                new MemoryVault(), new MemoryJournal(), ignored -> { },
                DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE);
        assertEquals(MariaDbEndpoints.LAB_RUNTIME_URL, labService.runtimeJdbcUrl());
        assertEquals("127.0.0.1", labService.runtimeAccountHost());
        assertEquals(DatabaseProvisioningService.MARIADB_LAB_RUNTIME_USERNAME,
                labService.runtimeAccountUsername());

        var productionService = new DatabaseProvisioningService(new DatabaseSchemaValidator(), new MemoryVault(),
                new MemoryJournal(), ignored -> { });
        assertEquals(MariaDbEndpoints.PRODUCTION_RUNTIME_URL, productionService.runtimeJdbcUrl());
        assertEquals("127.0.0.1", productionService.runtimeAccountHost());
    }

    @Test
    void labProvisioningRejectsAnAdminDataSourceThatDoesNotUseThePinnedLabEndpoint() {
        var service = DatabaseProvisioningService.forProvisioningDiagnostic(new DatabaseSchemaValidator(),
                new MemoryVault(), new MemoryJournal(), ignored -> { },
                DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE);
        assertThrows(IllegalArgumentException.class, () -> service.provision(
                MariaDbAdminDataSource.forProvisioningDiagnostic("localhost", 3306,
                        "test-admin", new char[0]),
                null));
    }

    @Test
    void productionProvisioningCannotUseTheDiagnosticLabEndpoint() {
        var production = new DatabaseProvisioningService(new DatabaseSchemaValidator(), new MemoryVault(),
                new MemoryJournal(), ignored -> { });
        var labAdmin = MariaDbAdminDataSource.forLabDiagnostic("127.0.0.1", 33117,
                "test-admin", new char[0]);
        assertThrows(IllegalArgumentException.class, () -> production.provision(labAdmin, null));
        labAdmin.close();
    }

    @Test
    void existingRuntimeUserWithUnexpectedGrantsIsNotModified() throws Exception {
        var backend = new FakeBackend();
        backend.databaseExists = true;
        backend.runtimeAccountExists = true;
        backend.grants = List.of("GRANT ALL PRIVILEGES ON *.* TO 'warkop_runtime'@'localhost' WITH GRANT OPTION");
        var journal = new MemoryJournal();
        journal.begin();
        var vault = new MemoryVault();

        char[] password = testPassword();
        try {
            assertThrows(DatabaseProvisioningService.ProvisioningException.class,
                    () -> service(journal, vault).provision(backend, password));
        } finally { Arrays.fill(password, '\0'); }
        assertEquals(0, backend.grantCount);
        assertEquals(0, backend.createUserCount);
        assertEquals(0, vault.saveCount);
    }

    @Test
    void grantValidationRejectsGlobalPrivilegesGrantOptionAndExtraPrivileges() {
        assertTrue(DatabaseProvisioningService.hasLeastPrivilegeGrants(List.of(
                "GRANT USAGE ON *.* TO 'warkop_runtime'@'localhost'",
                "GRANT SELECT, INSERT, UPDATE, DELETE ON `sistem_informasi_warkop`.* TO 'warkop_runtime'@'localhost'")));
        assertFalse(DatabaseProvisioningService.hasLeastPrivilegeGrants(List.of(
                "GRANT SELECT ON *.* TO 'warkop_runtime'@'localhost'")));
        assertFalse(DatabaseProvisioningService.hasLeastPrivilegeGrants(List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE ON sistem_informasi_warkop.* TO 'warkop_runtime'@'localhost'")));
        assertFalse(DatabaseProvisioningService.hasLeastPrivilegeGrants(List.of(
                "GRANT SELECT, INSERT, UPDATE, DELETE ON sistem_informasi_warkop.* TO 'warkop_runtime'@'localhost' WITH GRANT OPTION")));
    }

    @Test
    void controlledDdlMatchesTheAuditedSchemaExactly() throws Exception {
        var expected = DatabaseSchemaValidator.parseSchema(schemaText());
        var actual = DatabaseSchemaValidator.parseSchema(
                String.join(System.lineSeparator(), DatabaseProvisioningService.controlledTableDdl()));
        assertEquals(expected, actual);
    }

    @Test
    void initialAdminAndCashierAreHashedAndSafeToResumeWithoutDuplicates() throws Exception {
        FakeBackend backend = new FakeBackend();
        MemoryJournal journal = new MemoryJournal();
        MemoryVault vault = new MemoryVault();
        List<String> phaseLog = new ArrayList<>();
        var service = new DatabaseProvisioningService(new DatabaseSchemaValidator(), vault, journal, phaseLog::add);
        List<InitialEmployeeAccount> accounts = initialAccounts();
        char[] runtimePassword = testPassword();
        backend.failRuntimeAccountCreation = true;
        try {
            assertThrows(DatabaseProvisioningService.ProvisioningException.class,
                    () -> service.provision(backend, runtimePassword, accounts));
            assertEquals(ProvisioningJournal.State.IN_PROGRESS, journal.read());
            assertEquals(2, backend.employees.size());
            assertNotEquals(ProvisioningJournal.State.COMPLETE, journal.read());

            backend.failRuntimeAccountCreation = false;
            var resumed = service.provision(backend, runtimePassword, accounts);
            assertEquals(DatabaseProvisioningService.Status.SETUP_RESUMED, resumed.status());
            assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
            assertEquals(2, backend.employees.size());
            assertEquals(2, backend.employeeInsertCount);
            assertEquals(1, vault.saveCount, "Resume must reuse the persisted runtime credential.");
            assertEquals(1, backend.createUserCount, "Resume creates the runtime user once.");
            assertTrue(ApiCompatiblePasswordHasher.verify("AdminPass1234".toCharArray(),
                    backend.employees.get("admin-awal").passwordHash()));
            assertTrue(ApiCompatiblePasswordHasher.verify("KasirPass1234".toCharArray(),
                    backend.employees.get("kasir-awal").passwordHash()));
            assertTrue(phaseLog.stream().noneMatch(message -> message.contains("AdminPass1234")
                    || message.contains("KasirPass1234")), "Setup phase log must not contain account passwords.");
        } finally {
            Arrays.fill(runtimePassword, '\0');
            accounts.forEach(InitialEmployeeAccount::close);
        }
    }

    @Test
    void existingDatabaseWithoutJournalDoesNotInsertInitialAccounts() throws Exception {
        FakeBackend backend = new FakeBackend();
        backend.databaseExists = true;
        var accounts = initialAccounts();
        try {
            var result = service(new MemoryJournal(), new MemoryVault()).provision(backend, null, accounts);
            assertEquals(DatabaseProvisioningService.Status.EXISTING_DATABASE_VALID, result.status());
            assertEquals(0, backend.employeeInsertCount);
            assertTrue(backend.employees.isEmpty());
            assertTrue(backend.createdTables.isEmpty());
        } finally { accounts.forEach(InitialEmployeeAccount::close); }
    }

    @Test
    void validDatabaseWithInProgressJournalResumesWithoutReplayingDdl() throws Exception {
        FakeBackend backend = new FakeBackend();
        backend.databaseExists = true;
        MemoryJournal journal = new MemoryJournal();
        journal.begin();
        MemoryVault vault = new MemoryVault();
        char[] runtimePassword = testPassword();
        try {
            var result = service(journal, vault).provision(backend, runtimePassword, List.of());
            assertEquals(DatabaseProvisioningService.Status.SETUP_RESUMED, result.status());
            assertEquals(0, backend.createDatabaseCount);
            assertTrue(backend.createdTables.isEmpty());
            assertEquals(1, backend.createUserCount);
            assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
        } finally { Arrays.fill(runtimePassword, '\0'); }
    }

    @Test
    void runtimeCredentialIsSavedBeforeRuntimeUserCreation() {
        FakeBackend backend = new FakeBackend();
        MemoryJournal journal = new MemoryJournal();
        MemoryVault vault = new MemoryVault();
        vault.failSave = true;
        char[] password = testPassword();
        try {
            assertThrows(DatabaseProvisioningService.ProvisioningException.class,
                    () -> service(journal, vault).provision(backend, password));
            assertEquals(0, backend.createUserCount, "No runtime account may be created without a recoverable credential.");
            assertEquals(ProvisioningJournal.State.IN_PROGRESS, journal.read());
        } finally { Arrays.fill(password, '\0'); }
    }

    @Test
    void nativePasswordHashIsOnlyStoredHashFormatAndDoesNotExposePassword() throws Exception {
        char[] password = testPassword();
        try {
            String hash = DatabaseProvisioningService.nativePasswordHash(password);
            assertTrue(hash.matches("\\*[0-9A-F]{40}"));
            assertFalse(hash.contains(new String(password)));
        } finally { Arrays.fill(password, '\0'); }
    }

    private static DatabaseProvisioningService service(MemoryJournal journal, MemoryVault vault) {
        return new DatabaseProvisioningService(new DatabaseSchemaValidator(), vault, journal, ignored -> { });
    }

    private static char[] testPassword() { return "dummy-test-password-123".toCharArray(); }

    private static List<InitialEmployeeAccount> initialAccounts() {
        return List.of(
                new InitialEmployeeAccount("Admin Uji", "admin-awal", "admin", "AdminPass1234".toCharArray()),
                new InitialEmployeeAccount("Kasir Uji", "kasir-awal", "kasir", "KasirPass1234".toCharArray()));
    }

    private static String schemaText() throws Exception {
        try (var input = DatabaseProvisioningServiceTest.class.getResourceAsStream("/database/schema.sql")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static DatabaseSchemaValidator.InspectionResult mismatch(String issue) {
        return new DatabaseSchemaValidator.InspectionResult(DatabaseSchemaValidator.Status.SCHEMA_MISMATCH, List.of(issue));
    }

    private static boolean containsForbiddenDdl(String ddl) {
        String upper = ddl.toUpperCase(java.util.Locale.ROOT);
        return upper.startsWith("DROP ") || upper.startsWith("TRUNCATE ") || upper.startsWith("ALTER ")
                || upper.startsWith("DELETE ") || upper.startsWith("UPDATE ") || upper.startsWith("INSERT ");
    }

    private static final class FakeBackend implements DatabaseProvisioningService.Backend {
        private boolean databaseExists;
        private boolean runtimeAccountExists;
        private boolean runtimeLoginVerifiedWithStoredCredential;
        private boolean failRuntimeAccountCreation;
        private int failAfterCreatedTables = -1;
        private int createDatabaseCount;
        private int runtimeAccountChecks;
        private int grantCount;
        private int createUserCount;
        private int employeeInsertCount;
        private final Map<String, DatabaseProvisioningService.ExistingEmployee> employees = new HashMap<>();
        private final List<String> createdTables = new ArrayList<>();
        private List<String> grants = List.of();
        private char[] runtimePassword;
        private DatabaseSchemaValidator.InspectionResult inspection =
                new DatabaseSchemaValidator.InspectionResult(DatabaseSchemaValidator.Status.SCHEMA_VALID, List.of());

        @Override public boolean databaseExists() { return databaseExists; }
        @Override public void createDatabase() { databaseExists = true; createDatabaseCount++; }
        @Override public void createTable(String ddl) throws SQLException {
            createdTables.add(ddl);
            if (failAfterCreatedTables > 0 && createdTables.size() == failAfterCreatedTables) {
                throw new SQLException("simulated interruption after partial table creation");
            }
        }
        @Override public DatabaseSchemaValidator.InspectionResult inspectSchema() {
            if (databaseExists && createdTables.size() == 7 && inspection.status() == DatabaseSchemaValidator.Status.SCHEMA_VALID) {
                return inspection;
            }
            if (databaseExists && createdTables.isEmpty()) return inspection;
            return mismatch("Schema sementara belum lengkap.");
        }
        @Override public Optional<DatabaseProvisioningService.ExistingEmployee> findEmployee(String username) {
            return Optional.ofNullable(employees.get(username));
        }
        @Override public void createEmployee(String username, String name, String role, String passwordHash) {
            employees.put(username, new DatabaseProvisioningService.ExistingEmployee(name, role, true, passwordHash));
            employeeInsertCount++;
        }
        @Override public boolean runtimeAccountExists() { runtimeAccountChecks++; return runtimeAccountExists; }
        @Override public List<String> runtimeGrants() { return grants; }
        @Override public void createRuntimeAccount(char[] password) throws SQLException {
            if (failRuntimeAccountCreation) throw new SQLException("simulated runtime-account stage failure");
            runtimeAccountExists = true;
            createUserCount++;
            runtimePassword = password.clone();
        }
        @Override public void grantRuntimePrivileges() {
            grantCount++;
            grants = List.of("GRANT USAGE ON *.* TO 'warkop_runtime'@'localhost'",
                    "GRANT SELECT, INSERT, UPDATE, DELETE ON `sistem_informasi_warkop`.* TO 'warkop_runtime'@'localhost'");
        }
        @Override public boolean verifyRuntimeLogin(char[] password) {
            boolean matches = runtimePassword != null && Arrays.equals(runtimePassword, password);
            if (matches) runtimeLoginVerifiedWithStoredCredential = true;
            return matches;
        }
    }

    private static final class MemoryVault implements DatabaseProvisioningService.CredentialVault {
        private char[] password;
        private String username;
        private int saveCount;
        private boolean failSave;
        @Override public Optional<DatabaseProvisioningService.StoredCredential> read() {
            return password == null ? Optional.empty()
                    : Optional.of(new DatabaseProvisioningService.StoredCredential(username, password));
        }
        @Override public void save(String username, char[] password) {
            if (failSave) throw new IllegalStateException("simulated credential persistence failure");
            this.username = username;
            this.password = password.clone();
            saveCount++;
        }
    }

    private static final class MemoryJournal implements ProvisioningJournal {
        private State state = State.NONE;
        @Override public State read() { return state; }
        @Override public void begin() {
            if (state != State.NONE) throw new IllegalStateException("journal state");
            state = State.IN_PROGRESS;
        }
        @Override public void complete() {
            if (state != State.IN_PROGRESS) throw new IllegalStateException("journal state");
            state = State.COMPLETE;
        }
    }
}
