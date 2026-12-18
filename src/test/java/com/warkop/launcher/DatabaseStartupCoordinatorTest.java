package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DatabaseStartupCoordinatorTest {
    private final DatabaseStartupCoordinator coordinator = new DatabaseStartupCoordinator();

    @Test
    void missingDatabaseShowsWizardThenContinuesOnlyAfterSetupAndRuntimeValidation() throws Exception {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        operations.credentialAfterWizard = true;
        operations.statusAfterWizard = DatabaseSchemaValidator.Status.SCHEMA_VALID;
        operations.journalStateAfterWizard = ProvisioningJournal.State.COMPLETE;
        coordinator.start(operations);
        assertEquals(1, operations.wizardCalls);
        assertEquals(1, operations.validationCalls);
        assertEquals(1, operations.continueCalls);
    }

    @Test
    void existingValidDatabaseWithRuntimeCredentialSkipsWizard() throws Exception {
        FakeOperations operations = new FakeOperations(true, DatabaseSchemaValidator.Status.SCHEMA_VALID,
                FirstRunWizard.Outcome.CANCELLED);
        coordinator.start(operations);
        assertEquals(0, operations.wizardCalls);
        assertEquals(1, operations.continueCalls);
    }

    @Test
    void existingSchemaMismatchStopsWithoutWizardOrApplicationLaunch() {
        FakeOperations operations = new FakeOperations(true, DatabaseSchemaValidator.Status.SCHEMA_MISMATCH,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(0, operations.wizardCalls);
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void cancelledOrFailedSetupStopsBeforeApiAndDesktop() {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                FirstRunWizard.Outcome.CANCELLED);
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(1, operations.wizardCalls);
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void setupWithoutSavedRuntimeCredentialStopsBeforeApiAndDesktop() {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        operations.journalStateAfterWizard = ProvisioningJournal.State.COMPLETE;
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void inProgressJournalAlwaysShowsRecoveryWizardEvenWhenSchemaAndCredentialAreValid() throws Exception {
        FakeOperations operations = new FakeOperations(true, DatabaseSchemaValidator.Status.SCHEMA_VALID,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        operations.journalState = ProvisioningJournal.State.IN_PROGRESS;
        operations.journalStateAfterWizard = ProvisioningJournal.State.COMPLETE;
        operations.credentialAfterWizard = true;
        coordinator.start(operations);
        assertEquals(1, operations.wizardCalls);
        assertEquals(1, operations.continueCalls);
    }

    @Test
    void completeJournalWithoutCredentialStopsWithoutShowingSetupWizard() {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.SCHEMA_VALID,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        operations.journalState = ProvisioningJournal.State.COMPLETE;
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(0, operations.wizardCalls);
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void invalidJournalStopsBeforeWizardOrStartup() {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                FirstRunWizard.Outcome.SETUP_COMPLETED);
        operations.journalState = ProvisioningJournal.State.INVALID;
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(0, operations.wizardCalls);
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void existingDatabaseWithoutRuntimeCredentialNeverLaunchesOrRunsProvisioning() {
        FakeOperations operations = new FakeOperations(false, DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                FirstRunWizard.Outcome.EXISTING_DATABASE_VALID);
        assertThrows(DatabaseStartupCoordinator.StartupException.class, () -> coordinator.start(operations));
        assertEquals(1, operations.wizardCalls);
        assertEquals(0, operations.continueCalls);
    }

    @Test
    void failedApiHealthCheckNeverOpensDesktop() {
        boolean[] desktopOpened = {false};
        assertThrows(DatabaseStartupCoordinator.StartupException.class,
                () -> DatabaseStartupCoordinator.afterHealthCheck(false, () -> desktopOpened[0] = true));
        assertFalse(desktopOpened[0]);
    }

    @Test
    void successfulApiHealthCheckOpensDesktop() throws Exception {
        boolean[] desktopOpened = {false};
        DatabaseStartupCoordinator.afterHealthCheck(true, () -> desktopOpened[0] = true);
        assertTrue(desktopOpened[0]);
    }

    private static final class FakeOperations implements DatabaseStartupCoordinator.Operations {
        private boolean credentialAvailable;
        private boolean credentialAfterWizard;
        private DatabaseSchemaValidator.Status status;
        private DatabaseSchemaValidator.Status statusAfterWizard;
        private ProvisioningJournal.State journalState = ProvisioningJournal.State.NONE;
        private ProvisioningJournal.State journalStateAfterWizard = ProvisioningJournal.State.NONE;
        private final FirstRunWizard.Outcome outcome;
        private int wizardCalls;
        private int validationCalls;
        private int continueCalls;

        FakeOperations(boolean credentialAvailable, DatabaseSchemaValidator.Status status,
                       FirstRunWizard.Outcome outcome) {
            this.credentialAvailable = credentialAvailable;
            this.status = status;
            this.statusAfterWizard = status;
            this.outcome = outcome;
        }
        @Override public boolean runtimeCredentialAvailable() { return credentialAvailable; }
        @Override public ProvisioningJournal.State journalState() { return journalState; }
        @Override public DatabaseSchemaValidator.InspectionResult inspectUsingRuntimeCredential() {
            validationCalls++;
            return new DatabaseSchemaValidator.InspectionResult(status, List.of());
        }
        @Override public FirstRunWizard.Outcome showWizard() {
            wizardCalls++;
            credentialAvailable = credentialAfterWizard;
            status = statusAfterWizard;
            journalState = journalStateAfterWizard;
            return outcome;
        }
        @Override public void continueStartup() { continueCalls++; }
    }
}
