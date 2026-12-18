package com.warkop.launcher;

import javax.swing.SwingUtilities;

/** Manual GUI-only smoke-test entry point; every operation is simulated and uses no database. */
public final class FirstRunWizardDiagnostic {
    private FirstRunWizardDiagnostic() { }

    public static void main(String[] args) {
        FirstRunWizard.DiagnosticScenario scenario = FirstRunWizard.DiagnosticScenario.FLOW;
        if (args.length > 0) {
            try { scenario = FirstRunWizard.DiagnosticScenario.valueOf(args[0]); }
            catch (IllegalArgumentException invalid) {
                System.err.println("Mode diagnostik: FLOW, CONNECTION_FAILURE, SETUP_FAILURE, atau SLOW_SETUP.");
                return;
            }
        }
        FirstRunWizard.DiagnosticScenario selected = scenario;
        SwingUtilities.invokeLater(() -> FirstRunWizard.showDiagnosticWizard(null, selected));
    }
}
