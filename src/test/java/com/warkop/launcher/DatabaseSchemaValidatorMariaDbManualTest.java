package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Opt-in, read-only live validation. Run only from the manual PowerShell diagnostic script. */
class DatabaseSchemaValidatorMariaDbManualTest {
    private static final String URL =
            "jdbc:mariadb://127.0.0.1:3306/warkop_schema_validation_20261210_01?sslMode=disable";
    private static final String DATABASE = "warkop_schema_validation_20261210_01";
    private static final String USERNAME = "wsv_20261210_app";

    @Test
    void validatesTheDedicatedMariaDbSchemaReadOnly() throws Exception {
        assumeTrue(Boolean.getBoolean("warkop.schema.validation.live"),
                "Live MariaDB check is opt-in and must be launched by diagnostics/Test-DatabaseSchemaValidator.ps1");

        String username = System.getenv("WARKOP_SCHEMA_VALIDATION_USERNAME");
        String password = System.getenv("WARKOP_SCHEMA_VALIDATION_PASSWORD");
        assertEquals(USERNAME, username, "Credential Manager username is not the approved validation user.");
        assertTrue(password != null && !password.isEmpty(), "Validation credential is unavailable in this process.");

        DataSource source = new FixedDataSource(URL, username, password);
        try (Connection connection = source.getConnection()) {
            connection.setReadOnly(true);
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT VERSION(), DATABASE()")) {
                assertTrue(rows.next(), "MariaDB preflight did not return a row.");
                String version = rows.getString(1);
                String selectedDatabase = rows.getString(2);
                assertTrue(version != null && version.startsWith("10.4.32"),
                        "Expected MariaDB 10.4.32; received version " + version);
                assertEquals(DATABASE, selectedDatabase,
                        "Connection selected a database outside the dedicated validation target.");
            }

            DatabaseSchemaValidator.InspectionResult result =
                    new DatabaseSchemaValidator().inspectDiagnostic(source, DATABASE);
            assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(),
                    "MariaDB schema metadata differs from the expected schema: " + result.issues());
            assertTrue(result.issues().isEmpty());
        } catch (SQLException error) {
            // Deliberately omit driver message and exception chain, which may contain connection details.
            fail("MariaDB validation connection/query failed (SQLState=" + safe(error.getSQLState())
                    + ", errorCode=" + error.getErrorCode() + ").");
        }
    }

    private static String safe(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9]", "?");
    }

    private static final class FixedDataSource implements DataSource {
        private final String url;
        private final String username;
        private final String password;

        private FixedDataSource(String url, String username, String password) {
            this.url = url;
            this.username = username;
            this.password = password;
        }

        @Override public Connection getConnection() throws SQLException {
            Properties properties = new Properties();
            properties.setProperty("user", username);
            properties.setProperty("password", password);
            return DriverManager.getConnection(url, properties);
        }
        @Override public Connection getConnection(String user, String pass) throws SQLException {
            if (!username.equals(user)) throw new SQLException("Unexpected database user", "28000");
            Properties properties = new Properties();
            properties.setProperty("user", user);
            properties.setProperty("password", pass);
            return DriverManager.getConnection(url, properties);
        }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return Logger.getLogger("global"); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) return iface.cast(this);
            throw new SQLException("Not a wrapper for requested type.");
        }
        @Override public boolean isWrapperFor(Class<?> iface) { return iface.isInstance(this); }
    }
}
