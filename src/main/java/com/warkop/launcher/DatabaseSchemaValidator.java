package com.warkop.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** Read-only MariaDB metadata validator. It parses schema.sql as reference, never executes it. */
public final class DatabaseSchemaValidator {
    public static final String TARGET_DATABASE = "sistem_informasi_warkop";
    static final String DIAGNOSTIC_DATABASE = "warkop_schema_validation_20261210_01";
    static final String PROVISIONING_DIAGNOSTIC_DATABASE = "warkop_provision_validation_20261211_01";
    static final String PROVISIONING_DIAGNOSTIC_DATABASE_02 = "warkop_provision_validation_20261211_02";
    static final String MARIADB_LAB_VALIDATION_DATABASE = MariaDbEndpoints.LAB_DATABASE;
    private static final String CHECK_QUERY = """
            SELECT tc.TABLE_NAME, tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE
            FROM information_schema.TABLE_CONSTRAINTS tc
            JOIN information_schema.CHECK_CONSTRAINTS cc
              ON cc.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA
             AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME
            WHERE tc.CONSTRAINT_SCHEMA = ?
              AND tc.CONSTRAINT_TYPE = 'CHECK'
            """;
    private static final String TEMPORAL_PRECISION_QUERY = """
            SELECT TABLE_NAME, COLUMN_NAME, DATETIME_PRECISION
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = ? AND DATA_TYPE IN ('datetime', 'timestamp')
            """;

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "(?is)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?([A-Za-z0-9_]+)\\s*\\((.*?)\\)\\s*ENGINE\\s*=");
    private static final Pattern COLUMN = Pattern.compile(
            "(?is)^([A-Za-z0-9_]+)\\s+([A-Za-z]+(?:\\s*\\(\\s*\\d+(?:\\s*,\\s*\\d+)?\\s*\\))?(?:\\s+UNSIGNED)?)(.*)$");
    private static final Pattern PRIMARY_KEY = Pattern.compile("(?is)^PRIMARY\\s+KEY\\s*\\(([^)]*)\\)");
    private static final Pattern INDEX = Pattern.compile(
            "(?is)^(UNIQUE\\s+)?KEY\\s+([A-Za-z0-9_]+)\\s*\\(([^)]*)\\)");
    private static final Pattern FOREIGN_KEY = Pattern.compile(
            "(?is)^CONSTRAINT\\s+([A-Za-z0-9_]+)\\s+FOREIGN\\s+KEY\\s*\\(([^)]*)\\)\\s+REFERENCES\\s+([A-Za-z0-9_]+)\\s*\\(([^)]*)\\)(.*)$");
    private static final Pattern CHECK = Pattern.compile(
            "(?is)^CONSTRAINT\\s+([A-Za-z0-9_]+)\\s+CHECK\\s*\\((.*)\\)$");
    private static final Pattern TYPE_PARAMETERS = Pattern.compile(
            "(?i)^([A-Za-z]+)\\s*\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+))?\\s*\\)(.*)$");

    private final SchemaDefinition expected;

    public DatabaseSchemaValidator() {
        this(loadSchemaResource());
    }

    DatabaseSchemaValidator(SchemaDefinition expected) {
        this.expected = Objects.requireNonNull(expected);
    }

    /** Production path: validates only the fixed production database. */
    public InspectionResult inspect(DataSource serverDataSource) throws InspectionException {
        return inspectTarget(serverDataSource, TARGET_DATABASE);
    }

    /** Explicit diagnostic path, restricted to the dedicated schema-validation database. */
    InspectionResult inspectDiagnostic(DataSource diagnosticDataSource, String databaseName) throws InspectionException {
        if (!DIAGNOSTIC_DATABASE.equals(databaseName)
                && !PROVISIONING_DIAGNOSTIC_DATABASE.equals(databaseName)
                && !PROVISIONING_DIAGNOSTIC_DATABASE_02.equals(databaseName)
                && !MARIADB_LAB_VALIDATION_DATABASE.equals(databaseName)) {
            throw new IllegalArgumentException("Target database diagnostik tidak diizinkan.");
        }
        return inspectTarget(diagnosticDataSource, databaseName);
    }

    private InspectionResult inspectTarget(DataSource dataSource, String targetDatabase) throws InspectionException {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection connection = dataSource.getConnection()) {
            String selectedCatalog = connection.getCatalog();
            if (selectedCatalog != null && !selectedCatalog.isBlank()
                    && !targetDatabase.equalsIgnoreCase(selectedCatalog)) {
                throw new InspectionException(ConnectionFailure.METADATA_UNAVAILABLE,
                        "Koneksi ditolak karena DataSource memilih database di luar target yang diizinkan.");
            }
            connection.setReadOnly(true);
            DatabaseMetaData metadata = connection.getMetaData();
            if (!databaseExists(metadata, targetDatabase)) {
                try {
                    connection.setCatalog(targetDatabase);
                } catch (SQLException catalogFailure) {
                    if (catalogFailure.getErrorCode() == 1049) {
                        return new InspectionResult(Status.DATABASE_NOT_FOUND,
                                List.of("Database " + targetDatabase + " tidak ditemukan."));
                    }
                    throw catalogFailure;
                }
            } else {
                connection.setCatalog(targetDatabase);
            }
            List<String> issues = new ArrayList<>();
            compareTables(metadata, targetDatabase, issues);
            compareColumns(connection, metadata, targetDatabase, issues);
            comparePrimaryKeys(metadata, targetDatabase, issues);
            compareIndexes(metadata, targetDatabase, issues);
            compareForeignKeys(metadata, targetDatabase, issues);
            compareChecks(connection, targetDatabase, issues);
            return new InspectionResult(issues.isEmpty() ? Status.SCHEMA_VALID : Status.SCHEMA_MISMATCH, issues);
        } catch (SQLException error) {
            if (error.getErrorCode() == 1049) {
                return new InspectionResult(Status.DATABASE_NOT_FOUND,
                        List.of("Database " + targetDatabase + " tidak ditemukan."));
            }
            throw classify(error);
        }
    }
    public enum Status { DATABASE_NOT_FOUND, SCHEMA_VALID, SCHEMA_MISMATCH }
    public enum ConnectionFailure { ACCESS_DENIED, SERVER_UNAVAILABLE, METADATA_UNAVAILABLE }

    public record InspectionResult(Status status, List<String> issues) {
        public InspectionResult {
            Objects.requireNonNull(status);
            issues = List.copyOf(issues);
        }
        public boolean isValid() { return status == Status.SCHEMA_VALID; }
    }

    public static final class InspectionException extends Exception {
        private final ConnectionFailure failure;
        private InspectionException(ConnectionFailure failure, String message) {
            super(message);
            this.failure = failure;
        }
        public ConnectionFailure failure() { return failure; }
    }

    private boolean databaseExists(DatabaseMetaData metadata, String targetDatabase) throws SQLException {
        try (ResultSet catalogs = metadata.getCatalogs()) {
            while (catalogs.next()) {
                if (targetDatabase.equalsIgnoreCase(catalogs.getString("TABLE_CAT"))) return true;
            }
        }
        return false;
    }

    private void compareTables(DatabaseMetaData metadata, String targetDatabase, List<String> issues) throws SQLException {
        Set<String> actual = new LinkedHashSet<>();
        try (ResultSet tables = metadata.getTables(targetDatabase, null, "%", new String[]{"TABLE"})) {
            while (tables.next()) actual.add(id(tables.getString("TABLE_NAME")));
        }
        for (String name : expected.tables().keySet()) {
            if (!actual.contains(id(name))) issues.add("Tabel hilang: " + name + ".");
        }
        for (String name : actual) {
            if (!expected.tables().containsKey(name)) issues.add("Tabel tambahan/tidak dikenal: " + name + ".");
        }
    }

    private void compareColumns(Connection connection, DatabaseMetaData metadata,
                                String targetDatabase, List<String> issues) throws SQLException {
        Map<String, Integer> temporalPrecisions = temporalPrecisions(connection, targetDatabase);
        for (TableSpec table : expected.tables().values()) {
            Map<String, ColumnMetadata> actual = new LinkedHashMap<>();
            try (ResultSet columns = metadata.getColumns(targetDatabase, null, table.name(), "%")) {
                while (columns.next()) {
                    String name = id(columns.getString("COLUMN_NAME"));
                    actual.put(name, new ColumnMetadata(columns.getString("TYPE_NAME"),
                            columns.getInt("COLUMN_SIZE"), columns.getInt("DECIMAL_DIGITS"),
                            temporalPrecisions.getOrDefault(table.name() + "." + name, -1),
                            columns.getInt("NULLABLE"), "YES".equalsIgnoreCase(columns.getString("IS_AUTOINCREMENT"))));
                }
            }
            for (ColumnSpec column : table.columns().values()) {
                ColumnMetadata found = actual.get(id(column.name()));
                if (found == null) {
                    issues.add("Kolom hilang: " + table.name() + "." + column.name() + ".");
                    continue;
                }
                if (!typeMatches(column, found)) {
                    issues.add("Tipe kolom tidak cocok: " + table.name() + "." + column.name()
                            + " (diharapkan " + column.sqlType() + ", ditemukan "
                            + found.typeName() + displaySize(found) + ").");
                }
                boolean nullable = found.nullable() == DatabaseMetaData.columnNullable;
                if (nullable != column.nullable()) issues.add("Nullable tidak cocok: " + table.name() + "." + column.name() + ".");
                if (found.autoIncrement() != column.autoIncrement()) issues.add("AUTO_INCREMENT tidak cocok: " + table.name() + "." + column.name() + ".");
            }
            for (String name : actual.keySet()) {
                if (!table.columns().containsKey(name)) issues.add("Kolom tambahan/tidak dikenal: " + table.name() + "." + name + ".");
            }
        }
    }

    private Map<String, Integer> temporalPrecisions(Connection connection, String targetDatabase) throws SQLException {
        Map<String, Integer> precisionByColumn = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(TEMPORAL_PRECISION_QUERY)) {
            statement.setString(1, targetDatabase);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Object precision = rows.getObject("DATETIME_PRECISION");
                    precisionByColumn.put(id(rows.getString("TABLE_NAME")) + "." + id(rows.getString("COLUMN_NAME")),
                            precision instanceof Number number ? number.intValue() : 0);
                }
            }
        }
        return precisionByColumn;
    }

    private static boolean typeMatches(ColumnSpec expected, ColumnMetadata actual) {
        String dbType = actual.typeName() == null ? "" : actual.typeName().trim().toUpperCase(Locale.ROOT);
        boolean unsigned = dbType.contains("UNSIGNED");
        String base = dbType.replace("UNSIGNED", "").trim();
        if ("BOOLEAN".equals(expected.baseType())) {
            return ("TINYINT".equals(base) || "BOOLEAN".equals(base)) && !unsigned;
        }
        if (!expected.baseType().equals(base) || expected.unsigned() != unsigned) return false;
        if ("DATETIME".equals(base) || "TIMESTAMP".equals(base)) {
            int expectedTemporalPrecision = Math.max(expected.precision(), 0);
            return actual.datetimePrecision() == expectedTemporalPrecision;
        }
        if (expected.precision() >= 0) {
            if (actual.columnSize() != expected.precision()) {
                return false;
            }
        }
        return expected.scale() < 0 || actual.decimalDigits() == expected.scale();
    }

    private static String displaySize(ColumnMetadata value) {
        if (value.columnSize() <= 0) return "";
        String type = value.typeName() == null ? "" : value.typeName().trim().toUpperCase(Locale.ROOT);
        if ("DATETIME".equals(type) || "TIMESTAMP".equals(type)) {
            return value.datetimePrecision() > 0 ? "(" + value.datetimePrecision() + ")" : "";
        }
        return value.decimalDigits() > 0
                ? "(" + value.columnSize() + "," + value.decimalDigits() + ")"
                : "(" + value.columnSize() + ")";
    }

    private void comparePrimaryKeys(DatabaseMetaData metadata, String targetDatabase, List<String> issues) throws SQLException {
        for (TableSpec table : expected.tables().values()) {
            Map<Short, String> columns = new LinkedHashMap<>();
            try (ResultSet keys = metadata.getPrimaryKeys(targetDatabase, null, table.name())) {
                while (keys.next()) columns.put(keys.getShort("KEY_SEQ"), id(keys.getString("COLUMN_NAME")));
            }
            List<String> actual = columns.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(Map.Entry::getValue).toList();
            List<String> wanted = table.primaryKey().stream().map(DatabaseSchemaValidator::id).toList();
            if (!wanted.equals(actual)) issues.add("Primary key tidak cocok pada tabel " + table.name() + ".");
        }
    }

    private void compareIndexes(DatabaseMetaData metadata, String targetDatabase, List<String> issues) throws SQLException {
        for (TableSpec table : expected.tables().values()) {
            Map<String, IndexAccumulator> actual = new LinkedHashMap<>();
            try (ResultSet rows = metadata.getIndexInfo(targetDatabase, null, table.name(), false, false)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    if (name == null || column == null || "PRIMARY".equalsIgnoreCase(name)) continue;
                    boolean unique = !rows.getBoolean("NON_UNIQUE");
                    short position = rows.getShort("ORDINAL_POSITION");
                    IndexAccumulator found = actual.computeIfAbsent(id(name), ignored -> new IndexAccumulator(unique));
                    found.columns.put(position, id(column));
                }
            }
            for (IndexSpec wanted : table.indexes().values()) {
                IndexAccumulator found = actual.get(id(wanted.name()));
                if (found == null) {
                    issues.add("Index hilang: " + table.name() + "." + wanted.name() + ".");
                    continue;
                }
                List<String> columns = found.columns.entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(Map.Entry::getValue).toList();
                List<String> expectedColumns = wanted.columns().stream().map(DatabaseSchemaValidator::id).toList();
                if (found.unique != wanted.unique() || !expectedColumns.equals(columns)) {
                    issues.add("Definisi index tidak cocok: " + table.name() + "." + wanted.name() + ".");
                }
            }
            for (String name : actual.keySet()) {
                if (!table.indexes().containsKey(name)) issues.add("Index tambahan/tidak dikenal: " + table.name() + "." + name + ".");
            }
        }
    }
    private void compareForeignKeys(DatabaseMetaData metadata, String targetDatabase, List<String> issues) throws SQLException {
        for (TableSpec table : expected.tables().values()) {
            Map<String, ForeignKeyAccumulator> actual = new LinkedHashMap<>();
            try (ResultSet rows = metadata.getImportedKeys(targetDatabase, null, table.name())) {
                while (rows.next()) {
                    String name = id(rows.getString("FK_NAME"));
                    String referencedTable = id(rows.getString("PKTABLE_NAME"));
                    int updateRule = rows.getInt("UPDATE_RULE");
                    int deleteRule = rows.getInt("DELETE_RULE");
                    ForeignKeyAccumulator found = actual.computeIfAbsent(name,
                            ignored -> new ForeignKeyAccumulator(referencedTable, updateRule, deleteRule));
                    short sequence = rows.getShort("KEY_SEQ");
                    found.localColumns.put(sequence, id(rows.getString("FKCOLUMN_NAME")));
                    found.referencedColumns.put(sequence, id(rows.getString("PKCOLUMN_NAME")));
                }
            }
            for (ForeignKeySpec wanted : table.foreignKeys().values()) {
                ForeignKeyAccumulator found = actual.get(id(wanted.name()));
                if (found == null) {
                    issues.add("Foreign key hilang: " + table.name() + "." + wanted.name() + ".");
                    continue;
                }
                List<String> local = found.localColumns.entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(Map.Entry::getValue).toList();
                List<String> referenced = found.referencedColumns.entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(Map.Entry::getValue).toList();
                if (!id(wanted.referencedTable()).equals(found.referencedTable)
                        || !wanted.columns().stream().map(DatabaseSchemaValidator::id).toList().equals(local)
                        || !wanted.referencedColumns().stream().map(DatabaseSchemaValidator::id).toList().equals(referenced)
                        || !ruleMatches(found.updateRule, wanted.updateRule())
                        || !ruleMatches(found.deleteRule, wanted.deleteRule())) {
                    issues.add("Referensi/aksi foreign key tidak cocok: " + table.name() + "." + wanted.name() + ".");
                }
            }
            for (String name : actual.keySet()) {
                if (!table.foreignKeys().containsKey(name)) issues.add("Foreign key tambahan/tidak dikenal: " + table.name() + "." + name + ".");
            }
        }
    }

    private static boolean ruleMatches(int actual, String wanted) {
        return switch (wanted) {
            case "CASCADE" -> actual == DatabaseMetaData.importedKeyCascade;
            case "RESTRICT" -> actual == DatabaseMetaData.importedKeyRestrict
                    || actual == DatabaseMetaData.importedKeyNoAction;
            default -> false;
        };
    }

    private void compareChecks(Connection connection, String targetDatabase, List<String> issues) throws SQLException {
        Map<String, String> actual = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(CHECK_QUERY)) {
            statement.setString(1, targetDatabase);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    actual.put(id(rows.getString("TABLE_NAME")) + "." + id(rows.getString("CONSTRAINT_NAME")),
                            normalizeCheck(rows.getString("CHECK_CLAUSE")));
                }
            }
        }
        Map<String, String> wanted = new LinkedHashMap<>();
        expected.tables().values().forEach(table -> table.checks().forEach((name, clause) ->
                wanted.put(id(table.name()) + "." + id(name), normalizeCheck(clause))));
        wanted.forEach((key, clause) -> {
            String found = actual.get(key);
            if (found == null) issues.add("CHECK constraint hilang: " + key + ".");
            else if (!clause.equals(found)) issues.add("Definisi CHECK tidak cocok: " + key + ".");
        });
        actual.keySet().stream().filter(key -> !wanted.containsKey(key))
                .forEach(key -> issues.add("CHECK constraint tambahan/tidak dikenal: " + key + "."));
    }

    private static InspectionException classify(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            String state = current.getSQLState();
            int code = current.getErrorCode();
            if (code == 1045 || code == 1044 || code == 1142 || (state != null && state.startsWith("28"))) {
                return new InspectionException(ConnectionFailure.ACCESS_DENIED,
                        "Akses koneksi atau metadata MariaDB ditolak (kode " + code + ").");
            }
            if (code == 2002 || code == 2003 || code == 10061
                    || (state != null && state.startsWith("08"))) {
                return new InspectionException(ConnectionFailure.SERVER_UNAVAILABLE,
                        "Server MariaDB tidak tersedia atau koneksi terputus (kode " + code + ").");
            }
        }
        return new InspectionException(ConnectionFailure.METADATA_UNAVAILABLE,
                "Metadata MariaDB tidak dapat dibaca. Periksa hak akses baca dan versi server.");
    }

    private static SchemaDefinition loadSchemaResource() {
        try (InputStream input = DatabaseSchemaValidator.class.getResourceAsStream("/database/schema.sql")) {
            if (input == null) throw new IllegalStateException("Resource database/schema.sql tidak ditemukan.");
            return parseSchema(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalStateException("Resource schema referensi tidak dapat dibaca.", error);
        }
    }

    static SchemaDefinition parseSchema(String sql) {
        String content = sql.replaceAll("(?m)^\\s*--.*$", "");
        Matcher tablesFound = CREATE_TABLE.matcher(content);
        Map<String, TableSpec> tables = new LinkedHashMap<>();
        while (tablesFound.find()) {
            TableBuilder table = new TableBuilder(id(tablesFound.group(1)));
            for (String definition : splitDefinitions(tablesFound.group(2))) parseDefinition(table, definition.trim());
            if (tables.put(table.name, table.build()) != null) {
                throw new IllegalArgumentException("Definisi tabel ganda pada schema referensi: " + table.name);
            }
        }
        if (tables.isEmpty()) throw new IllegalArgumentException("CREATE TABLE tidak ditemukan pada schema referensi.");
        return new SchemaDefinition(Collections.unmodifiableMap(tables));
    }

    private static void parseDefinition(TableBuilder table, String definition) {
        Matcher matcher = PRIMARY_KEY.matcher(definition);
        if (matcher.find()) {
            table.primaryKey = identifiers(matcher.group(1));
            return;
        }
        matcher = FOREIGN_KEY.matcher(definition);
        if (matcher.find()) {
            String actions = matcher.group(5);
            ForeignKeySpec key = new ForeignKeySpec(matcher.group(1), identifiers(matcher.group(2)),
                    matcher.group(3), identifiers(matcher.group(4)),
                    parseAction(actions, "UPDATE"), parseAction(actions, "DELETE"));
            table.foreignKeys.put(id(key.name()), key);
            return;
        }
        matcher = CHECK.matcher(definition);
        if (matcher.find()) {
            table.checks.put(id(matcher.group(1)), matcher.group(2).trim());
            return;
        }
        matcher = INDEX.matcher(definition);
        if (matcher.find()) {
            IndexSpec index = new IndexSpec(matcher.group(2), matcher.group(1) != null,
                    identifiers(matcher.group(3)));
            table.indexes.put(id(index.name()), index);
            return;
        }
        matcher = COLUMN.matcher(definition);
        if (!matcher.matches()) throw new IllegalArgumentException("Definisi schema tidak dikenali.");
        String sqlType = normalizeSqlType(matcher.group(2));
        Matcher params = TYPE_PARAMETERS.matcher(sqlType);
        String baseType;
        int precision = -1;
        int scale = -1;
        boolean unsigned;
        if (params.matches()) {
            baseType = normalizeBase(params.group(1));
            precision = Integer.parseInt(params.group(2));
            scale = params.group(3) == null ? -1 : Integer.parseInt(params.group(3));
            unsigned = params.group(4).trim().equalsIgnoreCase("UNSIGNED");
        } else {
            String[] parts = sqlType.split("\\s+");
            baseType = normalizeBase(parts[0]);
            unsigned = sqlType.endsWith(" UNSIGNED");
        }
        String tail = matcher.group(3).toUpperCase(Locale.ROOT);
        ColumnSpec column = new ColumnSpec(matcher.group(1), sqlType, baseType, precision, scale,
                unsigned, !tail.contains("NOT NULL"), tail.contains("AUTO_INCREMENT"));
        table.columns.put(id(column.name()), column);
    }

    private static String parseAction(String actions, String operation) {
        Matcher matcher = Pattern.compile("(?i)ON\\s+" + operation + "\\s+(CASCADE|RESTRICT|NO\\s+ACTION|SET\\s+NULL)")
                .matcher(actions);
        return matcher.find() ? matcher.group(1).replaceAll("\\s+", " ").toUpperCase(Locale.ROOT) : "NO ACTION";
    }

    private static List<String> splitDefinitions(String body) {
        List<String> result = new ArrayList<>();
        StringBuilder item = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'' && (i == 0 || body.charAt(i - 1) != '\\')) quoted = !quoted;
            if (!quoted) {
                if (c == '(') depth++;
                if (c == ')') depth--;
                if (c == ',' && depth == 0) {
                    result.add(item.toString());
                    item.setLength(0);
                    continue;
                }
            }
            item.append(c);
        }
        if (!item.isEmpty()) result.add(item.toString());
        return result;
    }

    private static List<String> identifiers(String list) {
        List<String> values = new ArrayList<>();
        for (String value : list.split(",")) values.add(id(value.trim()));
        return List.copyOf(values);
    }

    private static String normalizeSqlType(String value) {
        return value.trim().replaceAll("\\s*\\(\\s*", "(")
                .replaceAll("\\s*,\\s*", ",").replaceAll("\\s*\\)", ")")
                .replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static String normalizeBase(String value) {
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "INTEGER" -> "INT";
            case "BOOL" -> "BOOLEAN";
            default -> value.toUpperCase(Locale.ROOT);
        };
    }

    static String normalizeCheck(String value) {
        if (value == null) return "";
        StringBuilder normalized = new StringBuilder(value.length());
        for (int index = 0; index < value.length();) {
            char current = value.charAt(index);
            if (Character.isWhitespace(current)) {
                index++;
                continue;
            }
            if (current == '`') {
                StringBuilder identifier = new StringBuilder();
                index++;
                boolean closed = false;
                while (index < value.length()) {
                    char part = value.charAt(index++);
                    if (part == '`') {
                        if (index < value.length() && value.charAt(index) == '`') {
                            identifier.append('`');
                            index++;
                        } else {
                            closed = true;
                            break;
                        }
                    } else {
                        identifier.append(part);
                    }
                }
                if (closed) appendCheckToken(normalized, 'I', identifier.toString().toLowerCase(Locale.ROOT));
                else appendCheckToken(normalized, 'X', "`" + identifier);
                continue;
            }
            if (current == '\'') {
                int start = index++;
                boolean closed = false;
                while (index < value.length()) {
                    char part = value.charAt(index++);
                    if (part == '\\' && index < value.length()) {
                        index++;
                    } else if (part == '\'') {
                        if (index < value.length() && value.charAt(index) == '\'') index++;
                        else { closed = true; break; }
                    }
                }
                String literal = value.substring(start - 1, index);
                appendCheckToken(normalized, closed ? 'S' : 'X', literal);
                continue;
            }
            if (Character.isLetter(current) || current == '_' || current == '$') {
                int start = index++;
                while (index < value.length()) {
                    char part = value.charAt(index);
                    if (!Character.isLetterOrDigit(part) && part != '_' && part != '$') break;
                    index++;
                }
                appendCheckToken(normalized, 'I', value.substring(start, index).toLowerCase(Locale.ROOT));
                continue;
            }
            if (Character.isDigit(current)) {
                int start = index++;
                while (index < value.length() && Character.isDigit(value.charAt(index))) index++;
                if (index + 1 < value.length() && value.charAt(index) == '.'
                        && Character.isDigit(value.charAt(index + 1))) {
                    index++;
                    while (index < value.length() && Character.isDigit(value.charAt(index))) index++;
                }
                if (index < value.length() && (value.charAt(index) == 'e' || value.charAt(index) == 'E')) {
                    int exponentStart = index++;
                    if (index < value.length() && (value.charAt(index) == '+' || value.charAt(index) == '-')) index++;
                    int digitsStart = index;
                    while (index < value.length() && Character.isDigit(value.charAt(index))) index++;
                    if (digitsStart == index) index = exponentStart;
                }
                appendCheckToken(normalized, 'N', value.substring(start, index));
                continue;
            }
            String operator = index + 1 < value.length()
                    ? value.substring(index, index + 2) : String.valueOf(current);
            if (Set.of("<=", ">=", "<>", "!=", "||", "&&", "==").contains(operator)) index += 2;
            else { operator = String.valueOf(current); index++; }
            appendCheckToken(normalized, "<>=!|&".indexOf(operator.charAt(0)) >= 0 ? 'O' : 'P', operator);
        }
        return normalized.toString();
    }

    private static void appendCheckToken(StringBuilder target, char type, String token) {
        target.append(type).append(token.length()).append(':').append(token).append(';');
    }

    private static String id(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    record SchemaDefinition(Map<String, TableSpec> tables) { }
    record TableSpec(String name, Map<String, ColumnSpec> columns, List<String> primaryKey,
                     Map<String, IndexSpec> indexes, Map<String, ForeignKeySpec> foreignKeys,
                     Map<String, String> checks) { }
    record ColumnSpec(String name, String sqlType, String baseType, int precision, int scale,
                      boolean unsigned, boolean nullable, boolean autoIncrement) { }
    private record ColumnMetadata(String typeName, int columnSize, int decimalDigits, int datetimePrecision, int nullable,
                                  boolean autoIncrement) { }
    record IndexSpec(String name, boolean unique, List<String> columns) { }
    record ForeignKeySpec(String name, List<String> columns, String referencedTable,
                          List<String> referencedColumns, String updateRule, String deleteRule) { }

    private static final class IndexAccumulator {
        private final boolean unique;
        private final Map<Short, String> columns = new LinkedHashMap<>();
        private IndexAccumulator(boolean unique) { this.unique = unique; }
    }

    private static final class ForeignKeyAccumulator {
        private final String referencedTable;
        private final int updateRule;
        private final int deleteRule;
        private final Map<Short, String> localColumns = new LinkedHashMap<>();
        private final Map<Short, String> referencedColumns = new LinkedHashMap<>();
        private ForeignKeyAccumulator(String referencedTable, int updateRule, int deleteRule) {
            this.referencedTable = referencedTable;
            this.updateRule = updateRule;
            this.deleteRule = deleteRule;
        }
    }

    private static final class TableBuilder {
        private final String name;
        private final Map<String, ColumnSpec> columns = new LinkedHashMap<>();
        private List<String> primaryKey = List.of();
        private final Map<String, IndexSpec> indexes = new LinkedHashMap<>();
        private final Map<String, ForeignKeySpec> foreignKeys = new LinkedHashMap<>();
        private final Map<String, String> checks = new LinkedHashMap<>();
        private TableBuilder(String name) { this.name = name; }
        private TableSpec build() {
            return new TableSpec(name, Map.copyOf(columns), List.copyOf(primaryKey),
                    Map.copyOf(indexes), Map.copyOf(foreignKeys), Map.copyOf(checks));
        }
    }
}
