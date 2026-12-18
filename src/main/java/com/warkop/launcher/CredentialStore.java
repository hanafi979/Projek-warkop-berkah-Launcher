package com.warkop.launcher;

import java.util.Optional;

/** Narrow credential-store port so application behavior can be unit-tested without Windows APIs. */
interface CredentialStore {
    void save(String username, char[] password);
    Optional<? extends Credential> read();
    boolean exists();
    boolean delete();

    interface Credential extends AutoCloseable {
        String username();
        char[] passwordCopy();
        @Override void close();
    }
}
