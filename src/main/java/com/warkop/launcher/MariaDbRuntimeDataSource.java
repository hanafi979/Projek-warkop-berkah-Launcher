package com.warkop.launcher;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;

/** Read-only preflight connection using only the dedicated runtime account. */
final class MariaDbRuntimeDataSource implements DataSource, AutoCloseable {
    static final String JDBC_URL = MariaDbEndpoints.PRODUCTION_RUNTIME_URL;
    private final String username;
    private char[] password;

    MariaDbRuntimeDataSource(String username, char[] password) {
        if (username == null || username.isBlank() || password == null || password.length == 0) {
            throw new IllegalArgumentException("Credential runtime database tidak lengkap.");
        }
        this.username = username;
        this.password = password.clone();
    }

    @Override public synchronized Connection getConnection() throws SQLException {
        if (password == null) throw new SQLException("Credential runtime sudah dibersihkan.");
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", new String(password));
        try {
            Connection connection = DriverManager.getConnection(JDBC_URL, properties);
            connection.setReadOnly(true);
            return connection;
        } finally { properties.remove("password"); }
    }

    @Override public Connection getConnection(String user, String pass) throws SQLException {
        if (!username.equals(user)) throw new SQLException("Identitas runtime tidak cocok.");
        Properties properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", pass == null ? "" : pass);
        try {
            Connection connection = DriverManager.getConnection(JDBC_URL, properties);
            connection.setReadOnly(true);
            return connection;
        } finally { properties.remove("password"); }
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
