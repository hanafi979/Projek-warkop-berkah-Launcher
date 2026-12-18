package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PortableMariaDbManagerTest {
    @TempDir Path temporaryDirectory;

    @Test
    void productionManagerUsesPersistentUserDataPathAndDedicatedLoopbackPort() {
        Path localAppData = temporaryDirectory.resolve("LocalAppData");
        Path appDirectory = temporaryDirectory.resolve("app");
        Path log = localAppData.resolve("Warkop/logs/mariadb.log");
        PortableMariaDbManager manager = PortableMariaDbManager.forProduction(
                appDirectory, localAppData, log, ignored -> { });

        assertEquals(33118, manager.port());
        assertEquals(localAppData.resolve("Warkop/MariaDB/data"), manager.dataDirectory());
        assertEquals(localAppData.resolve("Warkop/MariaDB/my.ini"), manager.configFile());
        assertFalse(manager.dataDirectory().startsWith(appDirectory), "Persistent database data must live outside the app image.");
    }

    @Test
    void serverArgumentsPinLoopbackAndPortablePortWithoutReadingDefaults() {
        var args = PortableMariaDbManager.serverArguments(Path.of("mariadbd.exe"),
                Path.of("C:/bundle/mariadb"), Path.of("C:/user/Warkop/MariaDB/data"), 33118,
                Path.of("C:/user/Warkop/logs/mariadb.log"));

        assertEquals("--no-defaults", args.get(1));
        assertTrue(args.contains("--port=33118"));
        assertTrue(args.contains("--bind-address=127.0.0.1"));
        assertTrue(args.stream().noneMatch(arg -> arg.contains("3306") || arg.contains("33117")));
    }

    @Test
    void productionAndDiagnosticJdbcEndpointsRemainSeparated() {
        assertEquals("127.0.0.1", MariaDbEndpoints.PRODUCTION_HOST);
        assertEquals(33118, MariaDbEndpoints.PRODUCTION_PORT);
        assertTrue(MariaDbEndpoints.PRODUCTION_RUNTIME_URL.contains("127.0.0.1:33118/sistem_informasi_warkop"));
        assertTrue(MariaDbEndpoints.DIAGNOSTIC_ADMIN_URL.contains("localhost:3306"));
        assertTrue(MariaDbEndpoints.LAB_ADMIN_URL.contains("127.0.0.1:33117"));
    }

    @Test
    void existingConfigAcceptsVerifiedPreviousImageWithoutRewritingIt() throws Exception {
        Path current = temporaryDirectory.resolve("dist-portable-new/WarkopLauncher/app/mariadb-11.8.10-winx64");
        Path previous = temporaryDirectory.resolve("dist-portable-old/WarkopLauncher/app/mariadb-11.8.10-winx64");
        Path data = temporaryDirectory.resolve("user/MariaDB/data");
        String config = config(previous, data, 33118, "127.0.0.1");
        boolean[] verifierCalled = {false};

        assertDoesNotThrow(() -> PortableMariaDbManager.validateExistingConfig(config, current, data, 33118,
                candidate -> { verifierCalled[0] = true; return candidate.equals(previous.toAbsolutePath().normalize()); }));
        assertTrue(verifierCalled[0]);
        assertTrue(config.contains("basedir=" + previous.toString().replace('\\', '/')));
    }

    @Test
    void existingConfigAcceptsCurrentImage() {
        Path current = temporaryDirectory.resolve("app/mariadb-11.8.10-winx64");
        Path data = temporaryDirectory.resolve("user/MariaDB/data");
        assertDoesNotThrow(() -> PortableMariaDbManager.validateExistingConfig(
                config(current, data, 33118, "127.0.0.1"), current, data, 33118,
                candidate -> fail("Current image must not use legacy verifier.")));
    }

    @Test
    void existingConfigRejectsUnverifiedOrArbitraryBasedir() {
        Path current = temporaryDirectory.resolve("app/current");
        Path arbitrary = temporaryDirectory.resolve("other/mariadb");
        Path data = temporaryDirectory.resolve("user/data");
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(config(arbitrary, data, 33118, "127.0.0.1"),
                        current, data, 33118, candidate -> false));
    }

    @Test
    void existingConfigRejectsRelativePaths() {
        Path current = temporaryDirectory.resolve("app/current");
        Path data = temporaryDirectory.resolve("user/data");
        String relative = "[mysqld]\n"
                + "basedir=app/current\n"
                + "datadir=user/data\n"
                + "port=33118\n"
                + "bind-address=127.0.0.1\n";
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(relative, current, data, 33118, candidate -> false));
    }

    @Test
    void existingConfigRejectsDataDirectoryPortAndBindAddressMismatch() {
        Path current = temporaryDirectory.resolve("app/current");
        Path data = temporaryDirectory.resolve("user/data");
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(config(current, data.resolveSibling("other"), 33118, "127.0.0.1"),
                        current, data, 33118, candidate -> false));
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(config(current, data, 3306, "127.0.0.1"),
                        current, data, 33118, candidate -> false));
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(config(current, data, 33118, "0.0.0.0"),
                        current, data, 33118, candidate -> false));
    }

    @Test
    void existingConfigRejectsUnknownSectionsAdditionalOptionsAndDuplicateKeys() {
        Path current = temporaryDirectory.resolve("app/current");
        Path data = temporaryDirectory.resolve("user/data");
        String valid = config(current, data, 33118, "127.0.0.1");
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(valid + "skip-networking=0\n", current, data, 33118, candidate -> false));
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(valid + "[client]\nport=33118\n", current, data, 33118, candidate -> false));
        assertThrows(PortableMariaDbManager.StartException.class, () ->
                PortableMariaDbManager.validateExistingConfig(valid + "port=33118\n", current, data, 33118, candidate -> false));
    }

    @Test
    void legacyImageVerifierRequiresAllowlistedPathAndMatchingExecutableHash() throws Exception {
        Path allowedHome = temporaryDirectory.resolve("previous/WarkopLauncher/app/mariadb-11.8.10-winx64");
        Path executable = allowedHome.resolve("bin/mariadbd.exe");
        Files.createDirectories(executable.getParent());
        byte[] marker = "verified MariaDB binary fixture".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(executable, marker);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(marker));

        assertTrue(PortableMariaDbManager.isVerifiedMariaDbImage(allowedHome, allowedHome, hash));
        assertFalse(PortableMariaDbManager.isVerifiedMariaDbImage(allowedHome, allowedHome, "0".repeat(64)));
        assertFalse(PortableMariaDbManager.isVerifiedMariaDbImage(allowedHome.resolveSibling("other"), allowedHome, hash));
        assertFalse(PortableMariaDbManager.isVerifiedMariaDbImage(allowedHome.resolveSibling("missing"),
                allowedHome.resolveSibling("missing"), hash));
    }

    private static String config(Path basedir, Path datadir, int port, String bindAddress) {
        return "[mysqld]\r\n"
                + "basedir=" + basedir.toAbsolutePath().normalize().toString().replace('\\', '/') + "\r\n"
                + "datadir=" + datadir.toAbsolutePath().normalize().toString().replace('\\', '/') + "\r\n"
                + "port=" + port + "\r\n"
                + "bind-address=" + bindAddress + "\r\n";
    }
}
