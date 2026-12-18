package com.warkop.launcher;

/** Explicit JDBC endpoints. Portable production and diagnostics remain isolated. */
final class MariaDbEndpoints {
    static final String PRODUCTION_HOST = "127.0.0.1";
    static final int PRODUCTION_PORT = 33118;
    static final String DIAGNOSTIC_HOST = "localhost";
    static final int DIAGNOSTIC_PORT = 3306;
    static final String LAB_DATABASE = "warkop_mariadb_lab_validation_20261211";
    static final String LAB_HOST = "127.0.0.1";
    static final int LAB_PORT = 33117;

    static final String PRODUCTION_ADMIN_URL = serverUrl(PRODUCTION_HOST, PRODUCTION_PORT);
    static final String DIAGNOSTIC_ADMIN_URL = diagnosticServerUrl();
    static final String LAB_ADMIN_URL = serverUrl(LAB_HOST, LAB_PORT);
    static final String PRODUCTION_RUNTIME_URL = databaseUrl(PRODUCTION_HOST, PRODUCTION_PORT,
            DatabaseSchemaValidator.TARGET_DATABASE);
    static final String LAB_RUNTIME_URL = databaseUrl(LAB_HOST, LAB_PORT, LAB_DATABASE);

    private MariaDbEndpoints() { }

    static String serverUrl(String host, int port) {
        if (PRODUCTION_HOST.equalsIgnoreCase(host) && PRODUCTION_PORT == port) {
            return "jdbc:mariadb://127.0.0.1:33118/?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
        }
        if (LAB_HOST.equals(host) && LAB_PORT == port) {
            return "jdbc:mariadb://127.0.0.1:33117/?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
        }
        throw new IllegalArgumentException("Endpoint MariaDB tidak diizinkan.");
    }

    static String diagnosticServerUrl() {
        return "jdbc:mariadb://localhost:3306/?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
    }

    static String runtimeUrl(String databaseName, String host, int port) {
        if (DatabaseSchemaValidator.TARGET_DATABASE.equals(databaseName)
                && PRODUCTION_HOST.equalsIgnoreCase(host) && PRODUCTION_PORT == port) {
            return PRODUCTION_RUNTIME_URL;
        }
        if (LAB_DATABASE.equals(databaseName) && LAB_HOST.equals(host) && LAB_PORT == port) {
            return LAB_RUNTIME_URL;
        }
        if ((DatabaseSchemaValidator.DIAGNOSTIC_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE.equals(databaseName)
                || DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02.equals(databaseName))
                && DIAGNOSTIC_HOST.equalsIgnoreCase(host) && DIAGNOSTIC_PORT == port) {
            return databaseUrl(DIAGNOSTIC_HOST, DIAGNOSTIC_PORT, databaseName);
        }
        throw new IllegalArgumentException("Endpoint runtime MariaDB tidak diizinkan.");
    }

    private static String databaseUrl(String host, int port, String databaseName) {
        return "jdbc:mariadb://" + host + ":" + port + "/" + databaseName
                + "?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
    }
}
