package com.warkop.launcher;

import java.util.Arrays;

/** Temporary in-memory account input; its password is cleared when closed. */
final class InitialEmployeeAccount implements AutoCloseable {
    private final String name;
    private final String username;
    private final String role;
    private char[] password;

    InitialEmployeeAccount(String name, String username, String role, char[] password) {
        this.name = name;
        this.username = username;
        this.role = role;
        this.password = password == null ? null : password.clone();
    }

    String name() { return name; }
    String username() { return username; }
    String role() { return role; }

    synchronized char[] passwordCopy() {
        if (password == null) throw new IllegalStateException("Password akun sudah dibersihkan.");
        return password.clone();
    }

    InitialEmployeeAccount copy() {
        char[] copy = passwordCopy();
        try { return new InitialEmployeeAccount(name, username, role, copy); }
        finally { Arrays.fill(copy, '\0'); }
    }

    @Override public synchronized void close() {
        if (password != null) {
            Arrays.fill(password, '\0');
            password = null;
        }
    }
}
