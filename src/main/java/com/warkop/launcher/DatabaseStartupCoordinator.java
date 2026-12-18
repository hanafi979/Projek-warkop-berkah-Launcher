package com.warkop.launcher;

import java.util.Objects;

/** Guards the API/Desktop launch behind validated schema and stored runtime credentials. */
final class DatabaseStartupCoordinator {
    interface Operations {
        ProvisioningJournal.State journalState() throws Exception;
        boolean runtimeCredentialAvailable() throws Exception;
        DatabaseSchemaValidator.InspectionResult inspectUsingRuntimeCredential() throws Exception;
        FirstRunWizard.Outcome showWizard() throws Exception;
        void continueStartup() throws Exception;
    }

    void start(Operations operations) throws Exception {
        Objects.requireNonNull(operations);
        ProvisioningJournal.State journalState = operations.journalState();
        if (journalState == ProvisioningJournal.State.INVALID) {
            throw new StartupException("Jurnal setup tidak valid. Startup dihentikan; periksa kondisi database secara manual.");
        }
        if (journalState == ProvisioningJournal.State.IN_PROGRESS) {
            resumeSetup(operations);
            return;
        }
        if (journalState == ProvisioningJournal.State.COMPLETE) {
            if (!operations.runtimeCredentialAvailable()) {
                throw new StartupException("Setup tercatat selesai tetapi credential runtime tidak tersedia. Startup dihentikan; pulihkan credential secara manual.");
            }
            requireValidSchemaAndContinue(operations);
            return;
        }
        boolean hasCredential = operations.runtimeCredentialAvailable();
        if (hasCredential) {
            DatabaseSchemaValidator.InspectionResult inspection = operations.inspectUsingRuntimeCredential();
            if (inspection.status() == DatabaseSchemaValidator.Status.SCHEMA_VALID) {
                operations.continueStartup();
                return;
            }
            if (inspection.status() == DatabaseSchemaValidator.Status.SCHEMA_MISMATCH) {
                throw new StartupException("Database sudah ada tetapi skemanya tidak sesuai. Tidak ada perubahan dilakukan; startup dihentikan.");
            }
        }

        FirstRunWizard.Outcome wizardOutcome = operations.showWizard();
        if (wizardOutcome == FirstRunWizard.Outcome.CANCELLED) {
            throw new StartupException("Setup database belum diselesaikan. API dan Desktop tidak dijalankan.");
        }
        if (wizardOutcome == FirstRunWizard.Outcome.EXISTING_DATABASE_VALID) {
            throw new StartupException("Database existing valid tetapi credential runtime belum tersedia. Tidak ada akun yang diubah; minta administrator memulihkan akses.");
        }
        requireCompletedSetup(operations);
    }

    private void resumeSetup(Operations operations) throws Exception {
        FirstRunWizard.Outcome wizardOutcome = operations.showWizard();
        if (wizardOutcome != FirstRunWizard.Outcome.SETUP_COMPLETED) {
            throw new StartupException("Setup terhenti sebelumnya belum dipulihkan. API dan Desktop tidak dijalankan; periksa kondisi database.");
        }
        requireCompletedSetup(operations);
    }

    private void requireCompletedSetup(Operations operations) throws Exception {
        if (operations.journalState() != ProvisioningJournal.State.COMPLETE) {
            throw new StartupException("Wizard berakhir tanpa jurnal setup COMPLETE. Startup dihentikan.");
        }
        if (!operations.runtimeCredentialAvailable()) {
            throw new StartupException("Credential runtime database belum tersedia. Database existing tidak diubah dan startup dihentikan.");
        }
        requireValidSchemaAndContinue(operations);
    }

    private void requireValidSchemaAndContinue(Operations operations) throws Exception {
        DatabaseSchemaValidator.InspectionResult finalInspection = operations.inspectUsingRuntimeCredential();
        if (finalInspection.status() != DatabaseSchemaValidator.Status.SCHEMA_VALID) {
            throw new StartupException("Skema database belum tervalidasi. API dan Desktop tidak dijalankan.");
        }
        operations.continueStartup();
    }

    static void afterHealthCheck(boolean apiHealthy, CheckedAction openDesktop) throws Exception {
        if (!apiHealthy) throw new StartupException("API belum lulus health check; Desktop tidak dijalankan.");
        Objects.requireNonNull(openDesktop).run();
    }

    @FunctionalInterface
    interface CheckedAction { void run() throws Exception; }

    static final class StartupException extends Exception {
        StartupException(String message) { super(message); }
    }
}
