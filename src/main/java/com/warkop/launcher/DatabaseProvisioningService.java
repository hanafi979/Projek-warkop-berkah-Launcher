package com.warkop.launcher;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** First-run database provisioning. Existing unjournaled databases are inspected only. */
public final class DatabaseProvisioningService {
    public static final String RUNTIME_USERNAME = "warkop_runtime";
    public static final String RUNTIME_HOST = "127.0.0.1";
    static final String PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME = "warkop_provision_validation_20261211";
    static final String PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME_02 = "warkop_provision_validation_20261211_02";
    static final String MARIADB_LAB_RUNTIME_USERNAME = "warkop_mariadb_lab_validation_20261211";
    private static final String PRODUCTION_DATABASE = DatabaseSchemaValidator.TARGET_DATABASE;
    private static final String PROVISIONING_DIAGNOSTIC_DATABASE = DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE;
    private static final Set<String> REQUIRED_GRANTS = Set.of("DELETE", "INSERT", "SELECT", "UPDATE");

    private static final List<String> TABLE_DDL = List.of(
            """
            CREATE TABLE pegawai (
              id_pegawai INT UNSIGNED NOT NULL AUTO_INCREMENT,
              nama_pegawai VARCHAR(100) NOT NULL,
              username VARCHAR(50) NOT NULL,
              password_hash VARCHAR(255) NOT NULL,
              peran VARCHAR(30) NOT NULL DEFAULT 'kasir',
              telepon VARCHAR(20) NULL,
              aktif BOOLEAN NOT NULL DEFAULT TRUE,
              dibuat_pada DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (id_pegawai),
              UNIQUE KEY uq_pegawai_username (username)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE kategori (
              id_kategori INT UNSIGNED NOT NULL AUTO_INCREMENT,
              nama_kategori VARCHAR(100) NOT NULL,
              deskripsi VARCHAR(255) NULL,
              PRIMARY KEY (id_kategori),
              UNIQUE KEY uq_kategori_nama (nama_kategori)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE produk (
              id_produk INT UNSIGNED NOT NULL AUTO_INCREMENT,
              id_kategori INT UNSIGNED NOT NULL,
              nama_produk VARCHAR(120) NOT NULL,
              harga DECIMAL(12,2) NOT NULL,
              stok INT UNSIGNED NOT NULL DEFAULT 0,
              aktif BOOLEAN NOT NULL DEFAULT TRUE,
              PRIMARY KEY (id_produk),
              KEY idx_produk_kategori (id_kategori),
              CONSTRAINT fk_produk_kategori FOREIGN KEY (id_kategori) REFERENCES kategori (id_kategori)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT chk_produk_harga CHECK (harga >= 0)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE penjualan (
              id_penjualan BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
              id_pegawai INT UNSIGNED NOT NULL,
              tanggal_penjualan DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              total DECIMAL(14,2) NOT NULL DEFAULT 0.00,
              status VARCHAR(20) NOT NULL DEFAULT 'selesai',
              PRIMARY KEY (id_penjualan),
              KEY idx_penjualan_pegawai (id_pegawai),
              KEY idx_penjualan_tanggal (tanggal_penjualan),
              CONSTRAINT fk_penjualan_pegawai FOREIGN KEY (id_pegawai) REFERENCES pegawai (id_pegawai)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT chk_penjualan_total CHECK (total >= 0)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE detail_penjualan (
              id_detail BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
              id_penjualan BIGINT UNSIGNED NOT NULL,
              id_produk INT UNSIGNED NOT NULL,
              kuantitas INT UNSIGNED NOT NULL,
              harga_satuan DECIMAL(12,2) NOT NULL,
              subtotal DECIMAL(14,2) NOT NULL,
              PRIMARY KEY (id_detail),
              KEY idx_detail_penjualan (id_penjualan),
              KEY idx_detail_produk (id_produk),
              CONSTRAINT fk_detail_penjualan_penjualan FOREIGN KEY (id_penjualan) REFERENCES penjualan (id_penjualan)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT fk_detail_penjualan_produk FOREIGN KEY (id_produk) REFERENCES produk (id_produk)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT chk_detail_kuantitas CHECK (kuantitas > 0),
              CONSTRAINT chk_detail_harga CHECK (harga_satuan >= 0),
              CONSTRAINT chk_detail_subtotal CHECK (subtotal >= 0)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE pembayaran (
              id_pembayaran BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
              id_penjualan BIGINT UNSIGNED NOT NULL,
              tanggal_pembayaran DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              metode VARCHAR(30) NOT NULL,
              jumlah_bayar DECIMAL(14,2) NOT NULL,
              PRIMARY KEY (id_pembayaran),
              UNIQUE KEY uq_pembayaran_penjualan (id_penjualan),
              CONSTRAINT fk_pembayaran_penjualan FOREIGN KEY (id_penjualan) REFERENCES penjualan (id_penjualan)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT chk_pembayaran_jumlah CHECK (jumlah_bayar > 0)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """,
            """
            CREATE TABLE refresh_token_session (
              id_token BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
              session_id BINARY(16) NOT NULL,
              id_pegawai INT UNSIGNED NOT NULL,
              token_hash BINARY(32) NOT NULL,
              created_at DATETIME(6) NOT NULL,
              expires_at DATETIME(6) NOT NULL,
              used_at DATETIME(6) NULL,
              revoked_at DATETIME(6) NULL,
              replaced_by_id BIGINT UNSIGNED NULL,
              revoke_reason VARCHAR(32) NULL,
              PRIMARY KEY (id_token),
              UNIQUE KEY uq_refresh_token_hash (token_hash),
              KEY idx_refresh_session_created (session_id, created_at),
              KEY idx_refresh_session_revoked (session_id, revoked_at),
              KEY idx_refresh_pegawai_revoked (id_pegawai, revoked_at),
              KEY idx_refresh_replaced_by (replaced_by_id),
              CONSTRAINT fk_refresh_token_pegawai FOREIGN KEY (id_pegawai) REFERENCES pegawai (id_pegawai)
                ON UPDATE CASCADE ON DELETE RESTRICT,
              CONSTRAINT fk_refresh_token_replaced FOREIGN KEY (replaced_by_id) REFERENCES refresh_token_session (id_token)
                ON UPDATE CASCADE ON DELETE RESTRICT
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
            """);

