package com.acme.mas;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import picocli.CommandLine;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

@CommandLine.Command(
        name = "mas9-source-readiness",
        mixinStandardHelpOptions = true,
        version = "1.0.0",
        description = "MAS9 source-only readiness checker (Maximo 7.6.x assessed against MAS9 source prerequisites).",
        sortOptions = false
)
public class Mas9SourceReadinessApp implements Callable<Integer> {

    // IBM Manage upgrade allowed starting points (per IBM migration guide)
    private static final Set<String> ALLOWED_SOURCE_VERSIONS = Set.of("7.6.0.10", "7.6.1.2", "7.6.1.3");

    enum RAG { GREEN, AMBER, RED }
    enum Severity { OK, WARN, ERROR }
    enum DbType { AUTO, ORACLE, DB2, SQLSERVER, UNKNOWN }

    record Finding(Severity severity, String category, String message, Object details) {
        static Finding ok(String c, String m) { return new Finding(Severity.OK, c, m, null); }
        static Finding warn(String c, String m) { return new Finding(Severity.WARN, c, m, null); }
        static Finding warn(String c, String m, Object d) { return new Finding(Severity.WARN, c, m, d); }
        static Finding err(String c, String m) { return new Finding(Severity.ERROR, c, m, null); }
        static Finding err(String c, String m, Object d) { return new Finding(Severity.ERROR, c, m, d); }
    }

    static final class Dialect {
        final DbType dbType;
        Dialect(DbType t) { this.dbType = t; }

        String selectOneFromTable(String tableQ) {
            return switch (dbType) {
                case SQLSERVER -> "SELECT TOP 1 1 AS one FROM " + tableQ;
                case DB2      -> "SELECT 1 AS one FROM " + tableQ + " FETCH FIRST 1 ROWS ONLY";
                case ORACLE   -> "SELECT 1 AS one FROM " + tableQ + " WHERE ROWNUM = 1";
                default       -> "SELECT 1 AS one FROM " + tableQ; // best-effort
            };
        }

        String tableExistsSql(String tableName, String schema) {
            String schemaFilter = schemaFilter(schema);
            return switch (dbType) {
                case SQLSERVER -> "SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE UPPER(TABLE_NAME)=UPPER('" + tableName + "')" + schemaFilter;
                case DB2       -> "SELECT 1 FROM SYSCAT.TABLES WHERE UPPER(TABNAME)=UPPER('" + tableName + "')" + schemaFilter;
                case ORACLE    -> "SELECT 1 FROM ALL_TABLES WHERE UPPER(TABLE_NAME)=UPPER('" + tableName + "')" + schemaFilter;
                default        -> "SELECT 1"; // unknown: can't trust catalog
            };
        }

        String schemaFilter(String schema) {
            if (schema == null || schema.isBlank()) return "";
            String s = schema.toUpperCase(Locale.ROOT);
            return switch (dbType) {
                case SQLSERVER -> " AND UPPER(TABLE_SCHEMA)=UPPER('" + s + "')";
                case DB2       -> " AND UPPER(TABSCHEMA)=UPPER('" + s + "')";
                case ORACLE    -> " AND UPPER(OWNER)=UPPER('" + s + "')";
                default        -> "";
            };
        }
    }

    // ---------- CLI options ----------
    @CommandLine.Option(names = "--jdbc-url", required = true, description = "JDBC URL to Maximo database.")
    private String jdbcUrl;

    @CommandLine.Option(names = "--user", required = true, description = "DB username (read-only recommended).")
    private String user;

    @CommandLine.Option(names = "--password", required = true, interactive = true,
            description = "DB password (interactive prompt recommended).")
    private String password;

    @CommandLine.Option(names = "--db-type", defaultValue = "AUTO",
            description = "DB type: ${COMPLETION-CANDIDATES}. Default: ${DEFAULT-VALUE}")
    private DbType dbType;

    @CommandLine.Option(names = "--expected-db-type",
            description = "Optional enforcement of DB platform continuity: ${COMPLETION-CANDIDATES}")
    private DbType expectedDbType;

    @CommandLine.Option(names = "--schema", description = "Optional schema/owner for Maximo tables (e.g., MAXIMO or dbo).")
    private String schema;

