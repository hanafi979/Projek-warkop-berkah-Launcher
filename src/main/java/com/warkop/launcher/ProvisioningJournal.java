package com.warkop.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;

/** Local, credential-free marker used to distinguish this launcher's interrupted setup. */
interface ProvisioningJournal {
    State read();
    void begin();
    void complete();

    enum State { NONE, IN_PROGRESS, COMPLETE, INVALID }
}

final class FileProvisioningJournal implements ProvisioningJournal {
    private static final String VERSION = "1";
    private final Path file;
    private final String databaseName;
    private final String schemaFingerprint;

    FileProvisioningJournal(Path file) {
        this(file, DatabaseSchemaValidator.TARGET_DATABASE);
    }

    FileProvisioningJournal(Path file, String databaseName) {
        if (!isAllowedDatabase(databaseName)) throw new IllegalArgumentException("Target jurnal tidak diizinkan.");
        this.file = file.toAbsolutePath().normalize();
        this.databaseName = databaseName;
        this.schemaFingerprint = loadSchemaFingerprint();
    }

    static FileProvisioningJournal forCurrentUser() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            throw new IllegalStateException("Folder data pengguna Windows tidak tersedia.");
        }
        return new FileProvisioningJournal(Path.of(localAppData, "Warkop", "database-setup.properties"));
    }

    static FileProvisioningJournal forProvisioningDiagnostic(Path file) {
        return forProvisioningDiagnostic(file, DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE);
    }

    static FileProvisioningJournal forProvisioningDiagnostic(Path file, String databaseName) {
        if (!DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE.equals(databaseName)
                && !DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02.equals(databaseName)
                && !DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName)) {
            throw new IllegalArgumentException("Target jurnal diagnostik tidak diizinkan.");
        }
        return new FileProvisioningJournal(file, databaseName);
    }

    private static boolean isAllowedDatabase(String databaseName) {
        return DatabaseSchemaValidator.TARGET_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.DIAGNOSTIC_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02.equals(databaseName)
                || DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName);
    }

    @Override
    public synchronized State read() {
        if (!Files.exists(file)) return State.NONE;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
            if (!VERSION.equals(properties.getProperty("version"))
                    || !databaseName.equals(properties.getProperty("database"))
                    || !schemaFingerprint.equals(properties.getProperty("schema.sha256"))) {
                return State.INVALID;
            }
            return switch (properties.getProperty("state", "")) {
                case "IN_PROGRESS" -> State.IN_PROGRESS;
                case "COMPLETE" -> State.COMPLETE;
                default -> State.INVALID;
            };
        } catch (IOException | RuntimeException error) {
            return State.INVALID;
        }
    }

    @Override
    public synchronized void begin() {
        if (read() != State.NONE) throw new IllegalStateException("Jurnal setup sudah ada atau tidak valid.");
        write(State.IN_PROGRESS);
    }

    @Override
    public synchronized void complete() {
        if (read() != State.IN_PROGRESS) throw new IllegalStateException("Jurnal setup tidak berada pada fase berjalan.");
        write(State.COMPLETE);
    }

    private void write(State state) {
        Properties properties = new Properties();
        properties.setProperty("version", VERSION);
        properties.setProperty("database", databaseName);
        properties.setProperty("schema.sha256", schemaFingerprint);
        properties.setProperty("state", state.name());
        Path temporary = null;
        try {
            Files.createDirectories(file.getParent());
            temporary = Files.createTempFile(file.getParent(), "database-setup-", ".tmp");
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "Warkop database setup state; contains no credentials");
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            throw new IllegalStateException("Jurnal setup tidak dapat disimpan.");
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
    }

    private static String loadSchemaFingerprint() {
        try (InputStream input = FileProvisioningJournal.class.getResourceAsStream("/database/schema.sql")) {
            if (input == null) throw new IllegalStateException("Resource schema database tidak ditemukan.");
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.readAllBytes()));
        } catch (IOException | NoSuchAlgorithmException error) {
            throw new IllegalStateException("Fingerprint schema database tidak dapat dihitung.");
        }
    }
}
