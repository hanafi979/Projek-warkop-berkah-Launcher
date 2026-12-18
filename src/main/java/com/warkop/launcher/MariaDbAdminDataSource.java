package com.warkop.launcher;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** Short-lived server-level JDBC source for the interactive setup administrator. */
final class MariaDbAdminDataSource implements DataSource, AutoCloseable {
    static final int CONNECTION_TIMEOUT_MILLIS = 5_000;
    static final int SOCKET_TIMEOUT_MILLIS = 5_000;
    static final String JDBC_URL = MariaDbEndpoints.PRODUCTION_ADMIN_URL;
    static final String DIAGNOSTIC_ADMIN_JDBC_URL = MariaDbEndpoints.DIAGNOSTIC_ADMIN_URL;
    static final String LAB_DIAGNOSTIC_JDBC_URL = MariaDbEndpoints.LAB_ADMIN_URL;
    private final String url;
    private final String username;
    private char[] password;

    MariaDbAdminDataSource(String host, int port, String username, char[] password) {
        this(productionUrl(host, port), username, password);
    }

    private MariaDbAdminDataSource(String url, String username, char[] password) {
        this.url = url;
        this.username = java.util.Objects.requireNonNull(username);
        this.password = password == null ? new char[0] : password.clone();
    }

    static MariaDbAdminDataSource forLabDiagnostic(String host, int port, String username, char[] password) {
        String url = MariaDbEndpoints.serverUrl(host, port);
        if (!LAB_DIAGNOSTIC_JDBC_URL.equals(url)) {
            throw new IllegalArgumentException("Endpoint diagnostik MariaDB tidak diizinkan.");
        }
        return new MariaDbAdminDataSource(url, username, password);
    }

    static MariaDbAdminDataSource forProvisioningDiagnostic(String host, int port, String username, char[] password) {
        if (!MariaDbEndpoints.DIAGNOSTIC_HOST.equalsIgnoreCase(host)
                || MariaDbEndpoints.DIAGNOSTIC_PORT != port) {
            throw new IllegalArgumentException("Endpoint diagnostik MariaDB tidak diizinkan.");
        }
        return new MariaDbAdminDataSource(DIAGNOSTIC_ADMIN_JDBC_URL, username, password);
    }

    String jdbcUrl() { return url; }

    private static String productionUrl(String host, int port) {
        if (!MariaDbEndpoints.PRODUCTION_HOST.equalsIgnoreCase(host)
                || MariaDbEndpoints.PRODUCTION_PORT != port) {
            throw new IllegalArgumentException("Koneksi setup produksi hanya mendukung MariaDB portable 127.0.0.1:33118.");
        }
        return JDBC_URL;
    }

    @Override public synchronized Connection getConnection() throws SQLException {
        if (password == null) throw new SQLException("Kredensial koneksi setup sudah dibersihkan.");
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", new String(password));
        try { return DriverManager.getConnection(url, properties); }
        finally { properties.remove("password"); }
    }

    @Override public Connection getConnection(String user, String pass) throws SQLException {
        if (!username.equals(user)) throw new SQLException("Identitas koneksi setup tidak cocok.");
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", pass == null ? "" : pass);
        try { return DriverManager.getConnection(url, properties); }
        finally { properties.remove("password"); }
    }

    @Override public synchronized void close() {
        if (password != null) { Arrays.fill(password, '\0'); password = null; }
    }
    @Override public PrintWriter getLogWriter() { return null; }
    @Override public void setLogWriter(PrintWriter out) { }
    @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
    @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
    @Override public Logger getParentLogger() { return Logger.getLogger("global"); }
    @Override public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) return iface.cast(this);
        throw new SQLException("Bukan wrapper untuk tipe yang diminta.");
    }
    @Override public boolean isWrapperFor(Class<?> iface) { return iface.isInstance(this); }
}
