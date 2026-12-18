package com.warkop.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class DatabaseSchemaValidatorTest {
    private final DatabaseSchemaValidator validator = new DatabaseSchemaValidator();

    @Test
    void parsesSevenTablesAndExpectedConstraintsFromSchemaResource() throws Exception {
        var schema = DatabaseSchemaValidator.parseSchema(schemaText());
        assertEquals(7, schema.tables().size());
        assertEquals(43, schema.tables().values().stream().mapToInt(t -> t.columns().size()).sum());
        assertEquals(7, schema.tables().values().stream().filter(t -> !t.primaryKey().isEmpty()).count());
        assertEquals(6, schema.tables().values().stream().mapToInt(t -> t.checks().size()).sum());
    }

    @Test
    void reportsDatabaseMissingWithoutExecutingSql() throws Exception {
        var fixture = new JdbcFixture(false);
        var result = validator.inspect(fixture.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.DATABASE_NOT_FOUND, result.status());
        assertTrue(fixture.readOnly);
        assertTrue(fixture.sql.isEmpty());
        assertEquals(List.of(DatabaseSchemaValidator.TARGET_DATABASE), fixture.catalogChanges);
    }

    @Test
    void acceptsMatchingSchemaUsingReadOnlyMetadata() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspect(fixture.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(), result.issues().toString());
        assertTrue(result.issues().isEmpty());
        assertTrue(fixture.readOnly);
        assertEquals(DatabaseSchemaValidator.TARGET_DATABASE, fixture.catalog);
        assertEquals(2, fixture.sql.size());
        assertTrue(fixture.sql.stream().allMatch(DatabaseSchemaValidatorTest::isSelect));
        assertEquals(List.of(DatabaseSchemaValidator.TARGET_DATABASE), fixture.catalogChanges);
    }

    @Test
    void datetimePrecisionUsesInformationSchemaNotJdbcDisplayColumns() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspect(fixture.dataSource());

        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(), result.issues().toString());
        assertEquals(26, fixture.jdbcColumnSizes.get("refresh_token_session.created_at"));
        assertEquals(0, fixture.jdbcDecimalDigits.get("refresh_token_session.created_at"));
        assertEquals(6, fixture.informationSchemaPrecisions.get("refresh_token_session.created_at"));
        assertEquals(19, fixture.jdbcColumnSizes.get("penjualan.tanggal_penjualan"));
        assertEquals(0, fixture.informationSchemaPrecisions.get("penjualan.tanggal_penjualan"));
    }

    @Test
    void datetimeWithoutFractionAndDatetimeSixAreNotInterchangeable() throws Exception {
        var unexpectedFraction = new JdbcFixture(true);
        unexpectedFraction.informationSchemaPrecisionOverrides.put("penjualan.tanggal_penjualan", 6);
        var unexpectedFractionResult = validator.inspect(unexpectedFraction.dataSource());
        assertTrue(unexpectedFractionResult.issues().stream()
                .anyMatch(s -> s.contains("penjualan.tanggal_penjualan") && s.contains("Tipe kolom tidak cocok")));

        var missingFraction = new JdbcFixture(true);
        missingFraction.informationSchemaPrecisionOverrides.put("refresh_token_session.used_at", 0);
        var missingFractionResult = validator.inspect(missingFraction.dataSource());
        assertTrue(missingFractionResult.issues().stream()
                .anyMatch(s -> s.contains("refresh_token_session.used_at") && s.contains("Tipe kolom tidak cocok")));
    }

    @Test
    void checkBacktickIdentifiersMatchUnquotedIdentifiersWithoutWeakeningExpressions() throws Exception {
        assertEquals(DatabaseSchemaValidator.normalizeCheck("`harga` >= 0"),
                DatabaseSchemaValidator.normalizeCheck("harga >= 0"));
        assertNotEquals(DatabaseSchemaValidator.normalizeCheck("`harga` >= 0"),
                DatabaseSchemaValidator.normalizeCheck("harga > 0"));
        assertNotEquals(DatabaseSchemaValidator.normalizeCheck("`harga` >= 0"),
                DatabaseSchemaValidator.normalizeCheck("harga >= 1"));
        assertNotEquals(DatabaseSchemaValidator.normalizeCheck("keterangan = 'a b'"),
                DatabaseSchemaValidator.normalizeCheck("keterangan = 'ab'"));
        assertNotEquals(DatabaseSchemaValidator.normalizeCheck("(harga >= 0)"),
                DatabaseSchemaValidator.normalizeCheck("harga >= 0"));

        var quoted = new JdbcFixture(true);
        quoted.checkOverrides.put("produk.chk_produk_harga", "`harga` >= 0");
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID,
                validator.inspect(quoted.dataSource()).status());

        var unquoted = new JdbcFixture(true);
        unquoted.checkOverrides.put("produk.chk_produk_harga", "harga >= 0");
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID,
                validator.inspect(unquoted.dataSource()).status());

        var different = new JdbcFixture(true);
        different.checkOverrides.put("produk.chk_produk_harga", "`harga` > 0");
        var mismatch = validator.inspect(different.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_MISMATCH, mismatch.status());
        assertTrue(mismatch.issues().contains("Definisi CHECK tidak cocok: produk.chk_produk_harga."));
    }

    @Test
    void reportsMissingTableAndWrongColumnType() throws Exception {
        var missing = new JdbcFixture(true);
        missing.tables.remove("kategori");
        var missingResult = validator.inspect(missing.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_MISMATCH, missingResult.status());
        assertTrue(missingResult.issues().stream().anyMatch(s -> s.contains("Tabel hilang: kategori")));

        var wrongType = new JdbcFixture(true);
        wrongType.overrides.put("kategori.deskripsi", new ColumnOverride("VARCHAR", 254, 0));
        var typeResult = validator.inspect(wrongType.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_MISMATCH, typeResult.status());
        assertTrue(typeResult.issues().stream().anyMatch(s -> s.contains("kategori.deskripsi")
                && s.contains("Tipe kolom tidak cocok")));
        assertTrue(wrongType.sql.stream().allMatch(DatabaseSchemaValidatorTest::isSelect));
    }

    @Test
    void distinguishesAccessDeniedFromUnavailableServer() {
        var denied = assertThrows(DatabaseSchemaValidator.InspectionException.class,
                () -> validator.inspect(failingSource(new SQLException("denied", "28000", 1045))));
        assertEquals(DatabaseSchemaValidator.ConnectionFailure.ACCESS_DENIED, denied.failure());
        assertFalse(denied.getMessage().contains("password"));

        var offline = assertThrows(DatabaseSchemaValidator.InspectionException.class,
                () -> validator.inspect(failingSource(new SQLException("offline", "08001", 2003))));
        assertEquals(DatabaseSchemaValidator.ConnectionFailure.SERVER_UNAVAILABLE, offline.failure());
    }

    @Test
    void inspectionNeverTargetsTestDatabaseOrExecutesMutation() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspect(fixture.dataSource());
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status());
        assertFalse(fixture.catalogChanges.contains("sistem_informasi_warkop_test"));
        assertTrue(fixture.sql.stream().allMatch(DatabaseSchemaValidatorTest::isSelect));
    }

    @Test
    void diagnosticPathOnlyAllowsTheDedicatedValidationDatabase() {
        assertThrows(IllegalArgumentException.class,
                () -> validator.inspectDiagnostic(failingSource(new SQLException()), DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class,
                () -> validator.inspectDiagnostic(failingSource(new SQLException()), "sistem_informasi_warkop_test"));
        assertThrows(IllegalArgumentException.class,
                () -> validator.inspectDiagnostic(failingSource(new SQLException()), "other_database"));
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), "sistem_informasi_warkop_test"));
    }

    @Test
    void provisioningDiagnosticDatabaseIsAllowlistedWithoutChangingProductionTarget() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspectDiagnostic(fixture.dataSource(),
                DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE);
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(), result.issues().toString());
        assertEquals(List.of(DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE), fixture.catalogChanges);
        assertFalse(fixture.catalogChanges.contains(DatabaseSchemaValidator.TARGET_DATABASE));
    }

    @Test
    void secondProvisioningDiagnosticDatabaseIsAllowedButProductionAndTestNamesRemainDenied() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspectDiagnostic(fixture.dataSource(),
                DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02);
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(), result.issues().toString());
        assertEquals(List.of(DatabaseSchemaValidator.PROVISIONING_DIAGNOSTIC_DATABASE_02), fixture.catalogChanges);
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), "sistem_informasi_warkop_test"));
    }

    @Test
    void mariaDbLabDatabaseIsExplicitlyAllowedWhileProductionAndTestRemainSeparate() throws Exception {
        var fixture = new JdbcFixture(true);
        var result = validator.inspectDiagnostic(fixture.dataSource(),
                DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE);
        assertEquals(DatabaseSchemaValidator.Status.SCHEMA_VALID, result.status(), result.issues().toString());
        assertEquals(List.of(DatabaseSchemaValidator.MARIADB_LAB_VALIDATION_DATABASE), fixture.catalogChanges);
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), DatabaseSchemaValidator.TARGET_DATABASE));
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), "sistem_informasi_warkop_test"));
        assertThrows(IllegalArgumentException.class, () -> validator.inspectDiagnostic(
                failingSource(new SQLException()), "warkop_mariadb_lab_validation_20261211_extra"));
    }

    private static String schemaText() throws Exception {
        try (var input = DatabaseSchemaValidatorTest.class.getResourceAsStream("/database/schema.sql")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static boolean isSelect(String sql) {
        return sql.stripLeading().toUpperCase(Locale.ROOT).startsWith("SELECT");
    }

    private static DataSource failingSource(SQLException failure) {
        return proxy(DataSource.class, (p, m, a) -> {
            if (m.getName().equals("getConnection")) throw failure;
            return defaultValue(m.getReturnType());
        });
    }

    private record ColumnOverride(String type, int size, int scale) { }

    private static final class JdbcFixture {
        private final Map<String, DatabaseSchemaValidator.TableSpec> schema =
                DatabaseSchemaValidator.parseSchema(readSchema()).tables();
        private final Set<String> tables = new LinkedHashSet<>(schema.keySet());
        private final Map<String, ColumnOverride> overrides = new HashMap<>();
        private final Map<String, Integer> informationSchemaPrecisionOverrides = new HashMap<>();
        private final Map<String, Integer> informationSchemaPrecisions = new HashMap<>();
        private final Map<String, Integer> jdbcColumnSizes = new HashMap<>();
        private final Map<String, Integer> jdbcDecimalDigits = new HashMap<>();
        private final Map<String, String> checkOverrides = new HashMap<>();
        private final List<String> sql = new ArrayList<>();
        private final List<String> catalogChanges = new ArrayList<>();
        private final boolean databaseExists;
        private boolean readOnly;
        private String catalog;

        private JdbcFixture(boolean databaseExists) {
            this.databaseExists = databaseExists;
            schema.values().forEach(table -> table.columns().values().forEach(column -> {
                if ("DATETIME".equals(column.baseType()) || "TIMESTAMP".equals(column.baseType())) {
                    String key = table.name() + "." + column.name();
                    informationSchemaPrecisions.put(key,
                            informationSchemaPrecisionOverrides.getOrDefault(key, Math.max(column.precision(), 0)));
                }
            }));
        }

        private DataSource dataSource() {
            return proxy(DataSource.class, (p, m, a) -> {
                if (m.getName().equals("getConnection")) return connection();
                return defaultValue(m.getReturnType());
            });
        }

        private Connection connection() {
            return proxy(Connection.class, (p, m, a) -> switch (m.getName()) {
                case "setReadOnly" -> { readOnly = (boolean) a[0]; yield null; }
                case "isReadOnly" -> readOnly;
                case "getMetaData" -> metadata();
                case "setCatalog" -> { catalogChanges.add((String) a[0]); if (!databaseExists) throw new SQLException("Unknown database", "42000", 1049); catalog = (String) a[0]; yield null; }
                case "getCatalog" -> catalog;
                case "prepareStatement" -> {
                    String statement = (String) a[0];
                    sql.add(statement);
                    if (!isSelect(statement)) throw new SQLException("Fixture rejects non-SELECT SQL");
                    yield preparedStatement(statement);
                }
                case "close" -> null;
                case "isClosed" -> false;
                default -> defaultValue(m.getReturnType());
            });
        }        private DatabaseMetaData metadata() {
            return proxy(DatabaseMetaData.class, (p, m, a) -> switch (m.getName()) {
                case "getCatalogs" -> rows(databaseExists
                        ? List.of(row("TABLE_CAT", DatabaseSchemaValidator.TARGET_DATABASE)) : List.of());
                case "getTables" -> rows(tables.stream().map(t -> row("TABLE_NAME", t)).toList());
                case "getColumns" -> columns((String) a[2]);
                case "getPrimaryKeys" -> primaryKeys((String) a[2]);
                case "getIndexInfo" -> indexes((String) a[2]);
                case "getImportedKeys" -> foreignKeys((String) a[2]);
                default -> defaultValue(m.getReturnType());
            });
        }

        private ResultSet columns(String tableName) {
            var table = schema.get(tableName.toLowerCase(Locale.ROOT));
            if (table == null || !tables.contains(table.name())) return rows(List.of());
            List<Map<String, Object>> values = new ArrayList<>();
            table.columns().values().forEach(c -> {
                ColumnOverride override = overrides.get(table.name() + "." + c.name());
                String type = override == null ? ("BOOLEAN".equals(c.baseType()) ? "TINYINT"
                        : c.baseType() + (c.unsigned() ? " UNSIGNED" : "")) : override.type();
                boolean temporal = "DATETIME".equals(c.baseType()) || "TIMESTAMP".equals(c.baseType());
                int size = override == null
                        ? (temporal ? (c.precision() > 0 ? 26 : 19)
                        : "BOOLEAN".equals(c.baseType()) ? 3 : Math.max(c.precision(), 0)) : override.size();
                int scale = override == null ? (temporal ? 0 : Math.max(c.scale(), 0)) : override.scale();
                String key = table.name() + "." + c.name();
                if (temporal) {
                    jdbcColumnSizes.put(key, size);
                    jdbcDecimalDigits.put(key, scale);
                    informationSchemaPrecisions.put(key, informationSchemaPrecisionOverrides.getOrDefault(
                            key, Math.max(c.precision(), 0)));
                }
                values.add(row("COLUMN_NAME", c.name(), "TYPE_NAME", type, "COLUMN_SIZE", size,
                        "DECIMAL_DIGITS", scale,
                        "NULLABLE", c.nullable() ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls,
                        "IS_AUTOINCREMENT", c.autoIncrement() ? "YES" : "NO"));
            });
            return rows(values);
        }

        private ResultSet primaryKeys(String tableName) {
            var table = schema.get(tableName.toLowerCase(Locale.ROOT));
            if (table == null || !tables.contains(table.name())) return rows(List.of());
            List<Map<String, Object>> values = new ArrayList<>();
            short seq = 1;
            for (String column : table.primaryKey()) values.add(row("COLUMN_NAME", column, "KEY_SEQ", seq++));
            return rows(values);
        }

        private ResultSet indexes(String tableName) {
            var table = schema.get(tableName.toLowerCase(Locale.ROOT));
            if (table == null || !tables.contains(table.name())) return rows(List.of());
            List<Map<String, Object>> values = new ArrayList<>();
            for (var index : table.indexes().values()) {
                short seq = 1;
                for (String column : index.columns()) {
                    values.add(row("INDEX_NAME", index.name(), "COLUMN_NAME", column,
                            "NON_UNIQUE", !index.unique(), "ORDINAL_POSITION", seq++));
                }
            }
            return rows(values);
        }

        private ResultSet foreignKeys(String tableName) {
            var table = schema.get(tableName.toLowerCase(Locale.ROOT));
            if (table == null || !tables.contains(table.name())) return rows(List.of());
            List<Map<String, Object>> values = new ArrayList<>();
            for (var fk : table.foreignKeys().values()) {
                for (int i = 0; i < fk.columns().size(); i++) {
                    values.add(row("FK_NAME", fk.name(), "PKTABLE_NAME", fk.referencedTable(),
                            "FKCOLUMN_NAME", fk.columns().get(i), "PKCOLUMN_NAME", fk.referencedColumns().get(i),
                            "KEY_SEQ", (short) (i + 1), "UPDATE_RULE", rule(fk.updateRule()),
                            "DELETE_RULE", rule(fk.deleteRule())));
                }
            }
            return rows(values);
        }

        private PreparedStatement preparedStatement(String statement) {
            return proxy(PreparedStatement.class, (p, m, a) -> switch (m.getName()) {
                case "executeQuery" -> {
                    List<Map<String, Object>> values = new ArrayList<>();
                    if (statement.contains("DATETIME_PRECISION")) {
                        informationSchemaPrecisions.forEach((key, precision) -> {
                            int separator = key.indexOf('.');
                            values.add(row("TABLE_NAME", key.substring(0, separator),
                                    "COLUMN_NAME", key.substring(separator + 1), "DATETIME_PRECISION",
                                    informationSchemaPrecisionOverrides.getOrDefault(key, precision)));
                        });
                    } else {
                        schema.values().forEach(t -> t.checks().forEach((name, clause) ->
                                values.add(row("TABLE_NAME", t.name(), "CONSTRAINT_NAME", name,
                                        "CHECK_CLAUSE", checkOverrides.getOrDefault(t.name() + "." + name, clause)))));
                    }
                    yield rows(values);
                }
                case "setString", "close" -> null;
                default -> defaultValue(m.getReturnType());
            });
        }

        private static int rule(String rule) {
            return switch (rule) {
                case "CASCADE" -> DatabaseMetaData.importedKeyCascade;
                case "RESTRICT" -> DatabaseMetaData.importedKeyRestrict;
                default -> DatabaseMetaData.importedKeyNoAction;
            };
        }

        private static String readSchema() {
            try (var input = DatabaseSchemaValidatorTest.class.getResourceAsStream("/database/schema.sql")) {
                if (input == null) throw new IllegalStateException("Schema resource missing.");
                return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        }
    }

    private static ResultSet rows(List<Map<String, Object>> values) {
        int[] index = {-1};
        return proxy(ResultSet.class, (p, m, a) -> switch (m.getName()) {
            case "next" -> ++index[0] < values.size();
            case "close" -> null;
            case "getString" -> {
                Object value = values.get(index[0]).get(String.valueOf(a[0]));
                yield value == null ? null : String.valueOf(value);
            }
            case "getObject" -> values.get(index[0]).get(String.valueOf(a[0]));
            case "getInt" -> values.get(index[0]).get(a[0]) instanceof Number n ? n.intValue() : 0;
            case "getShort" -> values.get(index[0]).get(a[0]) instanceof Number n ? n.shortValue() : 0;
            case "getBoolean" -> {
                Object value = values.get(index[0]).get(a[0]);
                yield value instanceof Boolean b ? b : value instanceof Number n && n.intValue() != 0;
            }
            default -> defaultValue(m.getReturnType());
        });
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == char.class) return '\0';
        return null;
    }
}
