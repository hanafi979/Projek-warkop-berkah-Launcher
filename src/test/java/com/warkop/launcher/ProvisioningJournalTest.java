package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProvisioningJournalTest {
    @TempDir Path temporaryDirectory;

    @Test
    void journalMovesAtomicallyThroughSetupStatesAndContainsNoCredential() throws Exception {
        Path file = temporaryDirectory.resolve("database-setup.properties");
        var journal = new FileProvisioningJournal(file);

        assertEquals(ProvisioningJournal.State.NONE, journal.read());
        journal.begin();
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, journal.read());
        journal.complete();
        assertEquals(ProvisioningJournal.State.COMPLETE, journal.read());
        String contents = Files.readString(file);
        assertTrue(contents.contains("schema.sha256="));
        assertFalse(contents.toLowerCase(java.util.Locale.ROOT).contains("password"));
        assertFalse(contents.contains("WarkopRuntimeDatabase"));
    }

    @Test
    void invalidJournalIsNotAcceptedOrOverwritten() throws Exception {
        Path file = temporaryDirectory.resolve("database-setup.properties");
        Files.writeString(file, "version=1\ndatabase=sistem_informasi_warkop_test\nstate=COMPLETE\n");
        var journal = new FileProvisioningJournal(file);

        assertEquals(ProvisioningJournal.State.INVALID, journal.read());
        assertThrows(IllegalStateException.class, journal::begin);
    }

    @Test
    void diagnosticJournalIsBoundToTheAllowlistedDatabase() throws Exception {
        Path file = temporaryDirectory.resolve("diagnostic.properties");
        var diagnostic = FileProvisioningJournal.forProvisioningDiagnostic(file);
        diagnostic.begin();
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, diagnostic.read());

        var production = new FileProvisioningJournal(file);
        assertEquals(ProvisioningJournal.State.INVALID, production.read());
        assertThrows(IllegalArgumentException.class,
                () -> new FileProvisioningJournal(temporaryDirectory.resolve("unsafe.properties"),
                        "sistem_informasi_warkop_test"));
    }

    @Test
    void secondProvisioningDiagnosticJournalIsExplicitlyBoundToSecondDatabase() throws Exception {
        Path file = temporaryDirectory.resolve("diagnostic-02.properties");
        String target = DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02;
        var diagnostic = FileProvisioningJournal.forProvisioningDiagnostic(file, target);
        diagnostic.begin();
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, diagnostic.read());
        assertEquals(ProvisioningJournal.State.INVALID,
                new FileProvisioningJournal(file, DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE).read());
        assertThrows(IllegalArgumentException.class, () ->
                FileProvisioningJournal.forProvisioningDiagnostic(file, DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () ->
                FileProvisioningJournal.forProvisioningDiagnostic(file, "sistem_informasi_warkop_test"));
    }

    @Test
    void mariaDbLabJournalIsExplicitlyBoundToOnlyTheLabDatabase() throws Exception {
        Path file = temporaryDirectory.resolve("mariadb-lab.properties");
        String target = DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE;
        var diagnostic = FileProvisioningJournal.forProvisioningDiagnostic(file, target);
        diagnostic.begin();
        assertEquals(ProvisioningJournal.State.IN_PROGRESS, diagnostic.read());
        assertEquals(ProvisioningJournal.State.INVALID,
                new FileProvisioningJournal(file, DatabaseSchemaValidator.TARGET_DATABASE).read());
        assertThrows(IllegalArgumentException.class, () ->
                FileProvisioningJournal.forProvisioningDiagnostic(file, "sistem_informasi_warkop_test"));
    }
}
