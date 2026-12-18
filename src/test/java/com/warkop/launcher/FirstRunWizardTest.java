package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FirstRunWizardTest {
    @Test
    void accountInputRejectsEmptyAndCaseInsensitiveDuplicateUsernames() {
        var errors = FirstRunWizardInput.validateAccounts("Admin", " ",
                "AdminPass1234".toCharArray(), "AdminPass1234".toCharArray(),
                "Kasir", "ADMIN", "CashierPass1234".toCharArray(), "CashierPass1234".toCharArray());
        assertTrue(errors.stream().anyMatch(error -> error.contains("Username Admin wajib")));
        var duplicateErrors = FirstRunWizardInput.validateAccounts("Admin", "Admin",
                "AdminPass1234".toCharArray(), "AdminPass1234".toCharArray(),
                "Kasir", "admin", "CashierPass1234".toCharArray(), "CashierPass1234".toCharArray());
        assertTrue(duplicateErrors.stream().anyMatch(error -> error.contains("Username Admin dan Kasir harus berbeda")));
    }

    @Test
    void accountInputRejectsMismatchedConfirmationAndWeakPassword() {
        var errors = FirstRunWizardInput.validateAccounts("Admin", "admin",
                "weak".toCharArray(), "different".toCharArray(),
                "Kasir", "cashier", "CashierPass1234".toCharArray(), "CashierPass1234".toCharArray());
        assertTrue(errors.stream().anyMatch(error -> error.contains("Konfirmasi password Admin tidak cocok")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("minimal 12 karakter")));
        assertTrue(errors.stream().anyMatch(error -> error.contains("huruf besar, huruf kecil, dan angka")));
    }

    @Test
    void accountInputAcceptsTwoDistinctStrongAccounts() {
        var errors = FirstRunWizardInput.validateAccounts("Admin Warkop", "admin-awal",
                "AdminPass1234".toCharArray(), "AdminPass1234".toCharArray(),
                "Kasir Warkop", "kasir-awal", "KasirPass1234".toCharArray(), "KasirPass1234".toCharArray());
        assertTrue(errors.isEmpty());
    }

    @Test
    void navigationFollowsTheSixPagesAndFailedSetupNeverBecomesComplete() {
        var navigation = new FirstRunWizardNavigation();
        assertEquals(FirstRunWizardNavigation.Page.WELCOME, navigation.page());
        assertTrue(navigation.next());
        assertEquals(FirstRunWizardNavigation.Page.MARIADB, navigation.page());
        assertTrue(navigation.next());
        assertEquals(FirstRunWizardNavigation.Page.ACCOUNTS, navigation.page());
        assertTrue(navigation.next());
        assertEquals(FirstRunWizardNavigation.Page.CONFIRM, navigation.page());
        assertFalse(navigation.setupSucceeded());
        assertTrue(navigation.beginSetup());
        navigation.setupFailed();
        assertEquals(FirstRunWizardNavigation.Page.CONFIRM, navigation.page());
        assertTrue(navigation.beginSetup());
        assertTrue(navigation.setupSucceeded());
        assertEquals(FirstRunWizardNavigation.Page.COMPLETE, navigation.page());
    }
}
