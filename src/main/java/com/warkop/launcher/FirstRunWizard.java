package com.warkop.launcher;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutionException;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/** First-run setup wizard used by the launcher for initial provisioning and safe recovery. */
public final class FirstRunWizard extends JDialog {
    private static final Color GREEN = new Color(0x26, 0x3B, 0x32);
    private static final Color CREAM = new Color(0xF5, 0xF1, 0xE8);
    private static final Color COFFEE = new Color(0xB8, 0x79, 0x4B);
    public enum DiagnosticScenario { FLOW, CONNECTION_FAILURE, SETUP_FAILURE, SLOW_SETUP }
    enum Outcome { CANCELLED, SETUP_COMPLETED, EXISTING_DATABASE_VALID }
    private final FirstRunWizardOperations operations;
    private final boolean diagnosticMode;
    private final FirstRunWizardNavigation navigation = new FirstRunWizardNavigation();
    private final CardLayout cards = new CardLayout();
    private final JPanel cardPanel = new JPanel(cards);
    private final EnumMap<FirstRunWizardNavigation.Page, JPanel> pagePanels =
            new EnumMap<>(FirstRunWizardNavigation.Page.class);
    private int formRow;
    private final JLabel pageTitle = new JLabel();
    private final JLabel connectionStatus = new JLabel("Belum diuji.");
    private final JLabel confirmWarning = body("Perhatian: setup akan membuat database baru sistem_informasi_warkop dan tujuh tabel. Tidak ada password yang ditampilkan pada ringkasan.");
    private final JButton backButton = button("Kembali", false);
    private final JButton nextButton = button("Lanjut", true);
    private final JButton startButton = button("Mulai Setup", true);
    private final JButton testConnectionButton = button("Tes Koneksi", false);
    private final JButton finishButton = button("Lanjutkan ke Aplikasi", true);
    private final JTextField hostField = new JTextField(MariaDbEndpoints.PRODUCTION_HOST, 18);
    private final JTextField portField = new JTextField(Integer.toString(MariaDbEndpoints.PRODUCTION_PORT), 8);
    private final JTextField adminUsernameField = new JTextField("root", 18);
    private final JTextField adminNameField = new JTextField(22);
    private final JTextField adminAccountUsernameField = new JTextField(22);
    private final JPasswordField adminAccountPasswordField = new JPasswordField(22);
    private final JPasswordField adminConfirmationField = new JPasswordField(22);
    private final JTextField cashierNameField = new JTextField(22);
    private final JTextField cashierUsernameField = new JTextField(22);
    private final JPasswordField cashierPasswordField = new JPasswordField(22);
    private final JPasswordField cashierConfirmationField = new JPasswordField(22);
    private final JTextArea summaryArea = new JTextArea(8, 48);
    private final JTextArea progressArea = new JTextArea(10, 48);
    private final JProgressBar progressBar = new JProgressBar();
    private volatile boolean setupAuthorized;
    private long connectionRequestSequence;
    private Outcome outcome = Outcome.CANCELLED;
    private SwingWorker<DatabaseState, Void> connectionWorker;
    private SwingWorker<DatabaseProvisioningService.Result, String> setupWorker;

    static Outcome showWizardAndWait(Window owner) throws java.lang.reflect.InvocationTargetException, InterruptedException {
        if (SwingUtilities.isEventDispatchThread()) {
            FirstRunWizard wizard = new FirstRunWizard(owner);
            wizard.setVisible(true);
            return wizard.outcome;
        }
        AtomicReference<Outcome> result = new AtomicReference<>(Outcome.CANCELLED);
        SwingUtilities.invokeAndWait(() -> {
            FirstRunWizard wizard = new FirstRunWizard(owner);
            wizard.setVisible(true);
            result.set(wizard.outcome);
        });
        return result.get();
    }

    public FirstRunWizard(Window owner) {
        this(owner, new LiveOperations(), false);
    }

