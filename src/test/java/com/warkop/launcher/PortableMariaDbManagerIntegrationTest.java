package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Real MariaDB lifecycle check. Opt in explicitly; all database files stay under JUnit's temp folder. */
class PortableMariaDbManagerIntegrationTest {
    @TempDir Path temporaryDirectory;

    @Test
    @EnabledIfSystemProperty(named = "warkop.portable.mariadb.integration", matches = "true")
    void initializesStartsVerifiesAndGracefullyRestartsOnlyAnIsolatedDatadir() throws Exception {
        Path home = Path.of(System.getProperty("warkop.mariadb.home",
                Path.of(System.getProperty("user.dir"), "mariadb-lab", "server",
                        PortableMariaDbManager.SERVER_DIRECTORY).toString())).toAbsolutePath().normalize();
        assertTrue(home.resolve("bin/mariadbd.exe").toFile().isFile(), "MariaDB lab binary distribution is required.");
        Path data = temporaryDirectory.resolve("data");
        Path config = temporaryDirectory.resolve("config/my.ini");
        Path log = temporaryDirectory.resolve("logs/mariadb.log");
        MemoryStore store = new MemoryStore();

        for (int run = 0; run < 2; run++) {
            PortableMariaDbManager manager = new PortableMariaDbManager(home, data, config, log,
                    PortableMariaDbManager.PRODUCTION_PORT, ignored -> { });
            char[] password = null;
            try {
                manager.start();
                assertTrue(manager.ownsLiveProcess());
                try (var administrator = new MariaDbAdministratorCredentialService(store,
                        MariaDbAdministratorCredentialService.jdbcAccess(data, PortableMariaDbManager.PRODUCTION_PORT),
                        data, PortableMariaDbManager.PRODUCTION_PORT).ensureCredential()) {
                    password = administrator.passwordCopy();
                    var properties = new java.util.Properties();
                    properties.setProperty("user", "root");
                    properties.setProperty("password", new String(password));
                    try (var connection = DriverManager.getConnection(
                            "jdbc:mariadb://127.0.0.1:33118/mysql?sslMode=disable&connectTimeout=2000",
                            properties);
                         Statement statement = connection.createStatement();
                         ResultSet row = statement.executeQuery("SELECT VERSION(), @@port, @@datadir")) {
                        assertTrue(row.next());
                        assertTrue(row.getString(1).startsWith("11.8.10"));
                        assertEquals(33118, row.getInt(2));
                        assertEquals(data.toAbsolutePath().normalize(), Path.of(row.getString(3)).toAbsolutePath().normalize());
                    } finally { properties.remove("password"); }
                }
                assertNotNull(password);
                assertThrows(SQLException.class, () -> DriverManager.getConnection(
                        "jdbc:mariadb://127.0.0.1:33118/mysql?sslMode=disable&connectTimeout=1000", "root", ""));
            } finally {
                assertTrue(manager.stop(password), "Launcher-owned MariaDB should stop gracefully.");
                if (password != null) Arrays.fill(password, '\0');
            }
            assertFalse(manager.ownsLiveProcess());
            assertTrue(data.resolve("mysql").toFile().isDirectory(), "The isolated datadir must persist between starts.");
        }
        store.clear();
    }

    private static final class MemoryStore implements CredentialStore {
        private char[] password;
        @Override public void save(String username, char[] value) { password = value.clone(); }
        @Override public Optional<? extends Credential> read() {
            if (password == null) return Optional.empty();
            return Optional.of(new Credential() {
                private char[] copy = password.clone();
                @Override public String username() { return "root"; }
                @Override public char[] passwordCopy() { return copy.clone(); }
                @Override public void close() { if (copy != null) { Arrays.fill(copy, '\0'); copy = null; } }
            });
        }
        @Override public boolean exists() { return password != null; }
        @Override public boolean delete() { clear(); return true; }
        void clear() { if (password != null) Arrays.fill(password, '\0'); password = null; }
    }
}
