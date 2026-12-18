package com.warkop.launcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Pure input validation for the first-run wizard. */
final class FirstRunWizardInput {
    private FirstRunWizardInput() { }

    static List<String> validateAccounts(String adminName, String adminUsername,
            char[] adminPassword, char[] adminConfirmation, String cashierName,
            String cashierUsername, char[] cashierPassword, char[] cashierConfirmation) {
        List<String> errors = new ArrayList<>();
        validateName("Nama Admin", adminName, errors);
        validateUsername("Username Admin", adminUsername, errors);
        validatePassword("Admin", adminPassword, adminConfirmation, errors);
        validateName("Nama Kasir", cashierName, errors);
        validateUsername("Username Kasir", cashierUsername, errors);
        validatePassword("Kasir", cashierPassword, cashierConfirmation, errors);
        String adminNormalized = normalizeUsername(adminUsername);
        String cashierNormalized = normalizeUsername(cashierUsername);
        if (!adminNormalized.isEmpty() && adminNormalized.equals(cashierNormalized)) {
            errors.add("Username Admin dan Kasir harus berbeda.");
        }
        return List.copyOf(errors);
    }

    static String normalizeUsername(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    private static void validateName(String label, String name, List<String> errors) {
        if (name == null || name.isBlank()) errors.add(label + " wajib diisi.");
        else if (name.trim().length() > 100) errors.add(label + " maksimal 100 karakter.");
    }

    private static void validateUsername(String label, String username, List<String> errors) {
        if (username == null || username.isBlank()) errors.add(label + " wajib diisi.");
        else if (username.trim().length() > 50) errors.add(label + " maksimal 50 karakter.");
    }

    private static void validatePassword(String label, char[] password, char[] confirmation,
            List<String> errors) {
        if (password == null || password.length == 0) {
            errors.add("Password " + label + " wajib diisi.");
            return;
        }
        if (password.length < 12) errors.add("Password " + label + " minimal 12 karakter.");
        if (password.length > 1024) errors.add("Password " + label + " maksimal 1024 karakter.");
        boolean upper = false, lower = false, digit = false;
        for (char value : password) {
            upper |= Character.isUpperCase(value);
            lower |= Character.isLowerCase(value);
            digit |= Character.isDigit(value);
        }
        if (!(upper && lower && digit)) {
            errors.add("Password " + label + " harus memuat huruf besar, huruf kecil, dan angka.");
        }
        if (!ArraysEqual(password, confirmation)) errors.add("Konfirmasi password " + label + " tidak cocok.");
    }

    private static boolean ArraysEqual(char[] first, char[] second) {
        return first != null && second != null && java.util.Arrays.equals(first, second);
    }
}