    private FirstRunWizard(Window owner, FirstRunWizardOperations operations, boolean diagnosticMode) {
        super(owner, "Konfigurasi Awal Sistem Informasi Warkop", ModalityType.APPLICATION_MODAL);
        this.operations = operations;
        this.diagnosticMode = diagnosticMode;
        buildUi();
        installConnectionInputInvalidation();
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) {
                if (hasActiveWorker()) {
                    showInfo(navigation.page() == FirstRunWizardNavigation.Page.RUNNING
                            ? "Setup sedang berlangsung. Tunggu sampai tahap ini selesai."
                            : "Pemeriksaan koneksi sedang berlangsung. Tunggu sampai tahap ini selesai.");
                } else {
                    dispose();
                }
            }
        });
        setMinimumSize(new Dimension(690, 570));
        setSize(760, 620);
        setLocationRelativeTo(owner);
        refreshNavigation();
    }

    public static void showDiagnosticWizard(Window owner, DiagnosticScenario scenario) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> showDiagnosticWizard(owner, scenario));
            return;
        }
        new FirstRunWizard(owner, new DiagnosticOperations(scenario), true).setVisible(true);
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout(0, 18));
        root.setBackground(CREAM);
        root.setBorder(BorderFactory.createEmptyBorder(24, 28, 20, 28));
        pageTitle.setFont(new Font("Segoe UI", Font.BOLD, 23));
        pageTitle.setForeground(GREEN);
        JPanel titlePanel = new JPanel(new BorderLayout());
        titlePanel.setOpaque(false);
        if (diagnosticMode) {
            JLabel banner = new JLabel("SIMULASI DIAGNOSTIK — tidak mengakses database atau menyimpan credential");
            banner.setForeground(new Color(0x8A, 0x4E, 0x22));
            banner.setFont(new Font("Segoe UI", Font.BOLD, 12));
            titlePanel.add(banner, BorderLayout.NORTH);
            pageTitle.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
        }
        titlePanel.add(pageTitle, BorderLayout.CENTER);
        root.add(titlePanel, BorderLayout.NORTH);
        cardPanel.setOpaque(false);
        addPage(FirstRunWizardNavigation.Page.WELCOME, buildWelcomePage());
        addPage(FirstRunWizardNavigation.Page.MARIADB, buildMariaDbPage());
        addPage(FirstRunWizardNavigation.Page.ACCOUNTS, buildAccountsPage());
        addPage(FirstRunWizardNavigation.Page.CONFIRM, buildConfirmPage());
        addPage(FirstRunWizardNavigation.Page.RUNNING, buildProgressPage());
        addPage(FirstRunWizardNavigation.Page.COMPLETE, buildCompletePage());
        root.add(cardPanel, BorderLayout.CENTER);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        footer.setOpaque(false);
        backButton.addActionListener(event -> goBack());
        nextButton.addActionListener(event -> goNext());
        startButton.addActionListener(event -> startSetup());
        finishButton.addActionListener(event -> finishWizard());
        footer.add(backButton);
        footer.add(nextButton);
        footer.add(startButton);
        footer.add(finishButton);
        root.add(footer, BorderLayout.SOUTH);
        setContentPane(root);
    }

    private JPanel buildWelcomePage() {
        JPanel page = page();
        page.add(heading("Selamat datang di Sistem Informasi Warkop"));
        page.add(body("Wizard ini menyiapkan database baru, akun Admin dan Kasir yang Anda tentukan, serta credential runtime aplikasi. Password administrator dibuat dan dikelola Launcher secara aman."));
        page.add(body("Database yang sudah ada tidak akan dibuat ulang atau diubah. Skemanya akan diperiksa secara read-only."));
        return page;
    }

    private JPanel buildMariaDbPage() {
        JPanel page = page();
        page.add(heading("Koneksi MariaDB"));
        page.add(body("Launcher menggunakan MariaDB portable lokal pada 127.0.0.1:33118."));
        JPanel fields = form();
        formRow = 0;
        addField(fields, "Host", hostField);
        addField(fields, "Port", portField);
        addField(fields, "Username administrator", adminUsernameField);
        hostField.setEditable(false);
        portField.setEditable(false);
        adminUsernameField.setEditable(false);
        JPanel connectionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        connectionRow.setOpaque(false);
        testConnectionButton.addActionListener(event -> testConnection());
        connectionRow.add(testConnectionButton);
        connectionRow.add(connectionStatus);
        GridBagConstraints connectionConstraints = new GridBagConstraints();
        connectionConstraints.gridx = 0; connectionConstraints.gridy = formRow++;
        connectionConstraints.gridwidth = 2; connectionConstraints.weightx = 1;
        connectionConstraints.anchor = GridBagConstraints.LINE_START;
        connectionConstraints.fill = GridBagConstraints.HORIZONTAL;
        connectionConstraints.insets = new Insets(8, 0, 5, 0);
        fields.add(connectionRow, connectionConstraints);
        page.add(fields);
        page.add(body("Launcher membuat password administrator acak dan menyimpannya di Windows Credential Manager. Password tidak ditampilkan atau diminta dari pengguna."));
        return page;
    }

    private JPanel buildAccountsPage() {
        JPanel page = page();
        page.add(heading("Buat akun awal"));
        page.add(body("API mewajibkan nama pegawai, username, password, peran, dan status aktif. Nama dan username ditentukan oleh Anda; status awal dibuat aktif."));
        JPanel fields = form();
        formRow = 0;
        addSection(fields, "ADMIN");
        addField(fields, "Nama Admin", adminNameField);
        addField(fields, "Username Admin", adminAccountUsernameField);
        addField(fields, "Password Admin", adminAccountPasswordField);
        addField(fields, "Konfirmasi password", adminConfirmationField);
        addSection(fields, "KASIR");
        addField(fields, "Nama Kasir", cashierNameField);
        addField(fields, "Username Kasir", cashierUsernameField);
        addField(fields, "Password Kasir", cashierPasswordField);
        addField(fields, "Konfirmasi password", cashierConfirmationField);
        page.add(new JScrollPane(fields));
        page.add(body("Password minimal 12 karakter dan wajib memuat huruf besar, huruf kecil, serta angka."));
        return page;
    }

    private JPanel buildConfirmPage() {
        JPanel page = page();
        page.add(heading("Konfirmasi setup"));
        summaryArea.setEditable(false);
        summaryArea.setLineWrap(true);
        summaryArea.setWrapStyleWord(true);
        summaryArea.setFont(new Font("Segoe UI", Font.PLAIN, 14));
        summaryArea.setForeground(GREEN);
        summaryArea.setBackground(Color.WHITE);
        summaryArea.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new Color(0xE7, 0xE2, 0xD9)),
                BorderFactory.createEmptyBorder(14, 14, 14, 14)));
        page.add(new JScrollPane(summaryArea));
        page.add(confirmWarning);
        return page;
    }

    private JPanel buildProgressPage() {
        JPanel page = page();
        page.add(heading("Menyiapkan aplikasi"));
        progressBar.setIndeterminate(true);
        page.add(progressBar);
        progressArea.setEditable(false);
        progressArea.setLineWrap(true);
        progressArea.setWrapStyleWord(true);
        progressArea.setBackground(Color.WHITE);
        progressArea.setForeground(GREEN);
        page.add(new JScrollPane(progressArea));
        return page;
    }

    private JPanel buildCompletePage() {
        JPanel page = page();
        page.add(heading("Setup selesai"));
        page.add(body("Database dan akun awal berhasil disiapkan. Credential database runtime tersimpan di Windows Credential Manager."));
        page.add(body("Tekan Lanjutkan ke Aplikasi untuk kembali ke Launcher dan meneruskan startup setelah database serta credential runtime diverifikasi."));
        return page;
    }

    private void addPage(FirstRunWizardNavigation.Page key, JPanel panel) {
        pagePanels.put(key, panel);
        cardPanel.add(panel, key.name());
    }

    private void testConnection() {
        if (connectionWorker != null && !connectionWorker.isDone()) return;
        String username = adminUsernameField.getText().trim();
        String host = hostField.getText().trim();
        int port;
        try { port = Integer.parseInt(portField.getText().trim()); }
        catch (NumberFormatException invalidPort) { showError("Port MariaDB tidak valid."); return; }
        char[] password = new char[0];
        if (username.isBlank()) {
            Arrays.fill(password, '\0');
            showError("Username administrator wajib diisi.");
            return;
        }
        long requestId = ++connectionRequestSequence;
        FirstRunWizardNavigation.Page requestPage = navigation.page();
        setConnectionInputsEnabled(false);
        nextButton.setEnabled(false);
        setupAuthorized = false;
        connectionStatus.setText("  Memeriksa koneksi dan database…");
        connectionWorker = new SwingWorker<>() {
            @Override protected DatabaseState doInBackground() throws Exception {
                try {
                    DatabaseSchemaValidator.InspectionResult result = operations.testConnection(host, port, username, password);
                    return new DatabaseState(result.status(), String.join("\n", result.issues()), operations.journalState());
                } finally { Arrays.fill(password, '\0'); }
            }
            @Override protected void done() {
                if (!isDisplayable() || !isConnectionResultCurrent(requestId, connectionRequestSequence,
                        requestPage, navigation.page(), false)) return;
                setConnectionInputsEnabled(true);
                try {
                    DatabaseState state = get();
                    if (state.status() == DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND) {
                        if (state.journalState() == ProvisioningJournal.State.NONE
                                || state.journalState() == ProvisioningJournal.State.IN_PROGRESS) {
                            setupAuthorized = true;
                        } else {
                            setupAuthorized = false;
                            connectionStatus.setForeground(new Color(0xC6, 0x5B, 0x50));
                            connectionStatus.setText("  Kondisi jurnal tidak mengizinkan setup otomatis.");
                            showError("Database tidak ditemukan tetapi jurnal berstatus " + state.journalState()
                                    + ". Setup dihentikan; periksa kondisi dan jurnal secara manual.");
                            refreshNavigation();
                            return;
                        }
                        connectionStatus.setForeground(new Color(0x4E, 0x8B, 0x68));
                        boolean resuming = state.journalState() == ProvisioningJournal.State.IN_PROGRESS;
                        connectionStatus.setText(resuming ? "  Database belum ada; setup terputus dapat dilanjutkan."
                                : "  MariaDB terhubung; database belum ada.");
                        confirmWarning.setText(resuming
                                ? "Setup sebelumnya terhenti saat database belum ada. Launcher akan memeriksa kondisi ulang sebelum melanjutkan DDL terkontrol."
                                : "Perhatian: setup akan membuat database baru sistem_informasi_warkop dan tujuh tabel. Tidak ada password yang ditampilkan pada ringkasan.");
                        nextButton.setEnabled(true);
                    } else if (state.status() == DatabaseSchemaValidator.Status.SCHEMA_VALID) {
                        connectionStatus.setForeground(new Color(0x4E, 0x8B, 0x68));
                        if (state.journalState() == ProvisioningJournal.State.IN_PROGRESS) {
                            setupAuthorized = true;
                            connectionStatus.setText("  Skema siap; setup terputus perlu dipulihkan.");
                            confirmWarning.setText("Skema sudah valid. Pemulihan tidak akan menjalankan ulang DDL; akun existing diverifikasi dan tidak diubah.");
                            nextButton.setEnabled(true);
                            showInfo("Jurnal menunjukkan setup terhenti. Wizard akan memverifikasi akun yang sudah ada dan hanya melanjutkan langkah yang aman; skema tidak dibuat ulang.");
                        } else {
                            setupAuthorized = false;
                            outcome = Outcome.EXISTING_DATABASE_VALID;
                            connectionStatus.setText("  Database existing valid; tidak ada perubahan dilakukan.");
                            showInfo("Database sistem_informasi_warkop sudah ada dan valid. Wizard pembuatan tidak dilanjutkan; tidak ada data atau akun yang diubah.");
                            dispose();
                        }
                    } else {
                        setupAuthorized = false;
                        connectionStatus.setForeground(new Color(0xC6, 0x5B, 0x50));
                        connectionStatus.setText("  Skema database existing tidak cocok.");
                        showError((state.journalState() == ProvisioningJournal.State.IN_PROGRESS
                                ? "Setup sebelumnya terhenti dan skema saat ini parsial/tidak valid. DDL tidak diulang otomatis. "
                                : "Database sudah ada tetapi skemanya tidak cocok. Setup dihentikan tanpa perubahan. ")
                                + state.details());
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    connectionStatus.setText("  Pemeriksaan dibatalkan.");
                } catch (ExecutionException error) {
                    connectionStatus.setForeground(new Color(0xC6, 0x5B, 0x50));
                    connectionStatus.setText("  Koneksi gagal.");
                    showError("Credential administrator aman tidak tersedia atau MariaDB tidak dapat diverifikasi. Startup dihentikan tanpa mengubah akun existing.");
                }
            }
        };
        connectionWorker.execute();
    }

    private void installConnectionInputInvalidation() {
        DocumentListener invalidator = new DocumentListener() {
            private void changed() {
                if (connectionWorker == null || connectionWorker.isDone()) {
                    setupAuthorized = false;
                    if (navigation.page() == FirstRunWizardNavigation.Page.MARIADB) nextButton.setEnabled(false);
                }
            }
            @Override public void insertUpdate(DocumentEvent event) { changed(); }
            @Override public void removeUpdate(DocumentEvent event) { changed(); }
            @Override public void changedUpdate(DocumentEvent event) { changed(); }
        };
        adminUsernameField.getDocument().addDocumentListener(invalidator);
    }

    private void setConnectionInputsEnabled(boolean enabled) {
        hostField.setEnabled(enabled);
        portField.setEnabled(enabled);
        adminUsernameField.setEnabled(enabled);
        testConnectionButton.setEnabled(enabled);
        backButton.setEnabled(enabled);
        nextButton.setEnabled(enabled && (navigation.page() != FirstRunWizardNavigation.Page.MARIADB || setupAuthorized));
    }

    private void setAccountInputsEnabled(boolean enabled) {
        adminNameField.setEnabled(enabled);
        adminAccountUsernameField.setEnabled(enabled);
        adminAccountPasswordField.setEnabled(enabled);
        adminConfirmationField.setEnabled(enabled);
        cashierNameField.setEnabled(enabled);
        cashierUsernameField.setEnabled(enabled);
        cashierPasswordField.setEnabled(enabled);
        cashierConfirmationField.setEnabled(enabled);
    }

    static boolean isConnectionResultCurrent(long resultId, long activeId,
            FirstRunWizardNavigation.Page requestPage, FirstRunWizardNavigation.Page currentPage,
            boolean disposed) {
        return !disposed && resultId == activeId && requestPage == currentPage
                && requestPage == FirstRunWizardNavigation.Page.MARIADB;
    }

    static boolean isWorkerNavigationLocked(boolean connectionWorkerActive, boolean setupWorkerActive) {
        return connectionWorkerActive || setupWorkerActive;
    }

    private boolean hasActiveWorker() {
        return shouldBlockClose(connectionWorker != null && !connectionWorker.isDone(),
                setupWorker != null && !setupWorker.isDone());
    }

    static boolean shouldBlockClose(boolean connectionWorkerActive, boolean setupWorkerActive) {
        return isWorkerNavigationLocked(connectionWorkerActive, setupWorkerActive);
    }

    private void goNext() {
        if (isWorkerNavigationLocked(connectionWorker != null && !connectionWorker.isDone(),
                setupWorker != null && !setupWorker.isDone())) return;
        switch (navigation.page()) {
            case WELCOME -> navigation.next();
            case MARIADB -> {
                if (!setupAuthorized) { showError("Tes koneksi harus memastikan setup baru atau pemulihan aman terlebih dahulu."); return; }
                navigation.next();
            }
            case ACCOUNTS -> {
                List<String> errors = validateAccountFields();
                if (!errors.isEmpty()) { showError(String.join("\n", errors)); return; }
                updateSummary();
                navigation.next();
            }
            default -> { return; }
        }
        refreshNavigation();
    }

    private void goBack() {
        if (isWorkerNavigationLocked(connectionWorker != null && !connectionWorker.isDone(),
                setupWorker != null && !setupWorker.isDone())) return;
        connectionRequestSequence++;
        if (navigation.page() == FirstRunWizardNavigation.Page.ACCOUNTS) setupAuthorized = false;
        navigation.back();
        refreshNavigation();
    }

    private void finishWizard() {
        if (!diagnosticMode) outcome = Outcome.SETUP_COMPLETED;
        dispose();
    }

    private List<String> validateAccountFields() {
        char[] adminPassword = adminAccountPasswordField.getPassword();
        char[] adminConfirm = adminConfirmationField.getPassword();
        char[] cashierPassword = cashierPasswordField.getPassword();
        char[] cashierConfirm = cashierConfirmationField.getPassword();
        try {
            return FirstRunWizardInput.validateAccounts(adminNameField.getText(), adminAccountUsernameField.getText(),
                    adminPassword, adminConfirm, cashierNameField.getText(), cashierUsernameField.getText(),
                    cashierPassword, cashierConfirm);
        } finally {
            Arrays.fill(adminPassword, '\0'); Arrays.fill(adminConfirm, '\0');
            Arrays.fill(cashierPassword, '\0'); Arrays.fill(cashierConfirm, '\0');
        }
    }

    private void updateSummary() {
        summaryArea.setText("Database: sistem_informasi_warkop\nHost: 127.0.0.1:33118\n\n"
                + "Admin\nNama: " + adminNameField.getText().trim() + "\nUsername: "
                + adminAccountUsernameField.getText().trim() + "\nPeran: admin\n\n"
                + "Kasir\nNama: " + cashierNameField.getText().trim() + "\nUsername: "
                + cashierUsernameField.getText().trim() + "\nPeran: kasir\n\n"
                + "Password: tersimpan sebagai hash PBKDF2 yang kompatibel dengan API.");
    }

    private void startSetup() {
        if (isWorkerNavigationLocked(connectionWorker != null && !connectionWorker.isDone(),
                setupWorker != null && !setupWorker.isDone())) return;
        if (!setupAuthorized) {
            showError("Database belum dikonfirmasi tidak tersedia.");
            return;
        }
        if (!navigation.beginSetup()) return;
        List<String> errors = validateAccountFields();
        if (!errors.isEmpty()) {
            navigation.setupFailed(); refreshNavigation(); showError(String.join("\n", errors)); return;
        }
        char[] adminPassword = new char[0];
        char[] runtimePassword = createRuntimePassword();
        List<InitialEmployeeAccount> accounts = createInitialAccounts();
        String adminUsername = adminUsernameField.getText().trim();
        String host = hostField.getText().trim();
        int port = Integer.parseInt(portField.getText().trim());
        clearAccountPasswords();
        progressArea.setText("");
        refreshNavigation();

        setupWorker = new SwingWorker<>() {
            @Override protected DatabaseProvisioningService.Result doInBackground() throws Exception {
                try (SensitiveLogRedactor.Registration ignored = registerWizardPasswords(
                        adminPassword, runtimePassword, accounts)) {
                    return operations.setup(host, port, adminUsername, adminPassword, runtimePassword, accounts,
                            message -> publish(message));
                } finally {
                    Arrays.fill(adminPassword, '\0');
                    Arrays.fill(runtimePassword, '\0');
                    accounts.forEach(InitialEmployeeAccount::close);
                }
            }
            @Override protected void process(List<String> chunks) {
                for (String message : chunks) progressArea.append(message + System.lineSeparator());
            }
            @Override protected void done() {
                progressBar.setIndeterminate(false);
                try {
                    DatabaseProvisioningService.Result result = get();
                    if (result.status() == DatabaseProvisioningService.Status.DATABASE_CREATED
                            || result.status() == DatabaseProvisioningService.Status.SETUP_RESUMED) {
                        navigation.setupSucceeded();
                        progressArea.append("Setup selesai dan tercatat pada jurnal.\n");
                    } else {
                        navigation.setupFailed();
                        refreshNavigation();
                        showError(result.message());
                        return;
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    navigation.setupFailed();
                    refreshNavigation();
                    showError("Proses setup terganggu. Jurnal pemulihan dipertahankan; jangan jalankan ulang sebelum kondisi diperiksa.");
                    return;
                } catch (ExecutionException error) {
                    navigation.setupFailed();
                    refreshNavigation();
                    Throwable cause = error.getCause();
                    if (cause instanceof DatabaseProvisioningService.ProvisioningException provisioning) {
                        showError("Setup berhenti pada tahap " + provisioning.phase()
                                + ". Jurnal pemulihan dipertahankan. Periksa kondisi database sebelum mencoba kembali.");
                    } else {
                        showError("Setup gagal. Jurnal pemulihan dipertahankan. Periksa log tahap Launcher; tidak ada password yang dicatat.");
                    }
                    return;
                }
                refreshNavigation();
            }
        };
        setupWorker.execute();
    }

    private List<InitialEmployeeAccount> createInitialAccounts() {
        char[] adminPassword = adminAccountPasswordField.getPassword();
        char[] cashierPassword = cashierPasswordField.getPassword();
        try {
            return List.of(
                    new InitialEmployeeAccount(adminNameField.getText().trim(), adminAccountUsernameField.getText().trim(), "admin", adminPassword),
                    new InitialEmployeeAccount(cashierNameField.getText().trim(), cashierUsernameField.getText().trim(), "kasir", cashierPassword));
        } finally { Arrays.fill(adminPassword, '\0'); Arrays.fill(cashierPassword, '\0'); }
    }

    private static SensitiveLogRedactor.Registration registerWizardPasswords(char[] adminPassword,
            char[] runtimePassword, List<InitialEmployeeAccount> accounts) {
        List<char[]> temporaryCopies = new ArrayList<>();
        temporaryCopies.add(adminPassword.clone());
        temporaryCopies.add(runtimePassword.clone());
        for (InitialEmployeeAccount account : accounts) temporaryCopies.add(account.passwordCopy());
        try { return SensitiveLogRedactor.register(temporaryCopies.toArray(char[][]::new)); }
        finally { temporaryCopies.forEach(copy -> Arrays.fill(copy, '\0')); }
    }

    private static char[] createRuntimePassword() {
        final char[] alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%_-".toCharArray();
        java.security.SecureRandom random = new java.security.SecureRandom();
        char[] password = new char[32];
        for (int i = 0; i < password.length; i++) password[i] = alphabet[random.nextInt(alphabet.length)];
        Arrays.fill(alphabet, '\0');
        return password;
    }

    private void refreshNavigation() {
        FirstRunWizardNavigation.Page current = navigation.page();
        cards.show(cardPanel, current.name());
        String title = switch (current) {
            case WELCOME -> "Sistem Informasi Warkop";
            case MARIADB -> "Koneksi Database";
            case ACCOUNTS -> "Akun Awal";
            case CONFIRM -> "Konfirmasi";
            case RUNNING -> "Proses Setup";
            case COMPLETE -> "Selesai";
        };
        pageTitle.setText(diagnosticMode ? "SIMULASI — " + title : title);
        backButton.setVisible(current == FirstRunWizardNavigation.Page.MARIADB
                || current == FirstRunWizardNavigation.Page.ACCOUNTS
                || current == FirstRunWizardNavigation.Page.CONFIRM);
        nextButton.setVisible(current == FirstRunWizardNavigation.Page.WELCOME
                || current == FirstRunWizardNavigation.Page.MARIADB
                || current == FirstRunWizardNavigation.Page.ACCOUNTS);
        nextButton.setText(current == FirstRunWizardNavigation.Page.WELCOME ? "Mulai" : "Lanjut");
        nextButton.setEnabled((current != FirstRunWizardNavigation.Page.MARIADB || setupAuthorized)
                && !hasActiveWorker());
        backButton.setEnabled(!hasActiveWorker());
        startButton.setEnabled(current == FirstRunWizardNavigation.Page.CONFIRM && !hasActiveWorker());
        boolean inputsEnabled = !hasActiveWorker();
        setConnectionInputsEnabled(inputsEnabled);
        setAccountInputsEnabled(inputsEnabled);
        startButton.setVisible(current == FirstRunWizardNavigation.Page.CONFIRM);
        finishButton.setVisible(current == FirstRunWizardNavigation.Page.COMPLETE);
        testConnectionButton.setEnabled(connectionWorker == null || connectionWorker.isDone());
        progressBar.setIndeterminate(current == FirstRunWizardNavigation.Page.RUNNING);
        revalidate(); repaint();
    }

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, SensitiveLogRedactor.redact(message), "Setup Warkop", JOptionPane.ERROR_MESSAGE);
    }
    private void showInfo(String message) {
        JOptionPane.showMessageDialog(this, SensitiveLogRedactor.redact(message), "Setup Warkop", JOptionPane.INFORMATION_MESSAGE);
    }

    @Override public void dispose() {
        if (hasActiveWorker()) {
            Runnable notify = () -> {
                if (!isDisplayable()) return;
                showInfo(navigation.page() == FirstRunWizardNavigation.Page.RUNNING
                        ? "Setup sedang berlangsung. Tunggu sampai tahap ini selesai."
                        : "Pemeriksaan koneksi sedang berlangsung. Tunggu sampai tahap ini selesai.");
            };
            if (SwingUtilities.isEventDispatchThread()) notify.run();
            else SwingUtilities.invokeLater(notify);
            return;
        }
        clearPasswords();
        super.dispose();
    }

    private void clearPasswords() {
        clearAccountPasswords();
    }

    private void clearAccountPasswords() {
        adminAccountPasswordField.setText("");
        adminConfirmationField.setText("");
        cashierPasswordField.setText("");
        cashierConfirmationField.setText("");
    }

    private static JPanel page() {
        JPanel panel = new JPanel();
        panel.setOpaque(false);
        panel.setLayout(new javax.swing.BoxLayout(panel, javax.swing.BoxLayout.Y_AXIS));
        return panel;
    }
    private static JLabel heading(String text) {
        JLabel label = new JLabel(text);
        label.setForeground(GREEN);
        label.setFont(new Font("Segoe UI", Font.BOLD, 19));
        label.setBorder(BorderFactory.createEmptyBorder(4, 0, 10, 0));
        return label;
    }
    private static JLabel body(String text) {
        JLabel label = new JLabel("<html><div style='width:520px'>" + text + "</div></html>");
        label.setForeground(new Color(0x45, 0x4D, 0x47));
        label.setFont(new Font("Segoe UI", Font.PLAIN, 14));
        label.setBorder(BorderFactory.createEmptyBorder(4, 0, 10, 0));
        return label;
    }
    private static JPanel form() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setOpaque(false);
        panel.setBorder(BorderFactory.createEmptyBorder(4, 0, 10, 0));
        return panel;
    }
    private void addField(JPanel panel, String label, Component field) {
        GridBagConstraints left = new GridBagConstraints();
        left.gridx = 0; left.gridy = formRow; left.anchor = GridBagConstraints.LINE_START;
        left.insets = new Insets(5, 0, 5, 14);
        JLabel text = new JLabel(label);
        text.setForeground(GREEN);
        text.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        panel.add(text, left);
        GridBagConstraints right = new GridBagConstraints();
        right.gridx = 1; right.gridy = formRow++; right.weightx = 1; right.fill = GridBagConstraints.HORIZONTAL;
        right.insets = new Insets(5, 0, 5, 0);
        if (field instanceof javax.swing.text.JTextComponent input) {
            input.setFont(new Font("Segoe UI", Font.PLAIN, 14));
            input.setForeground(GREEN);
            input.setBackground(Color.WHITE);
            input.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(new Color(0xD8, 0xD2, 0xC8)),
                    BorderFactory.createEmptyBorder(7, 9, 7, 9)));
        }
        panel.add(field, right);
    }
    private void addSection(JPanel panel, String text) {
        GridBagConstraints constraints = new GridBagConstraints();
        constraints.gridx = 0; constraints.gridy = formRow++; constraints.gridwidth = 2;
        constraints.anchor = GridBagConstraints.LINE_START; constraints.insets = new Insets(12, 0, 2, 0);
        JLabel label = new JLabel(text);
        label.setForeground(COFFEE); label.setFont(new Font("Segoe UI", Font.BOLD, 14));
        panel.add(label, constraints);
    }
    private static JButton button(String text, boolean primary) {
        JButton button = new JButton(text);
        button.setFont(new Font("Segoe UI", Font.BOLD, 13));
        button.setForeground(primary ? Color.WHITE : GREEN);
        button.setBackground(primary ? GREEN : Color.WHITE);
        button.setFocusPainted(false);
        button.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(primary ? GREEN : new Color(0xD8, 0xD2, 0xC8)),
                BorderFactory.createEmptyBorder(8, 16, 8, 16)));
        button.setOpaque(true);
        button.setContentAreaFilled(true);
        return button;
    }
    private record DatabaseState(DatabaseSchemaValidator.Status status, String details,
                                 ProvisioningJournal.State journalState) { }

    private static final class LiveOperations implements FirstRunWizardOperations {
        @Override public ProvisioningJournal.State journalState() {
            return FileProvisioningJournal.forCurrentUser().read();
        }
        @Override public DatabaseSchemaValidator.InspectionResult testConnection(String host, int port,
                String username, char[] password) throws Exception {
            try (MariaDbAdministratorCredentialService.AdminCredential admin =
                         MariaDbAdministratorCredentialService.readStoredCredential(
                                 WindowsCredentialStore.forMariaDbAdministrator())) {
                char[] adminPassword = admin.passwordCopy();
                try (MariaDbAdminDataSource source = new MariaDbAdminDataSource(host, port, username, adminPassword)) {
                    try (java.sql.Connection ignored = source.getConnection()) { }
                    return new DatabaseSchemaValidator().inspect(source);
                } finally { Arrays.fill(adminPassword, '\0'); }
            }
        }

        @Override public DatabaseProvisioningService.Result setup(String host, int port, String username,
                char[] administratorPassword, char[] runtimePassword, List<InitialEmployeeAccount> accounts,
                java.util.function.Consumer<String> phaseLogger) throws Exception {
            try (MariaDbAdministratorCredentialService.AdminCredential admin =
                         MariaDbAdministratorCredentialService.readStoredCredential(
                                 WindowsCredentialStore.forMariaDbAdministrator())) {
                char[] adminPassword = admin.passwordCopy();
                try (MariaDbAdminDataSource source = new MariaDbAdminDataSource(host, port, username, adminPassword)) {
                    DatabaseProvisioningService service = DatabaseProvisioningService.forCurrentWindowsUser(phaseLogger);
                    return service.provision(source, runtimePassword, accounts);
                } finally { Arrays.fill(adminPassword, '\0'); }
            }
        }
    }

    static final class DiagnosticOperations implements FirstRunWizardOperations {
        private final DiagnosticScenario scenario;
        private final long slowSetupDelayMillis;
        @Override public ProvisioningJournal.State journalState() { return ProvisioningJournal.State.NONE; }
        DiagnosticOperations(DiagnosticScenario scenario) {
            this(scenario, 12_000L);
        }
        DiagnosticOperations(DiagnosticScenario scenario, long slowSetupDelayMillis) {
            this.scenario = java.util.Objects.requireNonNull(scenario);
            if (slowSetupDelayMillis < 0) throw new IllegalArgumentException("Durasi simulasi tidak valid.");
            this.slowSetupDelayMillis = slowSetupDelayMillis;
        }
        @Override public DatabaseSchemaValidator.InspectionResult testConnection(String host, int port,
                String username, char[] password) throws Exception {
            if (scenario == DiagnosticScenario.CONNECTION_FAILURE) {
                throw new java.sql.SQLException("Simulated diagnostic connection failure.");
            }
            return new DatabaseSchemaValidator.InspectionResult(DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND,
                    List.of("Simulated only; no database lookup was made."));
        }
        @Override public DatabaseProvisioningService.Result setup(String host, int port, String username, char[] administratorPassword,
                char[] runtimePassword, List<InitialEmployeeAccount> accounts,
                java.util.function.Consumer<String> phaseLogger) throws Exception {
            phaseLogger.accept("Simulasi validasi skema (tanpa database).");
            if (scenario == DiagnosticScenario.SLOW_SETUP) Thread.sleep(slowSetupDelayMillis);
            if (scenario == DiagnosticScenario.SETUP_FAILURE) {
                throw new IllegalStateException("Simulated setup failure.");
            }
            phaseLogger.accept("Simulasi pembuatan akun (tanpa menyimpan credential).");
            phaseLogger.accept("Simulasi setup selesai.");
            var inspection = new DatabaseSchemaValidator.InspectionResult(
                    DatabaseSchemaValidator.Status.SCHEMA_VALID, List.of());
            return new DatabaseProvisioningService.Result(DatabaseProvisioningService.Status.DATABASE_CREATED,
                    inspection, "Simulasi selesai; database tidak disentuh.");
        }
    }
}
