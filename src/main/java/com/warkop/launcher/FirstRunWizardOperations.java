package com.warkop.launcher;

import java.util.List;
import java.util.function.Consumer;

/** Injectable boundary between wizard UI and database setup work. */
interface FirstRunWizardOperations {
    ProvisioningJournal.State journalState() throws Exception;

    DatabaseSchemaValidator.InspectionResult testConnection(String host, int port, String username,
                                                             char[] password) throws Exception;

    DatabaseProvisioningService.Result setup(String host, int port, String username, char[] administratorPassword,
            char[] runtimePassword, List<InitialEmployeeAccount> accounts,
            Consumer<String> phaseLogger) throws Exception;
}
