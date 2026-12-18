package com.warkop.launcher;

import java.nio.file.Path;

/** Shared external Connector/J location used by the Launcher and the API process. */
public final class MariaDbConnectorDistribution {
    public static final String JAR_NAME = "mariadb-java-client-3.5.11.jar";

    private MariaDbConnectorDistribution() { }

    public static Path jarIn(Path appDirectory) {
        return appDirectory.toAbsolutePath().normalize().resolve(JAR_NAME);
    }

    public static String loaderPathOption(Path appDirectory) {
        return "-Dloader.path=" + jarIn(appDirectory);
    }
}
