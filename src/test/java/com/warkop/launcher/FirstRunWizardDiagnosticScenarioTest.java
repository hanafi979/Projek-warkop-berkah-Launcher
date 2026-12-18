package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.Test;

class FirstRunWizardDiagnosticScenarioTest {
    @Test
    void connectionFailureIsSimulatedAndDoesNotReachSetup() {
        var operations = new FirstRunWizard.DiagnosticOperations(
                FirstRunWizard.DiagnosticScenario.CONNECTION_FAILURE);
        assertThrows(SQLException.class,
                () -> operations.testConnection("localhost", 3306, "dummy", new char[0]));
        assertTrue(FirstRunWizard.shouldBlockClose(true, false));
    }

    @Test
    void setupFailureEmitsPhaseAndThrowsWithoutSuccessResult() {
        var operations = new FirstRunWizard.DiagnosticOperations(
                FirstRunWizard.DiagnosticScenario.SETUP_FAILURE);
        List<String> phases = new ArrayList<>();
        assertThrows(IllegalStateException.class, () -> operations.setup("localhost", 3306, "dummy",
                new char[0], new char[0], List.of(), phases::add));
        assertEquals(List.of("Simulasi validasi skema (tanpa database)."), phases);
    }

    @Test
    void slowSetupRunsOffEdtPathThenCompletesAndCloseIsBlockedWhileActive() throws Exception {
        var operations = new FirstRunWizard.DiagnosticOperations(
                FirstRunWizard.DiagnosticScenario.SLOW_SETUP, 120);
        List<String> phases = new ArrayList<>();
        FutureTask<DatabaseProvisioningService.Status> task = new FutureTask<>(() -> operations.setup(
                "localhost", 3306, "dummy", new char[0], new char[0], List.of(), phases::add).status());
        Thread worker = new Thread(task, "diagnostic-slow-setup-test");
        worker.setDaemon(true);
        worker.start();
        Thread.sleep(25);
        assertTrue(worker.isAlive(), "Slow scenario should remain in background during its delay.");
        assertTrue(FirstRunWizard.shouldBlockClose(false, true));
        worker.join(2_000);
        assertFalse(worker.isAlive(), "Diagnostic setup worker must finish within its bounded delay.");
        assertEquals(DatabaseProvisioningService.Status.DATABASE_CREATED, task.get());
        assertTrue(phases.contains("Simulasi setup selesai."));
        assertFalse(FirstRunWizard.shouldBlockClose(false, false));
    }

    @Test
    void staleConnectionWorkerResultIsIgnoredAfterPageOrRequestChanges() {
        var mariadb = FirstRunWizardNavigation.Page.MARIADB;
        var accounts = FirstRunWizardNavigation.Page.ACCOUNTS;
        assertTrue(FirstRunWizard.isConnectionResultCurrent(4, 4, mariadb, mariadb, false));
        assertFalse(FirstRunWizard.isConnectionResultCurrent(4, 5, mariadb, mariadb, false));
        assertFalse(FirstRunWizard.isConnectionResultCurrent(4, 4, mariadb, accounts, false));
        assertFalse(FirstRunWizard.isConnectionResultCurrent(4, 4, mariadb, mariadb, true));
    }

    @Test
    void navigationAndInputMutationAreLockedWhileEitherWorkerRuns() {
        assertTrue(FirstRunWizard.isWorkerNavigationLocked(true, false));
        assertTrue(FirstRunWizard.isWorkerNavigationLocked(false, true));
        assertTrue(FirstRunWizard.isWorkerNavigationLocked(true, true));
        assertFalse(FirstRunWizard.isWorkerNavigationLocked(false, false));
    }
}