    private final DatabaseSchemaValidator validator;
    private final CredentialVault credentialVault;
    private final ProvisioningJournal journal;
    private final Consumer<String> phaseLogger;
    private final String databaseName;
    private final String runtimeUsername;
    private final String runtimeHost;
    private final String runtimeJdbcUrl;

    public DatabaseProvisioningService(DatabaseSchemaValidator validator, CredentialVault credentialVault,
                                       ProvisioningJournal journal, Consumer<String> phaseLogger) {
        this(validator, credentialVault, journal, phaseLogger, PRODUCTION_DATABASE, RUNTIME_USERNAME,
                RUNTIME_HOST, MariaDbEndpoints.PRODUCTION_RUNTIME_URL);
    }

    private DatabaseProvisioningService(DatabaseSchemaValidator validator, CredentialVault credentialVault,
                                        ProvisioningJournal journal, Consumer<String> phaseLogger,
                                        String databaseName, String runtimeUsername, String runtimeHost,
                                        String runtimeJdbcUrl) {
        this.validator = java.util.Objects.requireNonNull(validator);
        this.credentialVault = java.util.Objects.requireNonNull(credentialVault);
        this.journal = java.util.Objects.requireNonNull(journal);
        this.phaseLogger = phaseLogger == null ? ignored -> { } : phaseLogger;
        if (!isAllowedDatabase(databaseName) || runtimeUsername == null) {
            throw new IllegalArgumentException("Target provisioning tidak diizinkan.");
        }
        boolean lab = DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName);
        boolean diagnostic = !PRODUCTION_DATABASE.equals(databaseName) && !lab;
        String expectedHost = lab ? MariaDbEndpoints.LAB_HOST
                : diagnostic ? MariaDbEndpoints.DIAGNOSTIC_HOST : RUNTIME_HOST;
        int expectedPort = lab ? MariaDbEndpoints.LAB_PORT
                : diagnostic ? MariaDbEndpoints.DIAGNOSTIC_PORT : MariaDbEndpoints.PRODUCTION_PORT;
        String expectedUrl;
        try {
            expectedUrl = MariaDbEndpoints.runtimeUrl(databaseName, expectedHost, expectedPort);
        } catch (IllegalArgumentException invalidEndpoint) {
            throw new IllegalArgumentException("Target provisioning tidak diizinkan.");
        }
        if (!expectedHost.equals(runtimeHost) || !expectedUrl.equals(runtimeJdbcUrl)) {
            throw new IllegalArgumentException("Endpoint provisioning tidak sesuai dengan target database.");
        }
        this.databaseName = databaseName;
        this.runtimeUsername = runtimeUsername;
        this.runtimeHost = runtimeHost;
        this.runtimeJdbcUrl = java.util.Objects.requireNonNull(runtimeJdbcUrl);
    }

    public static DatabaseProvisioningService forCurrentWindowsUser(Consumer<String> phaseLogger) {
        return new DatabaseProvisioningService(new DatabaseSchemaValidator(),
                new WindowsCredentialVault(new WindowsCredentialStore()),
                FileProvisioningJournal.forCurrentUser(), phaseLogger);
    }

    static DatabaseProvisioningService forProvisioningDiagnostic(DatabaseSchemaValidator validator,
            CredentialVault credentialVault, ProvisioningJournal journal, Consumer<String> phaseLogger,
            String databaseName) {
        String diagnosticUsername = provisioningDiagnosticRuntimeUsernameFor(databaseName);
        boolean lab = DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName);
        String diagnosticHost = lab ? MariaDbEndpoints.LAB_HOST : MariaDbEndpoints.DIAGNOSTIC_HOST;
        int diagnosticPort = lab ? MariaDbEndpoints.LAB_PORT : MariaDbEndpoints.DIAGNOSTIC_PORT;
        String runtimeUrl = MariaDbEndpoints.runtimeUrl(databaseName, diagnosticHost, diagnosticPort);
        return new DatabaseProvisioningService(validator, credentialVault, journal, phaseLogger,
                databaseName, diagnosticUsername, diagnosticHost, runtimeUrl);
    }

    static String provisioningDiagnosticRuntimeUsernameFor(String databaseName) {
        return switch (databaseName) {
            case PROVISIONING_DIAGNOSTIC_DATABASE -> PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME;
            case DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02 -> PROVISIONING_DIAGNOSTIC_RUNTIME_USERNAME_02;
            case DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE -> MARIADB_LAB_RUNTIME_USERNAME;
            default -> throw new IllegalArgumentException("Target provisioning diagnostik tidak diizinkan.");
        };
    }

    /** Pass a server-level administrator DataSource whose URL selects no database. */
    public Result provision(DataSource administratorDataSource, char[] requestedRuntimePassword)
            throws ProvisioningException {
        return provision(administratorDataSource, requestedRuntimePassword, List.of());
    }

    /** Provision a new setup and seed the two user-confirmed initial employees before completion is journaled. */
    Result provision(DataSource administratorDataSource, char[] requestedRuntimePassword,
                     List<InitialEmployeeAccount> initialAccounts) throws ProvisioningException {
        List<InitialEmployeeAccount> copies = copyAccounts(initialAccounts);
        try {
            if (PRODUCTION_DATABASE.equals(databaseName)
                    || DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName)) {
                String expectedAdminUrl = PRODUCTION_DATABASE.equals(databaseName)
                        ? MariaDbAdminDataSource.JDBC_URL
                        : DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName)
                                ? MariaDbAdminDataSource.LAB_DIAGNOSTIC_JDBC_URL
                                : MariaDbAdminDataSource.DIAGNOSTIC_ADMIN_JDBC_URL;
                if (!(administratorDataSource instanceof MariaDbAdminDataSource admin)
                        || !expectedAdminUrl.equals(admin.jdbcUrl())) {
                    throw new IllegalArgumentException(PRODUCTION_DATABASE.equals(databaseName)
                            ? "Provisioning produksi hanya menerima koneksi admin 127.0.0.1:33118."
                            : DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName)
                                    ? "Provisioning lab hanya menerima koneksi admin 127.0.0.1:33117."
                                    : "Provisioning diagnostik hanya menerima koneksi admin localhost:3306.");
                }
            }
            validateInitialAccounts(copies);
            return provision(new JdbcBackend(administratorDataSource, validator,
                    databaseName, runtimeUsername, runtimeHost, runtimeJdbcUrl), requestedRuntimePassword, copies);
        } finally {
            copies.forEach(InitialEmployeeAccount::close);
        }
    }

    private static List<InitialEmployeeAccount> copyAccounts(List<InitialEmployeeAccount> accounts) {
        if (accounts == null) throw new IllegalArgumentException("Data akun awal wajib tersedia.");
        List<InitialEmployeeAccount> copies = new ArrayList<>();
        try {
            for (InitialEmployeeAccount account : accounts) copies.add(account.copy());
            return List.copyOf(copies);
        } catch (RuntimeException failure) {
            copies.forEach(InitialEmployeeAccount::close);
            throw failure;
        }
    }

    private static void validateInitialAccounts(List<InitialEmployeeAccount> accounts) {
        if (accounts.isEmpty()) return; // Retain compatibility for the existing provisioning service API.
        if (accounts.size() != 2) throw new IllegalArgumentException("Setup awal memerlukan satu akun Admin dan satu akun Kasir.");
        java.util.Set<String> usernames = new java.util.HashSet<>();
        java.util.Set<String> roles = new java.util.HashSet<>();
        for (InitialEmployeeAccount account : accounts) {
            if (account.name() == null || account.name().isBlank() || account.name().trim().length() > 100
                    || account.username() == null || account.username().isBlank()
                    || account.username().trim().length() > 50) {
                throw new IllegalArgumentException("Nama dan username akun awal wajib valid.");
            }
            String role = account.role() == null ? "" : account.role().trim().toLowerCase(Locale.ROOT);
            if (!Set.of("admin", "kasir").contains(role)) throw new IllegalArgumentException("Peran akun awal tidak valid.");
            if (!usernames.add(account.username().trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Username akun awal harus berbeda.");
            }
            roles.add(role);
            char[] password = account.passwordCopy();
            try {
                if (password.length == 0 || password.length > 1024) {
                    throw new IllegalArgumentException("Password akun awal tidak valid.");
                }
            } finally { Arrays.fill(password, '\0'); }
        }
        if (!roles.equals(Set.of("admin", "kasir"))) {
            throw new IllegalArgumentException("Setup awal memerlukan akun Admin dan Kasir.");
        }
    }

    Result provision(Backend backend, char[] requestedRuntimePassword,
                     List<InitialEmployeeAccount> initialAccounts) throws ProvisioningException {
        char[] runtimePassword = requestedRuntimePassword == null ? null : requestedRuntimePassword.clone();
        Phase phase = Phase.CHECK_DATABASE;
        try {
            ProvisioningJournal.State journalState = journal.read();
            boolean exists = backend.databaseExists();
            if (!exists) {
                if (journalState == ProvisioningJournal.State.INVALID || journalState == ProvisioningJournal.State.COMPLETE) {
                    throw failure(Phase.CHECK_DATABASE, "Status database dan jurnal setup tidak konsisten; setup dihentikan.");
                }
                if (journalState == ProvisioningJournal.State.NONE) {
                    if (hasSavedCredential()) {
                        throw failure(Phase.CHECK_DATABASE, "Credential runtime sudah ada; setup baru memerlukan pemeriksaan manual.");
                    }
                    if (backend.runtimeAccountExists()) {
                        throw failure(Phase.CHECK_DATABASE,
                                "Akun runtime sudah ada sebelum database dibuat; tidak ada akun, grant, atau database yang diubah.");
                    }
                    log("Menulis jurnal setup sebelum provisioning database.");
                    journal.begin();
                }
                phase = Phase.CREATE_DATABASE;
                log("Membuat database aplikasi baru.");
                backend.createDatabase();
                phase = Phase.CREATE_TABLES;
                log("Membuat tujuh tabel dari DDL terkontrol.");
                for (String ddl : TABLE_DDL) backend.createTable(ddl);
                phase = Phase.VALIDATE_SCHEMA;
                DatabaseSchemaValidator.InspectionResult inspection = backend.inspectSchema();
                if (!inspection.isValid()) {
                    throw failure(phase, "Skema hasil provisioning tidak cocok: " + String.join("; ", inspection.issues()));
                }
                phase = Phase.INITIAL_ACCOUNTS;
                ensureInitialAccounts(backend, initialAccounts);
                phase = Phase.RUNTIME_USER;
                configureRuntimeAccount(backend, runtimePassword, true);
                journal.complete();
                log("Setup database selesai.");
                return new Result(Status.DATABASE_CREATED, inspection, "Database baru siap digunakan.");
            }

            phase = Phase.VALIDATE_SCHEMA;
            log("Database sudah ada; menjalankan validasi skema read-only.");
            DatabaseSchemaValidator.InspectionResult inspection = backend.inspectSchema();
            if (!inspection.isValid()) {
                Status status = journalState == ProvisioningJournal.State.IN_PROGRESS
                        ? Status.RECOVERY_REQUIRED : Status.SCHEMA_MISMATCH;
                return new Result(status, inspection, "Skema tidak cocok. Tidak ada DDL yang dijalankan.");
            }
            if (journalState == ProvisioningJournal.State.NONE || journalState == ProvisioningJournal.State.INVALID) {
                return new Result(Status.EXISTING_DATABASE_VALID, inspection,
                        "Database existing valid; tidak ada perubahan database atau akun.");
            }
            if (journalState == ProvisioningJournal.State.COMPLETE) {
                phase = Phase.RUNTIME_USER;
                verifyCompletedRuntimeAccount(backend);
                return new Result(Status.SETUP_ALREADY_COMPLETE, inspection, "Setup sebelumnya sudah lengkap; data hanya divalidasi.");
            }
            phase = Phase.INITIAL_ACCOUNTS;
            ensureInitialAccounts(backend, initialAccounts);
            phase = Phase.RUNTIME_USER;
            configureRuntimeAccount(backend, runtimePassword, false);
            journal.complete();
            return new Result(Status.SETUP_RESUMED, inspection, "Setup yang terhenti dilanjutkan setelah validasi skema.");
        } catch (ProvisioningException error) {
            throw error;
        } catch (Exception error) {
            throw failure(phase, "Operasi provisioning gagal. Periksa kondisi database dan log fase setup.");
        } finally {
            if (runtimePassword != null) Arrays.fill(runtimePassword, '\0');
        }
    }

    Result provision(Backend backend, char[] requestedRuntimePassword) throws ProvisioningException {
        return provision(backend, requestedRuntimePassword, List.of());
    }

    private void ensureInitialAccounts(Backend backend, List<InitialEmployeeAccount> accounts) throws Exception {
        for (InitialEmployeeAccount account : accounts) {
            String username = account.username().trim();
            String name = account.name().trim();
            String role = account.role().trim().toLowerCase(Locale.ROOT);
            char[] password = account.passwordCopy();
            try {
                Optional<ExistingEmployee> existing = backend.findEmployee(username);
                if (existing.isPresent()) {
                    ExistingEmployee employee = existing.orElseThrow();
                    if (!name.equals(employee.name()) || !role.equalsIgnoreCase(employee.role()) || !employee.active()
                            || !ApiCompatiblePasswordHasher.verify(password, employee.passwordHash())) {
                        throw failure(Phase.INITIAL_ACCOUNTS,
                                "Akun awal dengan username yang sama sudah ada tetapi datanya berbeda; tidak ada akun yang diubah.");
                    }
                    continue;
                }
                String passwordHash = ApiCompatiblePasswordHasher.hash(password);
                backend.createEmployee(username, name, role, passwordHash);
                log("Membuat akun awal dengan peran " + role + ".");
            } finally { Arrays.fill(password, '\0'); }
        }
    }

    private void configureRuntimeAccount(Backend backend, char[] password, boolean databaseWasJustCreated)
            throws Exception {
        boolean accountExists = backend.runtimeAccountExists();
        if (accountExists) {
            List<String> grants = backend.runtimeGrants();
            if (!hasLeastPrivilegeGrants(grants, databaseName)) {
                throw failure(Phase.RUNTIME_USER,
                        "Akun runtime sudah ada dengan grant berbeda; tidak ada password atau grant yang diubah.");
            }
            Optional<StoredCredential> saved = credentialVault.read();
            if (saved.isPresent()) {
                try (StoredCredential stored = saved.orElseThrow()) {
                    if (!runtimeUsername.equals(stored.username())) {
                        throw failure(Phase.RUNTIME_USER, "Credential runtime yang tersimpan memakai username berbeda.");
                    }
                    char[] storedPassword = stored.passwordCopy();
                    try {
                        if (!backend.verifyRuntimeLogin(storedPassword)) {
                            throw failure(Phase.RUNTIME_USER, "Credential runtime tersimpan tidak dapat membuka koneksi aplikasi.");
                        }
                    } finally { Arrays.fill(storedPassword, '\0'); }
                }
                return;
            }
            if (!validPassword(password) || !backend.verifyRuntimeLogin(password)) {
                throw failure(Phase.RUNTIME_USER, "Akun runtime existing perlu diperiksa; password akun tidak diubah.");
            }
            credentialVault.save(runtimeUsername, password);
            return;
        }

        Optional<StoredCredential> saved = credentialVault.read();
        if (!databaseWasJustCreated && journal.read() != ProvisioningJournal.State.IN_PROGRESS) {
            saved.ifPresent(StoredCredential::close);
            throw failure(Phase.RUNTIME_USER, "Pembuatan akun runtime tidak diizinkan tanpa jurnal setup yang valid.");
        }
        char[] effectivePassword = null;
        try {
            if (saved.isPresent()) {
                try (StoredCredential stored = saved.orElseThrow()) {
                    if (!runtimeUsername.equals(stored.username())) {
                        throw failure(Phase.RUNTIME_USER, "Credential runtime yang tersimpan memakai username berbeda.");
                    }
                    effectivePassword = stored.passwordCopy();
                }
            } else {
                if (!validPassword(password)) {
                    throw failure(Phase.RUNTIME_USER, "Password runtime baru minimal 16 karakter dan wajib diberikan.");
                }
                // Persist first: if MariaDB account creation is interrupted, the exact password remains recoverable.
                credentialVault.save(runtimeUsername, password);
                effectivePassword = password.clone();
            }
            backend.createRuntimeAccount(effectivePassword);
            backend.grantRuntimePrivileges();
            if (!hasLeastPrivilegeGrants(backend.runtimeGrants(), databaseName)) {
                throw failure(Phase.RUNTIME_USER, "Grant akun runtime tidak persis sesuai hak minimum; setup dihentikan.");
            }
            if (!backend.verifyRuntimeLogin(effectivePassword)) {
                throw failure(Phase.RUNTIME_USER, "Akun runtime dibuat tetapi uji koneksinya gagal; setup dihentikan.");
            }
        } finally {
            if (effectivePassword != null) Arrays.fill(effectivePassword, '\0');
            saved.ifPresent(StoredCredential::close);
        }
    }

    private void verifyCompletedRuntimeAccount(Backend backend) throws Exception {
        if (!backend.runtimeAccountExists() || !hasLeastPrivilegeGrants(backend.runtimeGrants(), databaseName)) {
            throw failure(Phase.RUNTIME_USER, "Grant akun runtime tidak cocok dengan jurnal setup; tidak ada perubahan otomatis.");
        }
        try (StoredCredential stored = credentialVault.read().orElseThrow(
                () -> failure(Phase.RUNTIME_USER, "Credential runtime tidak ditemukan; setup dihentikan tanpa mengubah akun."))) {
            if (!runtimeUsername.equals(stored.username())) {
                throw failure(Phase.RUNTIME_USER, "Credential runtime yang tersimpan memakai username berbeda.");
            }
            char[] password = stored.passwordCopy();
            try {
                if (!backend.verifyRuntimeLogin(password)) {
                    throw failure(Phase.RUNTIME_USER, "Credential runtime tidak dapat membuka koneksi aplikasi.");
                }
            } finally { Arrays.fill(password, '\0'); }
        }
    }

    private boolean hasSavedCredential() {
        Optional<StoredCredential> saved = credentialVault.read();
        saved.ifPresent(StoredCredential::close);
        return saved.isPresent();
    }

    static boolean hasLeastPrivilegeGrants(List<String> grants) {
        return hasLeastPrivilegeGrants(grants, PRODUCTION_DATABASE);
    }

    static boolean hasLeastPrivilegeGrants(List<String> grants, String databaseName) {
        if (!isAllowedDatabase(databaseName)) return false;
        boolean databaseGrant = false;
        for (String grant : grants) {
            String normalized = grant.trim().replace("`", "").replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
            if (normalized.contains("GRANT OPTION") || normalized.startsWith("GRANT ") == false) return false;
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("(?i)^GRANT\\s+(.+?)\\s+ON\\s+(.+?)\\s+TO\\s+.+$").matcher(normalized);
            if (!matcher.matches()) return false;
            String scope = matcher.group(2).replaceAll("\\s+", "");
            Set<String> privileges = new TreeSet<>(Arrays.asList(matcher.group(1).split("\\s*,\\s*")));
            if ("USAGE".equals(matcher.group(1).trim()) && "*.*".equals(scope)) continue;
            if ((databaseName + ".*").equalsIgnoreCase(scope) && REQUIRED_GRANTS.equals(privileges) && !databaseGrant) {
                databaseGrant = true;
            } else return false;
        }
        return databaseGrant;
    }

    private static boolean isAllowedDatabase(String databaseName) {
        return PRODUCTION_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.DIAGNOSTIC_DATABASE.equals(databaseName)
                || PROVISIONING_DIAGNOSTIC_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02.equals(databaseName)
                || DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName);
    }

    private void log(String phase) { phaseLogger.accept(phase); }
    private static ProvisioningException failure(Phase phase, String message) { return new ProvisioningException(phase, message); }

    public enum Phase { CHECK_DATABASE, CREATE_DATABASE, CREATE_TABLES, VALIDATE_SCHEMA, INITIAL_ACCOUNTS, RUNTIME_USER }
    public enum Status { DATABASE_CREATED, EXISTING_DATABASE_VALID, SETUP_ALREADY_COMPLETE, SETUP_RESUMED, SCHEMA_MISMATCH, RECOVERY_REQUIRED }
    public record Result(Status status, DatabaseSchemaValidator.InspectionResult inspection, String message) { }

    String runtimeJdbcUrl() { return runtimeJdbcUrl; }
    String runtimeAccountHost() { return runtimeHost; }
    String runtimeAccountUsername() { return runtimeUsername; }

    public static final class ProvisioningException extends Exception {
        private final Phase phase;
        private ProvisioningException(Phase phase, String message) { super(message); this.phase = phase; }
        public Phase phase() { return phase; }
    }

    interface Backend {
        boolean databaseExists() throws Exception;
        void createDatabase() throws Exception;
        void createTable(String ddl) throws Exception;
        DatabaseSchemaValidator.InspectionResult inspectSchema() throws Exception;
        Optional<ExistingEmployee> findEmployee(String username) throws Exception;
        void createEmployee(String username, String name, String role, String passwordHash) throws Exception;
        boolean runtimeAccountExists() throws Exception;
        List<String> runtimeGrants() throws Exception;
        void createRuntimeAccount(char[] password) throws Exception;
        void grantRuntimePrivileges() throws Exception;
        boolean verifyRuntimeLogin(char[] password) throws Exception;
    }

    record ExistingEmployee(String name, String role, boolean active, String passwordHash) { }

    static List<String> controlledTableDdl() { return TABLE_DDL; }

    interface CredentialVault {
        Optional<StoredCredential> read();
        void save(String username, char[] password);
    }

    static final class WindowsCredentialVault implements CredentialVault {
        private final CredentialStore store;
        WindowsCredentialVault(CredentialStore store) { this.store = store; }
        @Override public Optional<StoredCredential> read() {
            return store.read().map(credential -> {
                char[] temporaryPassword = null;
                try {
                    temporaryPassword = credential.passwordCopy();
                    return new StoredCredential(credential.username(), temporaryPassword);
                } finally {
                    if (temporaryPassword != null) Arrays.fill(temporaryPassword, '\0');
                    credential.close();
                }
            });
        }
        @Override public void save(String username, char[] password) { store.save(username, password); }
    }

    static final class StoredCredential implements AutoCloseable {
        private final String username;
        private char[] password;
        StoredCredential(String username, char[] password) { this.username = username; this.password = password.clone(); }
        String username() { return username; }
        char[] passwordCopy() {
            if (password == null) throw new IllegalStateException("Credential sudah dibersihkan.");
            return password.clone();
        }
        @Override public void close() { if (password != null) { Arrays.fill(password, '\0'); password = null; } }
    }

    private static final class JdbcBackend implements Backend {
        private final DataSource administrator;
        private final DatabaseSchemaValidator validator;
        private final String databaseName;
        private final String runtimeUsername;
        private final String runtimeHost;
        private final String runtimeJdbcUrl;
        JdbcBackend(DataSource administrator, DatabaseSchemaValidator validator,
                    String databaseName, String runtimeUsername, String runtimeHost, String runtimeJdbcUrl) {
            this.administrator = java.util.Objects.requireNonNull(administrator);
            this.validator = validator;
            this.databaseName = databaseName;
            this.runtimeUsername = runtimeUsername;
            this.runtimeHost = runtimeHost;
            this.runtimeJdbcUrl = runtimeJdbcUrl;
        }
        @Override public boolean databaseExists() throws SQLException {
            try (Connection connection = serverConnection();
                 PreparedStatement query = connection.prepareStatement(
                         "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
                query.setString(1, databaseName);
                try (ResultSet rows = query.executeQuery()) { return rows.next(); }
            }
        }
        @Override public void createDatabase() throws SQLException {
            if (databaseExists()) throw new SQLException("Database appeared after initial check.");
            try (Connection connection = serverConnection(); Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE `" + databaseName + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            }
        }
        @Override public void createTable(String ddl) throws SQLException {
            try (Connection connection = targetConnection(); Statement statement = connection.createStatement()) {
                statement.execute(ddl);
            }
        }
        @Override public DatabaseSchemaValidator.InspectionResult inspectSchema() throws Exception {
            DataSource selected = new CatalogDataSource(administrator, databaseName);
            if (PRODUCTION_DATABASE.equals(databaseName)) return validator.inspect(selected);
            return validator.inspectDiagnostic(selected, databaseName);
        }
        @Override public Optional<ExistingEmployee> findEmployee(String username) throws SQLException {
            try (Connection connection = targetConnection();
                 PreparedStatement query = connection.prepareStatement(
                         "SELECT nama_pegawai, peran, aktif, password_hash FROM pegawai WHERE username = ?")) {
                query.setString(1, username);
                try (ResultSet rows = query.executeQuery()) {
                    return rows.next() ? Optional.of(new ExistingEmployee(rows.getString("nama_pegawai"),
                            rows.getString("peran"), rows.getBoolean("aktif"), rows.getString("password_hash")))
                            : Optional.empty();
                }
            }
        }
        @Override public void createEmployee(String username, String name, String role,
                                             String passwordHash) throws SQLException {
            try (Connection connection = targetConnection();
                 PreparedStatement insert = connection.prepareStatement(
                         "INSERT INTO pegawai (nama_pegawai, username, password_hash, peran, aktif) VALUES (?, ?, ?, ?, TRUE)")) {
                insert.setString(1, name);
                insert.setString(2, username);
                insert.setString(3, passwordHash);
                insert.setString(4, role);
                insert.executeUpdate();
            }
        }
        @Override public boolean runtimeAccountExists() throws SQLException {
            try (Connection connection = serverConnection();
                 PreparedStatement query = connection.prepareStatement("SELECT 1 FROM mysql.user WHERE User = ? AND Host = ?")) {
                query.setString(1, runtimeUsername);
                query.setString(2, runtimeHost);
                try (ResultSet rows = query.executeQuery()) { return rows.next(); }
            }
        }
        @Override public List<String> runtimeGrants() throws SQLException {
            List<String> result = new ArrayList<>();
            try (Connection connection = serverConnection(); Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SHOW GRANTS FOR '" + runtimeUsername + "'@'" + runtimeHost + "'")) {
                while (rows.next()) result.add(rows.getString(1));
            }
            return result;
        }
        @Override public void createRuntimeAccount(char[] password) throws SQLException {
            String hash;
            try { hash = nativePasswordHash(password); }
            catch (GeneralSecurityException error) { throw new SQLException("Runtime password derivation failed."); }
            try (Connection connection = serverConnection(); Statement statement = connection.createStatement()) {
                statement.execute("CREATE USER '" + runtimeUsername + "'@'" + runtimeHost
                        + "' IDENTIFIED BY PASSWORD '" + hash + "'");
            }
        }
        @Override public void grantRuntimePrivileges() throws SQLException {
            try (Connection connection = serverConnection(); Statement statement = connection.createStatement()) {
                statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON `" + databaseName + "`.* TO '"
                        + runtimeUsername + "'@'" + runtimeHost + "'");
            }
        }
        @Override public boolean verifyRuntimeLogin(char[] password) throws SQLException {
            Properties properties = new Properties();
            properties.setProperty("user", runtimeUsername);
            properties.setProperty("password", new String(password));
            try (Connection connection = DriverManager.getConnection(
                    runtimeJdbcUrl, properties)) {
                connection.setReadOnly(true);
                try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT DATABASE()")) {
                    return rows.next() && databaseName.equals(rows.getString(1));
                }
            }
        }
        private Connection serverConnection() throws SQLException {
            Connection connection = administrator.getConnection();
            String catalog = connection.getCatalog();
            if (catalog != null && !catalog.isBlank() && !databaseName.equalsIgnoreCase(catalog)) {
                connection.close();
                throw new SQLException("Administrator DataSource selects an unapproved database.");
            }
            return connection;
        }
        private Connection targetConnection() throws SQLException {
            Connection connection = serverConnection();
            if (!databaseName.equalsIgnoreCase(connection.getCatalog())) connection.setCatalog(databaseName);
            return connection;
        }
    }

    private static boolean validPassword(char[] password) {
        if (password == null || password.length < 16) return false;
        for (char value : password) if (value == '\0') return false;
        return true;
    }

    static String nativePasswordHash(char[] password) throws GeneralSecurityException {
        ByteBuffer encoded;
        try {
            encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(password));
        } catch (CharacterCodingException invalidCharacters) {
            throw new GeneralSecurityException("Runtime password character encoding failed.");
        }
        byte[] passwordBytes = new byte[encoded.remaining()];
        encoded.get(passwordBytes);
        byte[] stageOne = null;
        byte[] stageTwo = null;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            stageOne = sha1.digest(passwordBytes);
            stageTwo = sha1.digest(stageOne);
            return "*" + java.util.HexFormat.of().withUpperCase().formatHex(stageTwo);
        } finally {
            Arrays.fill(passwordBytes, (byte) 0);
            if (stageOne != null) Arrays.fill(stageOne, (byte) 0);
            if (stageTwo != null) Arrays.fill(stageTwo, (byte) 0);
            if (encoded.hasArray()) Arrays.fill(encoded.array(), (byte) 0);
        }
    }

    private static final class CatalogDataSource implements DataSource {
        private final DataSource delegate;
        private final String catalog;
        CatalogDataSource(DataSource delegate, String catalog) { this.delegate = delegate; this.catalog = catalog; }
        private Connection selectCatalog(Connection connection) throws SQLException {
            String selected = connection.getCatalog();
            if (selected != null && !selected.isBlank() && !catalog.equalsIgnoreCase(selected)) {
                connection.close();
                throw new SQLException("DataSource selects an unapproved database.");
            }
            if (!catalog.equalsIgnoreCase(selected)) connection.setCatalog(catalog);
            return connection;
        }
        @Override public Connection getConnection() throws SQLException { return selectCatalog(delegate.getConnection()); }
        @Override public Connection getConnection(String user, String password) throws SQLException {
            return selectCatalog(delegate.getConnection(user, password));
        }
        @Override public PrintWriter getLogWriter() throws SQLException { return delegate.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) throws SQLException { delegate.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) throws SQLException { delegate.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() throws SQLException { return delegate.getLoginTimeout(); }
        @Override public Logger getParentLogger() { try { return delegate.getParentLogger(); } catch (Exception ignored) { return Logger.getLogger("global"); } }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { return delegate.unwrap(iface); }
        @Override public boolean isWrapperFor(Class<?> iface) throws SQLException { return delegate.isWrapperFor(iface); }
    }
}
