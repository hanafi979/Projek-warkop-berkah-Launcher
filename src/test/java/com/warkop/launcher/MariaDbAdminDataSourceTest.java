package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MariaDbAdminDataSourceTest {
    @Test
    void adminConnectionsUseExplicitBoundedConnectAndSocketTimeouts() {
        assertTrue(MariaDbAdminDataSource.JDBC_URL.contains("connectTimeout=5000"));
        assertTrue(MariaDbAdminDataSource.JDBC_URL.contains("socketTimeout=5000"));
        assertTrue(MariaDbAdminDataSource.CONNECTION_TIMEOUT_MILLIS > 0);
        assertTrue(MariaDbAdminDataSource.SOCKET_TIMEOUT_MILLIS > 0);
    }

    @Test
    void productionPortableAndDiagnosticEndpointsAreExplicitAndSeparated() {
        assertTrue(MariaDbAdminDataSource.JDBC_URL.startsWith("jdbc:mariadb://127.0.0.1:33118/"));
        assertEquals("jdbc:mariadb://127.0.0.1:33118/sistem_informasi_warkop"
                        + "?sslMode=disable&connectTimeout=5000&socketTimeout=5000",
                MariaDbEndpoints.PRODUCTION_RUNTIME_URL);
        assertEquals("jdbc:mariadb://localhost:3306/?sslMode=disable&connectTimeout=5000&socketTimeout=5000",
                MariaDbAdminDataSource.DIAGNOSTIC_ADMIN_JDBC_URL);

        char[] password = "test-only-placeholder".toCharArray();
        try (var lab = MariaDbAdminDataSource.forLabDiagnostic("127.0.0.1", 33117,
                "lab-test-user", password)) {
            assertEquals("jdbc:mariadb://127.0.0.1:33117/?sslMode=disable&connectTimeout=5000&socketTimeout=5000",
                    lab.jdbcUrl());
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
        assertThrows(IllegalArgumentException.class, () ->
                MariaDbAdminDataSource.forLabDiagnostic("localhost", 33117, "lab-test-user", new char[0]));
        assertThrows(IllegalArgumentException.class, () ->
                MariaDbAdminDataSource.forLabDiagnostic("127.0.0.1", 3306, "lab-test-user", new char[0]));
        assertThrows(IllegalArgumentException.class, () ->
                new MariaDbAdminDataSource("127.0.0.1", 33117, "test-admin", new char[0]));
    }
}
