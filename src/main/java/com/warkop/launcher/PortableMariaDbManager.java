package com.warkop.launcher;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Owns only the portable MariaDB process started by this Launcher instance. */
final class PortableMariaDbManager implements AutoCloseable {
    static final int PRODUCTION_PORT = 33118;
    static final String LOOPBACK = "127.0.0.1";
    static final String SERVER_DIRECTORY = "mariadb-11.8.10-winx64";
    static final String VERIFIED_PREVIOUS_DISTRIBUTION = "dist-portable-20261212-013942";
    static final String VERIFIED_MARIADBD_SHA256 = "2ad03fba13a4ff2b54bed668715cb431087b4206f5c1cd85e7b7e56f57b27582";
    private static final Set<String> CONTROLLED_CONFIG_KEYS = Set.of("basedir", "datadir", "port", "bind-address");
    private static final Duration INSTALL_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration START_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(20);

    private final Path serverHome;
    private final Path dataDirectory;
    private final Path configFile;
    private final Path logFile;
    private final int port;
    private final Consumer<String> logger;
    private Process ownedServer;

    static PortableMariaDbManager forProduction(Path appDirectory, Path localAppData, Path logFile,
                                                 Consumer<String> logger) {
        Objects.requireNonNull(appDirectory);
        Objects.requireNonNull(localAppData);
        Path userRoot = localAppData.resolve("Warkop").resolve("MariaDB");
        return new PortableMariaDbManager(appDirectory.resolve(SERVER_DIRECTORY),
                userRoot.resolve("data"), userRoot.resolve("my.ini"), logFile, PRODUCTION_PORT, logger);
    }

    PortableMariaDbManager(Path serverHome, Path dataDirectory, Path configFile, Path logFile,
                           int port, Consumer<String> logger) {
        this.serverHome = Objects.requireNonNull(serverHome).toAbsolutePath().normalize();
        this.dataDirectory = Objects.requireNonNull(dataDirectory).toAbsolutePath().normalize();
        this.configFile = Objects.requireNonNull(configFile).toAbsolutePath().normalize();
        this.logFile = Objects.requireNonNull(logFile).toAbsolutePath().normalize();
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Port MariaDB tidak valid.");
        this.port = port;
        this.logger = logger == null ? ignored -> { } : logger;
    }

