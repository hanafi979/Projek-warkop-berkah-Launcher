package com.warkop.launcher;

import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

/** Starts the local Warkop API, waits for readiness, then launches Desktop. */
public final class WarkopLauncher {
    private static final Object LOG_LOCK = new Object();
    private static Path logDirectory;
    private static Path launcherLog;
    private static Path apiLog;
    private static Path desktopLog;
    private static Path mariaDbLog;
    private static final String EXPECTED_DATASOURCE =
            "jdbc:mariadb://localhost:3306/sistem_informasi_warkop?sslMode=disable";
    private static final String PORTABLE_DATASOURCE = MariaDbEndpoints.PRODUCTION_RUNTIME_URL;
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration HEALTH_REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final int DB_CONNECT_TIMEOUT_MILLIS = 1_500;
    private static volatile Process launchedBackend;
    private static volatile PortableMariaDbManager launchedMariaDb;
    private static volatile char[] launchedMariaDbAdminPassword;
    private static final Object PROCESS_LOCK = new Object();
    private static final List<SensitiveLogRedactor.Registration> ACTIVE_REDACTIONS = new ArrayList<>();

    private WarkopLauncher() { }

    public static void main(String[] args) {
        initializeLogs();
        logInfo("Launcher mulai.");
        if (args.length == 1 && "--verify-package".equals(args[0])) {
            try {
                logInfo("Mode verifikasi paket dimulai.");
                verifyDistribution();
                logInfo("Verifikasi paket berhasil.");
                System.out.println("Paket Warkop Launcher valid. Pemeriksaan selesai tanpa menjalankan API, Desktop, atau database.");
                return;
            } catch (LaunchFailure failure) {
                logException("Verifikasi paket gagal.", failure);
                showMessage(failure.getMessage());
                clearSensitiveRedactions();
                System.exit(1);
            }
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopBackend();
            stopPortableMariaDb();
        }, "warkop-process-cleanup"));
        try {
            run();
        } catch (LaunchFailure failure) {
            logException("Startup gagal: " + failure.getMessage(), failure);
            showMessage(failure.getMessage());
            clearSensitiveRedactions();
            System.exit(1);
        } catch (Exception unexpected) {
            logException("Startup gagal karena exception tak terduga.", unexpected);
            showMessage("Launcher tidak dapat menyiapkan aplikasi. Pastikan paket aplikasi lengkap, lalu coba lagi.");
            clearSensitiveRedactions();
            System.exit(1);
        } finally {
            stopBackend();
            stopPortableMariaDb();
            clearSensitiveRedactions();
        }
    }

    private static void verifyDistribution() throws LaunchFailure {
        logInfo("Memverifikasi file paket, runtime, manifest, dan konfigurasi backend.");
        Path appDirectory = applicationDirectory();
        Path backendJar = appDirectory.resolve("SistemInformasiWarkopAPI.jar");
        Path desktopJar = appDirectory.resolve("SistemInformasiWarkopDesktop.jar");
        Path connectorJar = MariaDbConnectorDistribution.jarIn(appDirectory);
        Path mariaDbBin = appDirectory.resolve(PortableMariaDbManager.SERVER_DIRECTORY).resolve("bin");
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        requireFile(backendJar, "JAR backend tidak ditemukan dalam paket.");
        requireFile(desktopJar, "JAR Desktop tidak ditemukan dalam paket.");
        requireFile(connectorJar, "MariaDB Connector/J eksternal tidak ditemukan dalam paket.");
        requireFile(javaExecutable, "Runtime Java 21 tidak ditemukan dalam paket.");
        requireFile(mariaDbBin.resolve("mariadbd.exe"), "Binary server MariaDB portable tidak ditemukan dalam paket.");
        requireFile(mariaDbBin.resolve("mariadb-install-db.exe"), "Binary inisialisasi MariaDB portable tidak ditemukan dalam paket.");
        requireFile(mariaDbBin.resolve("mariadb-admin.exe"), "Binary administrasi MariaDB portable tidak ditemukan dalam paket.");
        verifyMariaDbDriver(connectorJar);
        verifyMainDatabase(backendJar);
        verifyMainClass(backendJar, "Main-Class", "org.springframework.boot.loader.launch.PropertiesLauncher");
        verifyMainClass(backendJar, "Start-Class", "com.warkop.api.SistemInformasiWarkopApiApplication");
        verifyMainClass(desktopJar, "Main-Class", "com.warkop.desktop.SistemInformasiWarkopDesktop");
        try (JarFile desktop = new JarFile(desktopJar.toFile())) {
            if (desktop.getJarEntry("com/sun/jna/Native.class") == null) {
                throw new LaunchFailure("Dependency JNA tidak ditemukan dalam JAR Desktop.");
            }
        } catch (LaunchFailure failure) {
            throw failure;
        } catch (IOException error) {
            throw new LaunchFailure("JAR Desktop tidak dapat diperiksa.", error);
        }
    }

    private static void verifyMariaDbDriver(Path expectedJar) throws LaunchFailure {
        String probeUrl = "jdbc:mariadb://127.0.0.1:33118/launcher_driver_classpath_probe";
        try {
            java.sql.Driver driver = java.sql.DriverManager.getDriver(probeUrl);
            if (!"org.mariadb.jdbc.Driver".equals(driver.getClass().getName())) {
                throw new LaunchFailure("Driver JDBC MariaDB tidak sesuai dengan paket Launcher.");
            }
            URI source = driver.getClass().getProtectionDomain().getCodeSource().getLocation().toURI();
            Path actualJar = Path.of(source).toRealPath();
            Path packagedJar = expectedJar.toRealPath();
            if (!actualJar.equals(packagedJar)) {
                throw new LaunchFailure("Driver JDBC Launcher tidak dimuat dari JAR eksternal yang disediakan.");
            }
        } catch (LaunchFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw new LaunchFailure("Driver JDBC MariaDB eksternal tidak tersedia pada runtime Launcher.", failure);
        }
    }
    private static void verifyMainClass(Path jarPath, String attribute, String expected) throws LaunchFailure {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            String actual = jar.getManifest() == null ? null : jar.getManifest().getMainAttributes().getValue(attribute);
            if (!expected.equals(actual)) {
                throw new LaunchFailure("Main class pada salah satu JAR tidak sesuai paket Warkop.");
            }
        } catch (LaunchFailure failure) {
            throw failure;
        } catch (IOException error) {
            throw new LaunchFailure("Manifest salah satu JAR tidak dapat diperiksa.", error);
        }
    }
    private static void run() throws Exception {
        logInfo("Tahap verifikasi paket dimulai.");
        verifyDistribution();
        Path appDirectory = applicationDirectory();
        Path backendJar = appDirectory.resolve("SistemInformasiWarkopAPI.jar");
        Path desktopJar = appDirectory.resolve("SistemInformasiWarkopDesktop.jar");
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        requireFile(backendJar, "File backend API tidak ditemukan dalam paket launcher.");
        requireFile(desktopJar, "File aplikasi Desktop tidak ditemukan dalam paket launcher.");
        requireFile(javaExecutable, "Runtime Java pada paket launcher tidak lengkap.");
        verifyMainDatabase(backendJar);
        logInfo("Verifikasi paket dan target database utama berhasil.");
        logInfo("Memeriksa ketersediaan port 8080.");
        ensureApiPortAvailable();
        logInfo("Port 8080 tersedia.");

        logInfo("Memeriksa dan menyiapkan MariaDB portable pada 127.0.0.1:33118.");
        Path localAppData = localAppDataDirectory();
        PortableMariaDbManager mariaDb = PortableMariaDbManager.forProduction(appDirectory,
                localAppData, mariaDbLog, WarkopLauncher::logInfo);
        try {
            mariaDb.start();
        } catch (PortableMariaDbManager.StartException failure) {
            throw new LaunchFailure(failure.getMessage(), failure);
        }
        launchedMariaDb = mariaDb;

        logInfo("Memastikan credential administrator MariaDB portable tersedia dan servernya terverifikasi.");
        try (MariaDbAdministratorCredentialService.AdminCredential credential =
                     MariaDbAdministratorCredentialService.forProduction(mariaDb.dataDirectory()).ensureCredential()) {
            launchedMariaDbAdminPassword = credential.passwordCopy();
            registerSensitive(launchedMariaDbAdminPassword);
        } catch (Exception failure) {
            throw new LaunchFailure("Credential administrator MariaDB portable tidak dapat dipastikan. Server data dipertahankan dan startup dihentikan.", failure);
        }

        logInfo("Memeriksa credential runtime dan skema database secara read-only.");
        DatabaseStartupCoordinator coordinator = new DatabaseStartupCoordinator();
        try {
            coordinator.start(new DatabaseStartupCoordinator.Operations() {
                @Override public ProvisioningJournal.State journalState() {
                    return FileProvisioningJournal.forCurrentUser().read();
                }
                @Override public boolean runtimeCredentialAvailable() throws Exception {
                    return hasRuntimeCredential();
                }
                @Override public DatabaseSchemaValidator.InspectionResult inspectUsingRuntimeCredential() throws Exception {
                    return inspectRuntimeDatabase();
                }
                @Override public FirstRunWizard.Outcome showWizard() throws Exception {
                    logInfo("Memerlukan setup awal atau pemulihan jurnal setup; menampilkan wizard.");
                    return FirstRunWizard.showWizardAndWait(null);
                }
                @Override public void continueStartup() throws Exception {
                    startApplications(appDirectory, backendJar, desktopJar, javaExecutable);
                }
            });
        } catch (DatabaseStartupCoordinator.StartupException failure) {
            throw new LaunchFailure(failure.getMessage(), failure);
        }
    }

    private static DatabaseProvisioningService.CredentialVault runtimeCredentialVault() {
        return new DatabaseProvisioningService.WindowsCredentialVault(WindowsCredentialStore.forProduction());
    }

    private static boolean hasRuntimeCredential() throws LaunchFailure {
        try (var credential = runtimeCredentialVault().read().orElse(null)) {
            return credential != null;
        } catch (RuntimeException failure) {
            throw new LaunchFailure("Credential runtime Windows tidak dapat diperiksa. Startup dihentikan.", failure);
        }
    }

    private static DatabaseSchemaValidator.InspectionResult inspectRuntimeDatabase() throws LaunchFailure {
        try (DatabaseProvisioningService.StoredCredential credential = runtimeCredentialVault().read()
                .orElseThrow(() -> new IllegalStateException("Credential runtime tidak ditemukan."))) {
            char[] password = credential.passwordCopy();
            registerSensitive(password);
            try (MariaDbRuntimeDataSource dataSource = new MariaDbRuntimeDataSource(credential.username(), password)) {
                return new DatabaseSchemaValidator().inspect(dataSource);
            } catch (DatabaseSchemaValidator.InspectionException failure) {
                throw new LaunchFailure("Database tidak dapat divalidasi menggunakan credential runtime. Startup dihentikan.", failure);
            } finally {
                java.util.Arrays.fill(password, '\0');
            }
        } catch (LaunchFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw new LaunchFailure("Pemeriksaan database menggunakan credential runtime gagal. Startup dihentikan.", failure);
        }
    }

    private static void startApplications(Path appDirectory, Path backendJar, Path desktopJar,
                                          Path javaExecutable) throws Exception {
        try (DatabaseProvisioningService.StoredCredential credential = runtimeCredentialVault().read()
                .orElseThrow(() -> new LaunchFailure("Credential runtime database tidak tersedia."))) {
            char[] runtimePassword = credential.passwordCopy();
            String runtimePasswordForProcess = new String(runtimePassword);
            byte[] secretBytes = new byte[32];
            new SecureRandom().nextBytes(secretBytes);
            String jwtSecret = Base64.getEncoder().encodeToString(secretBytes);
            java.util.Arrays.fill(secretBytes, (byte) 0);
            registerSensitive(runtimePassword);
            char[] jwtSecretChars = jwtSecret.toCharArray();
            registerSensitive(jwtSecretChars);
            java.util.Arrays.fill(jwtSecretChars, '\0');
            try {
                Path temporaryDirectory = userTemporaryDirectory();
                logInfo("Database valid dan credential runtime tersedia. Menyiapkan API.");
                ProcessBuilder backendBuilder = new ProcessBuilder(javaExecutable.toString(),
                        "-Djava.io.tmpdir=" + temporaryDirectory,
                        MariaDbConnectorDistribution.loaderPathOption(appDirectory),
                        "-jar", backendJar.toString());
                backendBuilder.directory(appDirectory.toFile());
                logInfo("Membuat proses API. Output diarahkan ke " + apiLog + " (rahasia disaring).");
                var backendEnvironment = backendBuilder.environment();
                clearSpringOverrides(backendEnvironment);
                backendEnvironment.put("JWT_SECRET_BASE64", jwtSecret);
                backendEnvironment.put("SPRING_DATASOURCE_URL", PORTABLE_DATASOURCE);
                backendEnvironment.put("SPRING_DATASOURCE_USERNAME", credential.username());
                backendEnvironment.put("SPRING_DATASOURCE_PASSWORD", runtimePasswordForProcess);
                backendEnvironment.put("SPRING_JPA_HIBERNATE_DDL_AUTO", "none");
                backendEnvironment.put("SPRING_SQL_INIT_MODE", "never");

                Process backend;
                try {
                    backend = backendBuilder.start();
                } catch (IOException startFailure) {
                    throw new LaunchFailure("Backend API gagal dijalankan. Periksa paket aplikasi dan MariaDB.", startFailure);
                } finally {
                    backendEnvironment.remove("SPRING_DATASOURCE_PASSWORD");
                    backendEnvironment.remove("JWT_SECRET_BASE64");
                }
                launchedBackend = backend;
                startProcessLoggers(backend, apiLog, "API", jwtSecret, runtimePasswordForProcess);
                logInfo("API mulai dijalankan; PID proses " + backend.pid() + ".");
                boolean apiReady = awaitApiReady(backend);
                logInfo("Hasil health check API: " + (apiReady
                        ? "HTTP 200 dan status UP." : "belum siap; proses hidup=" + backend.isAlive() + "."));
                DatabaseStartupCoordinator.afterHealthCheck(apiReady, () ->
                        launchDesktop(appDirectory, desktopJar, javaExecutable, temporaryDirectory, jwtSecret));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new LaunchFailure("Launcher dihentikan sebelum proses aplikasi selesai.", interrupted);
            } catch (DatabaseStartupCoordinator.StartupException failure) {
                throw new LaunchFailure("Backend API tidak siap dalam 90 detik. Desktop tidak dijalankan. Periksa log API di "
                        + apiLog + ".", failure);
            } finally {
                stopBackend();
                java.util.Arrays.fill(runtimePassword, '\0');
                logInfo("Tahap launcher selesai.");
            }
        }
    }

    private static void launchDesktop(Path appDirectory, Path desktopJar, Path javaExecutable,
                                      Path temporaryDirectory, String jwtSecret) throws Exception {
        ProcessBuilder desktopBuilder = new ProcessBuilder(javaExecutable.toString(),
                "-Djava.io.tmpdir=" + temporaryDirectory,
                "-jar", desktopJar.toString());
        desktopBuilder.directory(appDirectory.toFile());
        logInfo("Desktop mulai dijalankan. Output diarahkan ke " + desktopLog + " (rahasia disaring).");
        Process desktop;
        try {
            desktop = desktopBuilder.start();
        } catch (IOException startFailure) {
            throw new LaunchFailure("Aplikasi Desktop gagal dibuka. Periksa paket distribusi launcher.", startFailure);
        }
        startProcessLoggers(desktop, desktopLog, "Desktop", jwtSecret);
        int desktopExit = desktop.waitFor();
        logInfo("Desktop ditutup dengan exit code " + desktopExit + ".");
        if (desktopExit != 0) showMessage("Aplikasi Desktop berhenti dengan kendala. Backend akan dihentikan dengan aman.");
    }

    private static Path applicationDirectory() throws LaunchFailure {
        try {
            URI location = WarkopLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path codeLocation = Path.of(location).toAbsolutePath().normalize();
            Path directory = Files.isDirectory(codeLocation) ? codeLocation : codeLocation.getParent();
            if (directory == null) throw new IOException("App directory unavailable");
            return directory;
        } catch (Exception error) {
            throw new LaunchFailure("Folder paket launcher tidak dapat ditemukan.", error);
        }
    }

    private static void requireFile(Path file, String message) throws LaunchFailure {
        if (!Files.isRegularFile(file)) throw new LaunchFailure(message);
    }

    private static void verifyMainDatabase(Path backendJar) throws LaunchFailure {
        try (JarFile jar = new JarFile(backendJar.toFile())) {
            JarEntry entry = jar.getJarEntry("BOOT-INF/classes/application.properties");
            if (entry == null) throw new LaunchFailure("Konfigurasi backend tidak ditemukan dalam paket.");
            Properties properties = new Properties();
            try (InputStream stream = jar.getInputStream(entry)) {
                properties.load(stream);
            }
            String datasource = properties.getProperty("spring.datasource.url", "").trim();
            if (!EXPECTED_DATASOURCE.equals(datasource)) {
                throw new LaunchFailure("Paket backend tidak menunjuk ke database utama Warkop. Aplikasi dihentikan demi keamanan.");
            }
        } catch (LaunchFailure failure) {
            throw failure;
        } catch (IOException error) {
            throw new LaunchFailure("Konfigurasi database dalam paket backend tidak dapat diperiksa.", error);
        }
    }

    private static void ensureApiPortAvailable() throws LaunchFailure {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8080));
        } catch (IOException occupied) {
            throw new LaunchFailure("Port 8080 sedang digunakan aplikasi lain. Tutup layanan pada port tersebut, lalu coba lagi.", occupied);
        }
    }

    private static Path userTemporaryDirectory() throws LaunchFailure {
        String localAppData = System.getenv("LOCALAPPDATA");
        Path userDataRoot = localAppData == null || localAppData.isBlank()
                ? Path.of(System.getProperty("user.home"), "AppData", "Local")
                : Path.of(localAppData);
        Path temporaryDirectory = userDataRoot.resolve("Warkop").resolve("WarkopLauncher").resolve("temp");
        try {
            Files.createDirectories(temporaryDirectory);
            return temporaryDirectory;
        } catch (IOException error) {
            throw new LaunchFailure("Folder sementara pengguna tidak dapat disiapkan. Periksa ruang penyimpanan dan hak akses akun Windows.", error);
        }
    }

    private static void clearSpringOverrides(java.util.Map<String, String> environment) {
        List<String> remove = new ArrayList<>();
        for (String name : environment.keySet()) {
            String upper = name.toUpperCase(Locale.ROOT);
            if (upper.startsWith("SPRING_")
                    || upper.equals("JAVA_TOOL_OPTIONS")
                    || upper.equals("JDK_JAVA_OPTIONS")
                    || upper.equals("_JAVA_OPTIONS")) {
                remove.add(name);
            }
        }
        remove.forEach(environment::remove);
    }

    private static boolean awaitApiReady(Process backend) throws InterruptedException {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8080/api/health"))
                .timeout(HEALTH_REQUEST_TIMEOUT).GET().build();
        long deadline = System.nanoTime() + HEALTH_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!backend.isAlive()) return false;
            try {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body() != null
                        && response.body().matches("(?s).*\"status\"\\s*:\\s*\"UP\".*")) {
                    return true;
                }
            } catch (IOException ignored) {
                // Startup is still in progress; retry only the read-only health GET.
            }
            Thread.sleep(750);
        }
        return false;
    }

    private static void stopBackend() {
        synchronized (PROCESS_LOCK) {
            Process backend = launchedBackend;
            launchedBackend = null;
            if (backend == null) return;
            if (!backend.isAlive()) {
                logInfo("API berhenti dengan exit code " + backend.exitValue() + ".");
                return;
            }
            logInfo("Menghentikan proses API PID " + backend.pid() + ".");
            backend.destroy();
            try {
                if (!backend.waitFor(5, TimeUnit.SECONDS)) {
                    backend.destroyForcibly();
                    backend.waitFor(3, TimeUnit.SECONDS);
                }
                if (backend.isAlive()) {
                    logInfo("API masih hidup setelah permintaan penghentian; PID " + backend.pid() + ".");
                } else {
                    logInfo("API dihentikan dengan exit code " + backend.exitValue() + ".");
                }
            } catch (InterruptedException interrupted) {
                backend.destroyForcibly();
                logException("Menunggu API berhenti terinterupsi; proses dihentikan paksa.", interrupted);
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void stopPortableMariaDb() {
        synchronized (PROCESS_LOCK) {
            PortableMariaDbManager mariaDb = launchedMariaDb;
            if (mariaDb == null) return;
            if (mariaDb.stop(launchedMariaDbAdminPassword)) {
                launchedMariaDb = null;
                clearMariaDbAdminPassword();
                logInfo("MariaDB portable milik Launcher telah dihentikan.");
            } else {
                logInfo("MariaDB portable belum berhenti; tidak ada proses lain yang dihentikan.");
            }
        }
    }

    private static void clearMariaDbAdminPassword() {
        char[] password = launchedMariaDbAdminPassword;
        launchedMariaDbAdminPassword = null;
        if (password != null) java.util.Arrays.fill(password, '\0');
    }

    private static void showMessage(String message) {
        String safeMessage = SensitiveLogRedactor.redact(message);
        logInfo("Menampilkan pesan startup kepada pengguna: " + safeMessage);
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("Warkop Launcher: " + safeMessage);
            return;
        }
        try {
            SwingUtilities.invokeAndWait(() -> JOptionPane.showMessageDialog(null, safeMessage,
                    "Sistem Informasi Warkop", JOptionPane.ERROR_MESSAGE));
        } catch (Exception unavailableUi) {
            logException("Dialog error tidak dapat ditampilkan.", unavailableUi);
            System.err.println("Warkop Launcher: " + safeMessage);
        }
    }

    private static void initializeLogs() {
        String localAppData = System.getenv("LOCALAPPDATA");
        Path root = localAppData == null || localAppData.isBlank()
                ? Path.of(System.getProperty("user.home"), "AppData", "Local")
                : Path.of(localAppData);
        logDirectory = root.resolve("Warkop").resolve("logs");
        launcherLog = logDirectory.resolve("launcher.log");
        apiLog = logDirectory.resolve("api.log");
        desktopLog = logDirectory.resolve("desktop.log");
        mariaDbLog = logDirectory.resolve("mariadb.log");
        try {
            Files.createDirectories(logDirectory);
        } catch (IOException error) {
            System.err.println("Warkop Launcher: folder log tidak dapat dibuat di " + logDirectory);
            System.err.print(SensitiveLogRedactor.redact(stackTrace(error)));
        }
    }

    private static Path localAppDataDirectory() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) return Path.of(localAppData).toAbsolutePath().normalize();
        return Path.of(System.getProperty("user.home"), "AppData", "Local").toAbsolutePath().normalize();
    }

    private static void logInfo(String message) { appendLog("INFO", message, null); }

    private static void logException(String message, Throwable error) { appendLog("ERROR", message, error); }

    private static void appendLog(String level, String message, Throwable error) {
        Path destination = launcherLog;
        if (destination == null) return;
        synchronized (LOG_LOCK) {
            try (BufferedWriter writer = Files.newBufferedWriter(destination, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                writer.write(java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault())
                        + " [" + level + "] " + redact(message, new String[0]));
                writer.newLine();
                if (error != null) {
                    java.io.StringWriter trace = new java.io.StringWriter();
                    error.printStackTrace(new java.io.PrintWriter(trace));
                    writer.write(redact(trace.toString(), new String[0]));
                    if (!trace.toString().endsWith(System.lineSeparator())) writer.newLine();
                }
            } catch (IOException writeFailure) {
                System.err.println("Warkop Launcher: gagal menulis log ke " + destination);
                System.err.print(SensitiveLogRedactor.redact(stackTrace(writeFailure)));
            }
        }
    }

    private static void startProcessLoggers(Process process, Path file, String label, String... secrets) {
        startProcessLogger(process.getInputStream(), file, label + " stdout", secrets);
        startProcessLogger(process.getErrorStream(), file, label + " stderr", secrets);
    }

    private static void startProcessLogger(java.io.InputStream stream, Path file, String label, String... secrets) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) appendProcessLog(file, label, redact(line, secrets));
            } catch (IOException error) {
                logException("Gagal membaca stream " + label + ".", error);
            }
        }, "warkop-log-" + label.replace(' ', '-'));
        thread.setDaemon(true);
        thread.start();
    }

    private static void appendProcessLog(Path file, String label, String line) {
        synchronized (LOG_LOCK) {
            try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                writer.write(java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault())
                        + " [" + label + "] " + line);
                writer.newLine();
            } catch (IOException error) {
                logException("Gagal menulis log proses " + label + " ke " + file + ".", error);
            }
        }
    }

    private static String redact(String value, String... secrets) {
        String sanitized = value;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isEmpty()) sanitized = sanitized.replace(secret, "[REDACTED]");
            }
        }
        sanitized = sanitized.replaceAll("(?i)(password|passwd|pwd|secret|token|credential)(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;]+)", "$1$2[REDACTED]");
        sanitized = sanitized.replaceAll("(?i)(jdbc:[^\\s?]+\\?[^\\s]*?(?:password|passwd)=)([^&\\s]+)", "$1[REDACTED]");
        return SensitiveLogRedactor.redact(sanitized);
    }

    private static String stackTrace(Throwable error) {
        java.io.StringWriter trace = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(trace));
        return trace.toString();
    }

    private static void registerSensitive(char[] secret) {
        synchronized (ACTIVE_REDACTIONS) { ACTIVE_REDACTIONS.add(SensitiveLogRedactor.register(secret)); }
    }

    private static void clearSensitiveRedactions() {
        synchronized (ACTIVE_REDACTIONS) {
            ACTIVE_REDACTIONS.forEach(SensitiveLogRedactor.Registration::close);
            ACTIVE_REDACTIONS.clear();
        }
    }

    private static final class LaunchFailure extends Exception {
        private LaunchFailure(String message) { super(message); }
        private LaunchFailure(String message, Throwable cause) { super(message, cause); }
    }
}


