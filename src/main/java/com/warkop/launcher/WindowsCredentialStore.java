package com.warkop.launcher;

import com.sun.jna.LastErrorException;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Windows Credential Manager adapter for the Warkop runtime database credential.
 * Password blobs are encoded as UTF-16LE and are never written to files or logs.
 */
public final class WindowsCredentialStore implements CredentialStore {
    public static final String PRODUCTION_TARGET = "WarkopRuntimeDatabase";
    static final String MARIADB_ADMINISTRATOR_TARGET = "WarkopMariaDbAdministrator";
    static final String DIAGNOSTIC_TARGET = "WarkopSchemaValidationRuntime";
    static final String PROVISIONING_DIAGNOSTIC_TARGET = "WarkopProvisionValidationRuntime_20261211_01";
    static final String PROVISIONING_DIAGNOSTIC_TARGET_02 = "WarkopProvisionValidationRuntime_20261211_02";
    static final String MARIADB_LAB_DIAGNOSTIC_TARGET = "WarkopMariaDbLabValidation_20261211";
    private static final int CRED_TYPE_GENERIC = 1;
    private static final int CRED_PERSIST_LOCAL_MACHINE = 2;
    private static final int ERROR_NOT_FOUND = 1168;
    private static final int MAX_CREDENTIAL_BLOB_BYTES = 5_120;
    private static final Pattern TEST_TARGET_PATTERN =
            Pattern.compile("^WarkopTestCredential-[0-9a-fA-F]{32}$");

    private final String target;

    public WindowsCredentialStore() {
        this(PRODUCTION_TARGET, true, false, false);
    }

    /*
     * Package-private and tightly restricted so tests can use only disposable targets.
     * Production and diagnostic targets cannot be supplied through this constructor.
     */
    WindowsCredentialStore(String target) {
        if (!isAllowedTestTarget(target)) {
            throw new IllegalArgumentException("Target credential uji tidak valid.");
        }
        this.target = target;
        requireWindows();
    }

    static boolean isAllowedTestTarget(String target) {
        return target != null && !target.equals(DIAGNOSTIC_TARGET)
                && !target.equals(PROVISIONING_DIAGNOSTIC_TARGET)
                && !target.equals(PROVISIONING_DIAGNOSTIC_TARGET_02)
                && !target.equals(MARIADB_LAB_DIAGNOSTIC_TARGET)
                && !target.equals(MARIADB_ADMINISTRATOR_TARGET)
                && TEST_TARGET_PATTERN.matcher(target).matches();
    }

    private WindowsCredentialStore(String target, boolean production, boolean diagnostic, boolean administrator) {
        if ((production ? 1 : 0) + (diagnostic ? 1 : 0) + (administrator ? 1 : 0) != 1
                || (production && !PRODUCTION_TARGET.equals(target))
                || (administrator && !MARIADB_ADMINISTRATOR_TARGET.equals(target))
                || (diagnostic && !PROVISIONING_DIAGNOSTIC_TARGET.equals(target)
                    && !PROVISIONING_DIAGNOSTIC_TARGET_02.equals(target)
                    && !MARIADB_LAB_DIAGNOSTIC_TARGET.equals(target))) {
            throw new IllegalArgumentException("Target credential tidak valid.");
        }
        this.target = target;
        requireWindows();
    }

    static WindowsCredentialStore forProduction() {
        return new WindowsCredentialStore(PRODUCTION_TARGET, true, false, false);
    }

    static WindowsCredentialStore forMariaDbAdministrator() {
        return new WindowsCredentialStore(MARIADB_ADMINISTRATOR_TARGET, false, false, true);
    }

    /** Diagnostic-only store for the allowlisted disposable MariaDB provisioning test. */
    static WindowsCredentialStore forProvisioningDiagnostic() {
        return new WindowsCredentialStore(PROVISIONING_DIAGNOSTIC_TARGET, false, true, false);
    }

    static WindowsCredentialStore forProvisioningDiagnostic(String databaseName) {
        return new WindowsCredentialStore(provisioningDiagnosticTargetFor(databaseName), false, true, false);
    }

    static String provisioningDiagnosticTargetFor(String databaseName) {
        return switch (databaseName) {
            case DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE -> PROVISIONING_DIAGNOSTIC_TARGET;
            case DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02 -> PROVISIONING_DIAGNOSTIC_TARGET_02;
            case DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE -> MARIADB_LAB_DIAGNOSTIC_TARGET;
            default -> throw new IllegalArgumentException("Target credential diagnostik tidak diizinkan.");
        };
    }

