package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.DriverManager;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class MariaDbJdbcDriverClasspathTest {
    @Test
    void connectorIsLoadedFromReplaceableExternalJarWithoutOpeningDatabaseConnection() throws Exception {
        String jdbcUrl = "jdbc:mariadb://127.0.0.1:33118/launcher_driver_classpath_probe";
        Driver driver = DriverManager.getDriver(jdbcUrl);
        assertEquals("org.mariadb.jdbc.Driver", driver.getClass().getName());
        assertTrue(driver.acceptsURL(jdbcUrl));
        URI codeSource = driver.getClass().getProtectionDomain().getCodeSource().getLocation().toURI();
        Path driverJar = Path.of(codeSource).toAbsolutePath().normalize();
        assertEquals(MariaDbConnectorDistribution.JAR_NAME, driverJar.getFileName().toString());
        Properties artifact = new Properties();
        try (InputStream input = driver.getClass().getClassLoader().getResourceAsStream(
                "META-INF/maven/org.mariadb.jdbc/mariadb-java-client/pom.properties")) {
            assertNotNull(input, "Connector/J Maven metadata must be present in the external JAR.");
            artifact.load(input);
        }
        assertEquals("3.5.11", artifact.getProperty("version"));
    }

    @Test
    void apiLoaderPathUsesTheSameExternalJarUnderAppDirectory() {
        Path appDirectory = Path.of("D:\\portable\\WarkopLauncher\\app");
        assertEquals("-Dloader.path=D:\\portable\\WarkopLauncher\\app\\mariadb-java-client-3.5.11.jar",
                MariaDbConnectorDistribution.loaderPathOption(appDirectory));
    }
}