    synchronized void start() throws StartException {
        if (ownedServer != null && ownedServer.isAlive()) return;
        if (ownedServer != null) {
            ownedServer = null;
        }
        Path bin = serverHome.resolve("bin");
        Path server = bin.resolve("mariadbd.exe");
        Path installer = bin.resolve("mariadb-install-db.exe");
        requireFile(server);
        requireFile(installer);
        ensurePortAvailable();
        try {
            Files.createDirectories(configFile.getParent());
            Files.createDirectories(logFile.getParent());
            createOrValidateConfig();
            if (!Files.exists(dataDirectory)) initializeDataDirectory(installer);
            else requireInitializedDataDirectory();
            ProcessBuilder builder = new ProcessBuilder(serverArguments(server, serverHome,
                    dataDirectory, port, logFile));
            builder.directory(bin.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            ownedServer = builder.start();
            logger.accept("MariaDB portable mulai; PID proses " + ownedServer.pid() + ".");
            awaitReady();
            logger.accept("MariaDB portable siap pada " + LOOPBACK + ":" + port + ".");
        } catch (StartException failure) {
            stopOwnedProcess();
            throw failure;
        } catch (Exception failure) {
            stopOwnedProcess();
            throw new StartException("MariaDB portable tidak dapat disiapkan. Periksa log MariaDB.", failure);
        }
    }

    Path dataDirectory() { return dataDirectory; }
    Path configFile() { return configFile; }
    int port() { return port; }
    synchronized boolean ownsLiveProcess() { return ownedServer != null && ownedServer.isAlive(); }

    static List<String> serverArguments(Path executable, Path serverHome, Path dataDirectory, int port, Path logFile) {
        return List.of(executable.toString(), "--no-defaults",
                "--basedir=" + pathForMariaDb(serverHome),
                "--datadir=" + pathForMariaDb(dataDirectory),
                "--port=" + port,
                "--bind-address=" + LOOPBACK,
                "--console");
    }

    private void createOrValidateConfig() throws IOException, StartException {
        String expected = "[mysqld]\r\n"
                + "basedir=" + pathForMariaDb(serverHome) + "\r\n"
                + "datadir=" + pathForMariaDb(dataDirectory) + "\r\n"
                + "port=" + port + "\r\n"
                + "bind-address=" + LOOPBACK + "\r\n";
        if (!Files.exists(configFile)) {
            Files.writeString(configFile, expected, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return;
        }
        String actual = Files.readString(configFile, StandardCharsets.UTF_8);
        validateExistingConfig(actual, serverHome, dataDirectory, port, this::isVerifiedPreviousBasedir);
    }

    static void validateExistingConfig(String config, Path currentBasedir, Path expectedDataDirectory,
                                       int expectedPort, Predicate<Path> verifiedPreviousBasedir)
            throws StartException {
        Map<String, String> values = new HashMap<>();
        boolean sectionSeen = false;
        boolean insideMysqlSection = false;
        for (String rawLine : config.split("\\R", -1)) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.startsWith("[") && line.endsWith("]")) {
                if (sectionSeen || !"[mysqld]".equalsIgnoreCase(line)) {
                    throw invalidConfig("section tidak dikenal atau berulang");
                }
                sectionSeen = true;
                insideMysqlSection = true;
                continue;
            }
            if (!insideMysqlSection) throw invalidConfig("opsi berada di luar section [mysqld]");
            int separator = line.indexOf('=');
            if (separator <= 0 || separator != line.lastIndexOf('=')) throw invalidConfig("format opsi tidak valid");
            String key = line.substring(0, separator).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(separator + 1).trim();
            if (!CONTROLLED_CONFIG_KEYS.contains(key)) throw invalidConfig("opsi tambahan tidak diizinkan: " + key);
            if (value.isEmpty() || values.putIfAbsent(key, value) != null) {
                throw invalidConfig("nilai kosong atau key duplikat: " + key);
            }
        }
        if (!sectionSeen || values.size() != CONTROLLED_CONFIG_KEYS.size()) {
            throw invalidConfig("section atau key wajib tidak lengkap");
        }

        Path configuredData;
        Path configuredBasedir;
        try {
            configuredData = Path.of(values.get("datadir").replace('\\', '/'));
            configuredBasedir = Path.of(values.get("basedir").replace('\\', '/'));
            if (!configuredData.isAbsolute() || !configuredBasedir.isAbsolute()) {
                throw invalidConfig("basedir/datadir harus berupa path absolut");
            }
            configuredData = configuredData.normalize();
            configuredBasedir = configuredBasedir.normalize();
        } catch (RuntimeException malformedPath) {
            throw invalidConfig("path basedir/datadir tidak valid");
        }
        boolean currentImage = samePath(configuredBasedir, currentBasedir);
        boolean previousImage = !currentImage && verifiedPreviousBasedir != null
                && verifiedPreviousBasedir.test(configuredBasedir);
        if (!currentImage && !previousImage) throw invalidConfig("basedir bukan image aktif atau image lama yang diverifikasi");
        if (!samePath(configuredData, expectedDataDirectory)) throw invalidConfig("datadir tidak sesuai lokasi persisten pengguna");
        if (!Integer.toString(expectedPort).equals(values.get("port"))) throw invalidConfig("port tidak sesuai");
        if (!LOOPBACK.equals(values.get("bind-address"))) throw invalidConfig("bind-address tidak terbatas ke loopback");
    }

    private boolean isVerifiedPreviousBasedir(Path candidate) {
        Path launcherDirectory = serverHome.getParent() == null ? null : serverHome.getParent().getParent();
        Path currentDistribution = launcherDirectory == null ? null : launcherDirectory.getParent();
        Path projectRoot = currentDistribution == null ? null : currentDistribution.getParent();
        if (projectRoot == null) return false;
        Path knownPrevious = projectRoot.resolve(VERIFIED_PREVIOUS_DISTRIBUTION)
                .resolve("WarkopLauncher").resolve("app").resolve(SERVER_DIRECTORY).toAbsolutePath().normalize();
        return isVerifiedMariaDbImage(candidate, knownPrevious, VERIFIED_MARIADBD_SHA256);
    }

    static boolean isVerifiedMariaDbImage(Path candidate, Path allowlistedHome, String expectedExecutableSha256) {
        if (candidate == null || allowlistedHome == null || expectedExecutableSha256 == null
                || !samePath(candidate, allowlistedHome)) return false;
        Path executable = allowlistedHome.resolve("bin").resolve("mariadbd.exe");
        try {
            return Files.isRegularFile(executable)
                    && expectedExecutableSha256.equalsIgnoreCase(sha256(executable));
        } catch (IOException | NoSuchAlgorithmException unavailable) {
            return false;
        }
    }