    public String target() {
        return target;
    }

    @Override public void save(String username, char[] password) {
        requireWindows();
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username credential wajib diisi.");
        }
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("Password credential wajib diisi.");
        }

        byte[] blobBytes = encodeUtf16Le(password);
        Memory targetMemory = null;
        Memory usernameMemory = null;
        Memory blobMemory = null;
        try {
            if (blobBytes.length > MAX_CREDENTIAL_BLOB_BYTES) {
                throw new IllegalArgumentException("Password melebihi batas Windows Credential Manager.");
            }

            targetMemory = wideString(target);
            usernameMemory = wideString(username);
            blobMemory = new Memory(blobBytes.length);
            blobMemory.write(0, blobBytes, 0, blobBytes.length);

            NativeCredential nativeCredential = new NativeCredential();
            nativeCredential.Flags = 0;
            nativeCredential.Type = CRED_TYPE_GENERIC;
            nativeCredential.TargetName = targetMemory;
            nativeCredential.Comment = null;
            nativeCredential.LastWrittenLow = 0;
            nativeCredential.LastWrittenHigh = 0;
            nativeCredential.CredentialBlobSize = blobBytes.length;
            nativeCredential.CredentialBlob = blobMemory;
            nativeCredential.Persist = CRED_PERSIST_LOCAL_MACHINE;
            nativeCredential.AttributeCount = 0;
            nativeCredential.Attributes = null;
            nativeCredential.TargetAlias = null;
            nativeCredential.UserName = usernameMemory;
            nativeCredential.write();

            Native.setLastError(0);
            try {
                if (!Advapi32.INSTANCE.CredWriteW(nativeCredential, 0)) {
                    throw windowsFailure("menyimpan", Native.getLastError());
                }
            } catch (LastErrorException error) {
                throw windowsFailure("menyimpan", error.getErrorCode());
            }
        } finally {
            Arrays.fill(blobBytes, (byte) 0);
            if (blobMemory != null) {
                blobMemory.clear();
                blobMemory.close();
            }
            if (usernameMemory != null) {
                usernameMemory.clear();
                usernameMemory.close();
            }
            if (targetMemory != null) {
                targetMemory.clear();
                targetMemory.close();
            }
        }
    }

    @Override public Optional<Credential> read() {
        requireWindows();
        PointerByReference result = new PointerByReference();
        Native.setLastError(0);
        try {
            if (!Advapi32.INSTANCE.CredReadW(new com.sun.jna.WString(target), CRED_TYPE_GENERIC, 0, result)) {
                int errorCode = Native.getLastError();
                if (errorCode == ERROR_NOT_FOUND) {
                    return Optional.empty();
                }
                throw windowsFailure("membaca", errorCode);
            }
        } catch (LastErrorException error) {
            if (error.getErrorCode() == ERROR_NOT_FOUND) {
                return Optional.empty();
            }
            throw windowsFailure("membaca", error.getErrorCode());
        }

        Pointer credentialPointer = result.getValue();
        if (credentialPointer == null) {
            throw new CredentialStoreException("Windows Credential Manager mengembalikan data kosong.", 0);
        }

        try {
            NativeCredential stored = new NativeCredential(credentialPointer);
            stored.read();
            if (stored.CredentialBlobSize < 0
                    || stored.CredentialBlobSize > MAX_CREDENTIAL_BLOB_BYTES
                    || (stored.CredentialBlobSize % 2) != 0
                    || (stored.CredentialBlobSize > 0 && stored.CredentialBlob == null)) {
                throw new CredentialStoreException("Format credential Windows tidak valid.", 0);
            }

            String username = stored.UserName == null ? "" : stored.UserName.getWideString(0);
            byte[] blobBytes = stored.CredentialBlobSize == 0
                    ? new byte[0]
                    : stored.CredentialBlob.getByteArray(0, stored.CredentialBlobSize);
            try {
                return Optional.of(new Credential(username, decodeUtf16Le(blobBytes)));
            } finally {
                Arrays.fill(blobBytes, (byte) 0);
            }
        } finally {
            Advapi32.INSTANCE.CredFree(credentialPointer);
        }
    }

    @Override public boolean exists() {
        Optional<Credential> credential = read();
        credential.ifPresent(Credential::close);
        return credential.isPresent();
    }

    /**
     * Deletes this store's target only when explicitly invoked by the caller.
     * Returns false when the target is already absent.
     */
    @Override public boolean delete() {
        requireWindows();
        Native.setLastError(0);
        try {
            if (Advapi32.INSTANCE.CredDeleteW(new com.sun.jna.WString(target), CRED_TYPE_GENERIC, 0)) {
                return true;
            }
            int errorCode = Native.getLastError();
            if (errorCode == ERROR_NOT_FOUND) {
                return false;
            }
            throw windowsFailure("menghapus", errorCode);
        } catch (LastErrorException error) {
            if (error.getErrorCode() == ERROR_NOT_FOUND) {
                return false;
            }
            throw windowsFailure("menghapus", error.getErrorCode());
        }
    }

    private static Memory wideString(String value) {
        Memory memory = new Memory(((long) value.length() + 1L) * Native.WCHAR_SIZE);
        memory.setWideString(0, value);
        return memory;
    }

    private static byte[] encodeUtf16Le(char[] value) {
        byte[] bytes = new byte[value.length * 2];
        for (int i = 0; i < value.length; i++) {
            bytes[i * 2] = (byte) value[i];
            bytes[i * 2 + 1] = (byte) (value[i] >>> 8);
        }
        return bytes;
    }

    private static char[] decodeUtf16Le(byte[] value) {
        char[] chars = new char[value.length / 2];
        for (int i = 0; i < chars.length; i++) {
            chars[i] = (char) ((value[i * 2] & 0xff) | ((value[i * 2 + 1] & 0xff) << 8));
        }
        return chars;
    }

    private static CredentialStoreException windowsFailure(String operation, int errorCode) {
        String message;
        try {
            message = new com.sun.jna.platform.win32.Win32Exception(errorCode).getMessage();
        } catch (RuntimeException formattingFailure) {
            message = "Windows Credential Manager menolak operasi.";
        }
        return new CredentialStoreException(
                "Gagal " + operation + " credential Windows (kode " + errorCode + "): " + message,
                errorCode);
    }

    private static void requireWindows() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) {
            throw new CredentialStoreException("Windows Credential Manager hanya tersedia di Windows.", 0);
        }
    }

    public static final class Credential implements CredentialStore.Credential {
        private final String username;
        private char[] password;

        private Credential(String username, char[] password) {
            this.username = username;
            this.password = password;
        }

        public String username() {
            return username;
        }

        public synchronized char[] passwordCopy() {
            if (password == null) {
                throw new IllegalStateException("Credential sudah dibersihkan dari memori.");
            }
            return password.clone();
        }

        @Override
        public synchronized void close() {
            if (password != null) {
                Arrays.fill(password, '\0');
                password = null;
            }
        }
    }

    public static final class CredentialStoreException extends RuntimeException {
        private final int windowsErrorCode;

        private CredentialStoreException(String message, int windowsErrorCode) {
            super(message);
            this.windowsErrorCode = windowsErrorCode;
        }

        public int windowsErrorCode() {
            return windowsErrorCode;
        }
    }

    private interface Advapi32 extends StdCallLibrary {
        Advapi32 INSTANCE = Native.load("Advapi32", Advapi32.class, W32APIOptions.UNICODE_OPTIONS);

        boolean CredWriteW(NativeCredential credential, int flags) throws LastErrorException;

        boolean CredReadW(com.sun.jna.WString target, int type, int flags,
                          PointerByReference credential) throws LastErrorException;

        boolean CredDeleteW(com.sun.jna.WString target, int type, int flags) throws LastErrorException;

        void CredFree(Pointer credential);
    }

    @com.sun.jna.Structure.FieldOrder({
        "Flags", "Type", "TargetName", "Comment", "LastWrittenLow", "LastWrittenHigh",
        "CredentialBlobSize", "CredentialBlob", "Persist", "AttributeCount",
        "Attributes", "TargetAlias", "UserName"
    })
    public static class NativeCredential extends com.sun.jna.Structure {
        public int Flags;
        public int Type;
        public Pointer TargetName;
        public Pointer Comment;
        public int LastWrittenLow;
        public int LastWrittenHigh;
        public int CredentialBlobSize;
        public Pointer CredentialBlob;
        public int Persist;
        public int AttributeCount;
        public Pointer Attributes;
        public Pointer TargetAlias;
        public Pointer UserName;

        public NativeCredential() {
            super();
        }

        public NativeCredential(Pointer pointer) {
            super(pointer);
        }
    }

}
