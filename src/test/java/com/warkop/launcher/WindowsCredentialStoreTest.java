package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Platform-independent policy checks; this class never calls Windows Credential Manager. */
class WindowsCredentialStoreTest {
    @Test
    void onlyRandomDisposableTestTargetsAreAccepted() {
        assertTrue(WindowsCredentialStore.isAllowedTestTarget(
                "WarkopTestCredential-0123456789abcdef0123456789ABCDEF"));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(null));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget("WarkopTestCredential-short"));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(WindowsCredentialStore.PRODUCTION_TARGET));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(WindowsCredentialStore.DIAGNOSTIC_TARGET));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(
                WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(
                WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02));
        assertFalse(WindowsCredentialStore.isAllowedTestTarget(
                WindowsCredentialStore.MARIADB_LAB_DIAGNOSTIC_TARGET));
    }

    @Test
    void productionTargetRemainsFixed() {
        assertEquals("WarkopRuntimeDatabase", WindowsCredentialStore.PRODUCTION_TARGET);
    }

    @Test
    void provisioningDiagnosticCredentialTargetIsDistinctForSecondDatabase() {
        assertEquals("WarkopProvisionValidationRuntime_20261211_02",
                WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02);
        assertFalse(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02
                .equals(WindowsCredentialStore.PRODUCTION_TARGET));
        assertFalse(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02
                .equals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET));
        assertEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02,
                WindowsCredentialStore.provisioningDiagnosticTargetFor(
                        DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02));
        assertEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET,
                WindowsCredentialStore.provisioningDiagnosticTargetFor(
                        DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE));
        assertThrows(IllegalArgumentException.class,
                () -> WindowsCredentialStore.provisioningDiagnosticTargetFor(DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class,
                () -> WindowsCredentialStore.provisioningDiagnosticTargetFor("sistem_informasi_warkop_test"));
    }

    @Test
    void labCredentialTargetIsUniqueAndCannotAliasProductionOrEarlierDiagnostics() {
        String target = WindowsCredentialStore.MARIADB_LAB_DIAGNOSTIC_TARGET;
        assertEquals("WarkopMariaDbLabValidation_20261211", target);
        assertNotEquals(WindowsCredentialStore.PRODUCTION_TARGET, target);
        assertNotEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET, target);
        assertNotEquals(WindowsCredentialStore.PROVISIONING_DIAGNOSTIC_TARGET_02, target);
        assertEquals(target, WindowsCredentialStore.provisioningDiagnosticTargetFor(
                DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE));
        assertThrows(IllegalArgumentException.class, () ->
                WindowsCredentialStore.provisioningDiagnosticTargetFor("sistem_informasi_warkop_test"));
    }
}