    @CommandLine.Option(names = "--os", defaultValue = "auto",
            description = "OS metadata (evidence only): auto|windows|linux|aix. Default: ${DEFAULT-VALUE}")
    private String os;

    @CommandLine.Option(names = "--app-server", defaultValue = "auto",
            description = "App server metadata (evidence only): auto|websphere|weblogic|tomcat|other. Default: ${DEFAULT-VALUE}")
    private String appServer;

    @CommandLine.Option(names = "--smp-dir", description = "SMP root directory path (optional evidence).")
    private String smpDir;

    @CommandLine.Option(names = "--maximo-dir", description = "Maximo directory path (optional evidence).")
    private String maximoDir;

    @CommandLine.Option(names = "--properties-file", description = "Path to maximo.properties (optional evidence).")
    private String propertiesFile;

    @CommandLine.Option(names = "--out",
            description = "Output JSON report path. Default: mas9_source_readiness_<timestamp>.json")
    private String out;

    // ---------- Jackson ----------
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);

    public static void main(String[] args) {
        int exitCode = new CommandLine(new Mas9SourceReadinessApp()).execute(args);
        System.exit(exitCode);
    }

    @Override
    public Integer call() throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("timestamp_utc", Instant.now().toString());
        report.put("tool", Map.of("name", "mas9_source_readiness", "mode", "source_only", "version", "java-1.0"));
        report.put("host", Map.of(
                "hostname", safeHostName(),
                "os", System.getProperty("os.name"),
                "java", System.getProperty("java.version")
        ));

        report.put("inputs", Map.of(
                "jdbc_url_redacted", redactSecrets(jdbcUrl),
                "user", user,
                "db_type", String.valueOf(dbType),
                "expected_db_type", expectedDbType == null ? null : String.valueOf(expectedDbType),
                "schema", schema,
                "os", os,
                "app_server", appServer,
                "smp_dir", smpDir,
                "maximo_dir", maximoDir,
                "properties_file", propertiesFile
        ));

        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("paths", Map.of(
                "smp_dir", fileStat(smpDir),
                "maximo_dir", fileStat(maximoDir),
                "properties_file", fileStat(propertiesFile)
        ));
        evidence.put("java_check", javaVersionEvidence());
        evidence.put("maximo_properties_hints", maximoPropertiesHints(propertiesFile));
        report.put("evidence", evidence);

        List<Finding> findings = new ArrayList<>();
        Map<String, Object> checks = new LinkedHashMap<>();
        report.put("checks", checks);

        // DB connect + checks
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);

        try (Connection conn = DriverManager.getConnection(jdbcUrl, props)) {
            DatabaseMetaData md = conn.getMetaData();

            checks.put("db_connection", Map.of(
                    "ok", true,
                    "dbms_name", md.getDatabaseProductName(),
                    "dbms_version", md.getDatabaseProductVersion(),
                    "driver_name", md.getDriverName(),
                    "driver_version", md.getDriverVersion()
            ));

            DbType detected = detectDbType(conn);
            DbType effective = (dbType == DbType.AUTO) ? detected : dbType;
            checks.put("db_platform", Map.of("detected", detected.toString(), "effective", effective.toString()));

            Dialect dialect = new Dialect(effective == DbType.UNKNOWN ? DbType.SQLSERVER : effective);

            if (effective == DbType.UNKNOWN) {
                findings.add(Finding.warn("DATABASE", "DB type could not be detected; specify --db-type explicitly."));
            } else {
                findings.add(Finding.ok("DATABASE", "DB platform in use: " + effective));
            }

            if (expectedDbType != null && expectedDbType != DbType.UNKNOWN) {
                if (effective != expectedDbType) {
                    findings.add(Finding.err("DATABASE",
                            "DB platform mismatch: expected " + expectedDbType + ", detected " + effective +
                                    ". DB platform changes are not supported in Manage upgrade."));
                } else {
                    findings.add(Finding.ok("DATABASE", "DB platform matches expected: " + expectedDbType));
                }
            }

            // Core tables existence/readability
            String[] coreTables = {"MAXVARS", "MAXPROP", "MAXOBJECT", "MAXATTRIBUTE"};
            List<Map<String, Object>> existence = new ArrayList<>();
            List<Map<String, Object>> readability = new ArrayList<>();

            for (String t : coreTables) {
                // existence (catalog)
                try {
                    boolean ex = sqlExists(conn, dialect.tableExistsSql(t, schema));
                    existence.add(Map.of("table", t, "exists", ex));
                } catch (SQLException e) {
                    existence.add(Map.of("table", t, "exists", null, "error", e.getMessage()));
                }

                // readability
                String tableQ = qualify(schema, t);
                try {
                    execQuery(conn, dialect.selectOneFromTable(tableQ));
                    readability.add(Map.of("table", t, "select_ok", true));
                } catch (SQLException e) {
                    readability.add(Map.of("table", t, "select_ok", false, "error", e.getMessage()));
                }
            }

            checks.put("db_core_table_existence", existence);
            checks.put("db_core_table_readability", readability);

            boolean anyUnreadable = readability.stream().anyMatch(r -> Boolean.FALSE.equals(r.get("select_ok")));
            if (anyUnreadable) {
                findings.add(Finding.err("DATABASE", "Cannot read core Maximo tables (permissions/schema).", readability));
            } else {
                findings.add(Finding.ok("DATABASE", "Core Maximo tables readable via provided connection."));
            }

            // Version hints
            List<Map<String, String>> versionHints = new ArrayList<>();
            String[] candidates = {"MAXIMO_VERSION", "VERSION", "PRODUCTVERSION", "APPVERSION", "SMPVERSION", "DBVERSION"};

            for (String k : candidates) {
                try {
                    String v = scalarString(conn,
                            "SELECT value FROM " + qualify(schema, "MAXVARS") +
                                    " WHERE UPPER(varname)=UPPER('" + k + "')");
                    if (v != null && !v.isBlank()) versionHints.add(Map.of("varname", k, "value", v));
                } catch (SQLException ignored) { }
            }
            checks.put("source_version_hints", versionHints);

            boolean allowedHit = versionHints.stream()
                    .map(m -> m.getOrDefault("value", ""))
                    .anyMatch(val -> ALLOWED_SOURCE_VERSIONS.stream().anyMatch(val::contains));

            if (!versionHints.isEmpty() && allowedHit) {
                findings.add(Finding.ok("SOURCE_VERSION",
                        "Source appears to be on an allowed starting version for Manage upgrade (7.6.0.10 / 7.6.1.2 / 7.6.1.3)."));
            } else if (!versionHints.isEmpty()) {
                findings.add(Finding.warn("SOURCE_VERSION",
                        "Version hints found but did not clearly match allowed starting versions; verify patch level."));
            } else {
                findings.add(Finding.warn("SOURCE_VERSION",
                        "Could not confirm source version from MAXVARS; verify patch level manually."));
            }

            findings.add(Finding.ok("REPORTING",
                    "Reporting readiness should be verified (BIRT/report exports). If not on 7.6.1.3, confirm reporting upgrade tasks during migration."));

        } catch (SQLException e) {
            checks.put("db_connection", Map.of("ok", false, "error", e.getMessage()));
            findings.add(Finding.err("DATABASE", "Cannot connect to Maximo DB via JDBC: " + e.getMessage()));
        }

        // RAG
        RAG rag = ragFromFindings(findings);
        report.put("rag", Map.of("overall", rag.toString()));

        // findings -> JSON
        List<Map<String, Object>> findingOut = new ArrayList<>();
        for (Finding f : findings) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("severity", f.severity().toString());
            o.put("category", f.category());
            o.put("message", f.message());
            if (f.details() != null) o.put("details", f.details());
            findingOut.add(o);
        }
        report.put("findings", findingOut);

        // write JSON
        String outPath = (out != null && !out.isBlank())
                ? out
                : "mas9_source_readiness_" + Instant.now().toString().replace(":", "").replace(".", "") + ".json";

        writeJson(outPath, report);

        // console summary
        System.out.println("\n=== MAS9 Source Readiness (Java, Jackson+picocli) ===");
        System.out.println("Overall RAG: " + rag);
        System.out.println("Report: " + outPath + "\n");
        for (Finding f : findings) {
            System.out.println("[" + f.severity() + "] " + f.category() + ": " + f.message());
        }

        return (rag == RAG.GREEN) ? 0 : (rag == RAG.AMBER ? 1 : 2);
    }

    // ---------- helpers ----------
    static Map<String, Object> fileStat(String path) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("path", path);
        if (path == null) {
            o.put("exists", false);
            o.put("reason", "not provided");
            return o;
        }
        Path p = Paths.get(path);
        o.put("exists", Files.exists(p));
        o.put("is_dir", Files.isDirectory(p));
        o.put("is_file", Files.isRegularFile(p));
        try {
            if (Files.isRegularFile(p)) o.put("size_bytes", Files.size(p));
        } catch (IOException ignored) {}
        return o;
    }

    static Map<String, Object> javaVersionEvidence() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("ok", false);
        try {
            Process p = new ProcessBuilder("java", "-version").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            int rc = p.waitFor();
            o.put("rc", rc);
            o.put("output", out);
            o.put("ok", rc == 0);
        } catch (Exception e) {
            o.put("error", e.toString());
        }
        return o;
    }

    static Map<String, Object> maximoPropertiesHints(String propertiesFile) {
        Map<String, Object> hints = new LinkedHashMap<>();
        if (propertiesFile == null) return hints;
        try {
            if (!Files.exists(Paths.get(propertiesFile))) return hints;
            String txt = Files.readString(Paths.get(propertiesFile), StandardCharsets.UTF_8);
            Map<String, String> props = parseProperties(txt);
            hints.put("mxe.db.url_present", props.containsKey("mxe.db.url"));
            hints.put("mxe.db.user_present", props.containsKey("mxe.db.user"));
            hints.put("mxe.hostname", props.getOrDefault("mxe.hostname", ""));
            hints.put("mxe.os.name", props.getOrDefault("mxe.os.name", ""));
        } catch (Exception ignored) {}
        return hints;
    }

    static Map<String, String> parseProperties(String text) {
        Map<String, String> props = new HashMap<>();
        if (text == null) return props;
        for (String line : text.split("\\R")) {
            String ln = line.trim();
            if (ln.isEmpty() || ln.startsWith("#") || !ln.contains("=")) continue;
            int idx = ln.indexOf('=');
            props.put(ln.substring(0, idx).trim(), ln.substring(idx + 1).trim());
        }
        return props;
    }

    static String redactSecrets(String s) {
        if (s == null) return null;
        s = Pattern.compile("(password=)([^;]+)", Pattern.CASE_INSENSITIVE).matcher(s).replaceAll("$1***");
        s = Pattern.compile("(PWD=)([^;]+)", Pattern.CASE_INSENSITIVE).matcher(s).replaceAll("$1***");
        return s;
    }

    static String qualify(String schema, String table) {
        if (schema == null || schema.isBlank()) return table;
        return schema + "." + table;
    }

    static DbType detectDbType(Connection conn) {
        try {
            String name = conn.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            if (name.contains("oracle")) return DbType.ORACLE;
            if (name.contains("db2")) return DbType.DB2;
            if (name.contains("microsoft") || name.contains("sql server")) return DbType.SQLSERVER;
        } catch (SQLException ignored) {}
        return DbType.UNKNOWN;
    }

    static boolean sqlExists(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next();
        }
    }

    static void execQuery(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            // no-op
        }
    }

    static String scalarString(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                Object v = rs.getObject(1);
                return v == null ? null : v.toString();
            }
            return null;
        }
    }

    static String safeHostName() {
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (Exception e) { return "unknown"; }
    }

    static RAG ragFromFindings(List<Finding> findings) {
        boolean hasError = findings.stream().anyMatch(f -> f.severity() == Severity.ERROR);
        if (hasError) return RAG.RED;
        boolean hasWarn = findings.stream().anyMatch(f -> f.severity() == Severity.WARN);
        return hasWarn ? RAG.AMBER : RAG.GREEN;
    }

    static void writeJson(String path, Object obj) throws IOException {
        Path p = Paths.get(path);
        MAPPER.writeValue(p.toFile(), obj);
    }
}