    private static String sha256(Path file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            try {
                int count;
                while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            } finally { java.util.Arrays.fill(buffer, (byte) 0); }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean samePath(Path first, Path second) {
        return first.toAbsolutePath().normalize().toString().replace('\\', '/')
                .equalsIgnoreCase(second.toAbsolutePath().normalize().toString().replace('\\', '/'));
    }

    private static StartException invalidConfig(String reason) {
        return new StartException("Konfigurasi MariaDB portable ditolak: " + reason
                + ". Tidak ada konfigurasi atau data yang ditimpa.");
    }

    private void initializeDataDirectory(Path installer) throws IOException, InterruptedException, StartException {
        Path parent = dataDirectory.getParent();
        if (parent == null) throw new StartException("Lokasi data MariaDB tidak valid.");
        Files.createDirectories(parent);
        if (Files.exists(dataDirectory)) {
            throw new StartException("Folder data MariaDB sudah ada. Launcher tidak akan menginisialisasi ulang data.");
        }
        logger.accept("Datadir MariaDB belum ada; melakukan inisialisasi satu kali.");
        ProcessBuilder builder = new ProcessBuilder(installer.toString(),
                "--datadir=" + pathForMariaDb(dataDirectory),
                "--port=" + port,
                "--config=" + pathForMariaDb(configFile));
        builder.directory(serverHome.resolve("bin").toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        Process initialization = builder.start();
        if (!initialization.waitFor(INSTALL_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
            initialization.destroy();
            throw new StartException("Inisialisasi MariaDB melewati batas waktu. Datadir dipertahankan untuk pemeriksaan manual.");
        }
        if (initialization.exitValue() != 0) {
            throw new StartException("Inisialisasi MariaDB gagal. Datadir tidak dihapus; periksa log dan lanjutkan secara manual.");
        }
        requireInitializedDataDirectory();
    }

    private void requireInitializedDataDirectory() throws StartException {
        if (!Files.isDirectory(dataDirectory)
                || !Files.isDirectory(dataDirectory.resolve("mysql"))
                || !Files.isRegularFile(dataDirectory.resolve("ibdata1"))) {
            throw new StartException("Datadir MariaDB sudah ada tetapi tidak lengkap. Launcher tidak akan menginisialisasi ulang atau menghapusnya.");
        }
    }

    private void awaitReady() throws InterruptedException, StartException {
        long deadline = System.nanoTime() + START_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (ownedServer == null || !ownedServer.isAlive()) {
                throw new StartException("Proses MariaDB portable berhenti saat startup. Periksa log MariaDB.");
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getByName(LOOPBACK), port), 500);
                return;
            } catch (IOException notReady) {
                Thread.sleep(300);
            }
        }
        throw new StartException("MariaDB portable tidak siap dalam 60 detik. Periksa log MariaDB.");
    }

    private void ensurePortAvailable() throws StartException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), port));
        } catch (IOException occupied) {
            throw new StartException("Port MariaDB portable " + port + " sedang digunakan. Launcher tidak menghentikan proses lain.", occupied);
        }
    }

    synchronized boolean stop(char[] administratorPassword) {
        Process process = ownedServer;
        if (process == null) return true;
        if (!process.isAlive()) {
            ownedServer = null;
            logger.accept("MariaDB portable berhenti dengan exit code " + process.exitValue() + ".");
            return true;
        }
        char[] password = administratorPassword;
        boolean clearPassword = false;
        try {
            if (password == null) {
                try {
                    var stored = WindowsCredentialStore.forMariaDbAdministrator().read();
                    if (stored.isPresent()) {
                        try (CredentialStore.Credential credential = stored.orElseThrow()) {
                            password = credential.passwordCopy();
                            clearPassword = true;
                        }
                    }
                } catch (RuntimeException credentialUnavailable) {
                    // A blank-password probe is still identity-pinned below and cannot stop another server.
                    logger.accept("Credential admin tidak dapat dibaca untuk cleanup; mencoba shutdown terverifikasi tanpa credential.");
                }
                if (password == null) {
                    password = new char[0];
                    clearPassword = true;
                }
            }
            var access = MariaDbAdministratorCredentialService.jdbcAccess(dataDirectory, port);
            try {
                access.shutdown(password);
            } catch (MariaDbAdministratorCredentialService.AuthenticationException badStoredSecret) {
                if (password.length == 0) throw badStoredSecret;
                if (clearPassword) java.util.Arrays.fill(password, '\0');
                password = new char[0];
                clearPassword = true;
                // Covers a crash after storing the new secret but before applying it to root.
                access.shutdown(password);
            }
            if (process.waitFor(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                logger.accept("MariaDB portable dihentikan secara graceful; exit code " + process.exitValue() + ".");
                ownedServer = null;
                return true;
            }
        } catch (Exception failure) {
            logger.accept("Permintaan graceful shutdown MariaDB portable gagal; proses tetap dipertahankan untuk keamanan data.");
            try {
                if (process.waitFor(1, TimeUnit.SECONDS)) {
                    logger.accept("MariaDB portable telah berhenti setelah permintaan shutdown; exit code " + process.exitValue() + ".");
                    ownedServer = null;
                    return true;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            if (clearPassword && password != null) java.util.Arrays.fill(password, '\0');
        }
        logger.accept("MariaDB portable milik Launcher masih hidup; tidak dihentikan paksa untuk menghindari kerusakan data.");
        return false;
    }

    private void stopOwnedProcess() {
        if (ownedServer != null) stop(null);
    }

    private static void requireFile(Path path) throws StartException {
        if (!Files.isRegularFile(path)) throw new StartException("Binary MariaDB portable tidak lengkap: " + path.getFileName());
    }

    private static String pathForMariaDb(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    @Override public void close() { stop(null); }

    static final class StartException extends Exception {
        StartException(String message) { super(message); }
        StartException(String message, Throwable cause) { super(message, cause); }
    }
}
