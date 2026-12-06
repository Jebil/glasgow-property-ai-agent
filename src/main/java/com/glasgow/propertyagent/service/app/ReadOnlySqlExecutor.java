package com.glasgow.propertyagent.service.app;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Gives the chat assistant read-only access to the whole PostgreSQL database.
 *
 * Defence in depth (a prompt is not a security boundary):
 *  1. {@link #validate(String)} accepts exactly one SELECT/WITH statement and rejects write/DDL/admin keywords
 *     and dangerous functions.
 *  2. The statement runs on a connection marked read-only (PostgreSQL BEGIN READ ONLY), so even a validation
 *     miss cannot modify data; the transaction is always rolled back.
 *  3. A statement timeout and a row cap bound the cost; large cell values are truncated.
 */
@Component
public class ReadOnlySqlExecutor {

    private static final Logger log = LoggerFactory.getLogger(ReadOnlySqlExecutor.class);

    private static final Pattern FORBIDDEN = Pattern.compile(
        "\\b(insert|update|delete|drop|alter|create|truncate|grant|revoke|copy|call|execute|vacuum|analyze|"
            + "refresh|reindex|cluster|lock|listen|notify|set|reset|do|merge|comment|security|discard|"
            + "pg_read_file|pg_read_binary_file|pg_ls_\\w*|pg_sleep\\w*|lo_\\w*|dblink\\w*|"
            + "pg_advisory_\\w*|pg_try_advisory_\\w*|pg_rotate_logfile|pg_logfile_rotate|"
            + "(?:database|table|query|cursor|schema)_to_xml\\w*|"
            + "set_config|pg_terminate_backend|pg_cancel_backend|pg_reload_conf|pg_stat_file)\\b");

    private static final Set<String> PRIVATE_OR_SYSTEM_TABLES = Set.of(
        "app_users",
        "user_property_state",
        "user_property_comments",
        "user_preferences",
        "user_saved_stations",
        "scrape_job_requests",
        "scrape_coverage_envelopes",
        "user_scrape_schedules",
        "flyway_schema_history",
        "information_schema",
        "pg_catalog"
    );

    private static final Pattern RESTRICTED_TABLE_PATTERN = Pattern.compile(
        "\\b(app_users|user_property_state|user_property_comments|user_preferences|"
            + "user_saved_stations|scrape_job_requests|scrape_coverage_envelopes|"
            + "user_scrape_schedules|flyway_schema_history|information_schema|pg_catalog)\\b");

    public record QueryResult(List<String> columns, List<List<Object>> rows, boolean truncated, long elapsedMs) {}

    private final DataSource dataSource;
    private final int maxRows;
    private final int timeoutMs;
    private final int maxCellChars;
    private volatile String cachedSchema;
    private volatile long cachedSchemaAt;

    @Autowired
    public ReadOnlySqlExecutor(
            JdbcTemplate jdbcTemplate,
            @Value("${property-agent.chat.sql-max-rows:100}") int maxRows,
            @Value("${property-agent.chat.sql-timeout-ms:8000}") int timeoutMs,
            @Value("${property-agent.chat.sql-max-cell-chars:400}") int maxCellChars) {
        this.dataSource = jdbcTemplate != null ? jdbcTemplate.getDataSource() : null;
        this.maxRows = Math.max(1, maxRows);
        this.timeoutMs = Math.max(500, timeoutMs);
        this.maxCellChars = Math.max(50, maxCellChars);
    }

    public boolean isAvailable() {
        return dataSource != null;
    }

    /**
     * Validates and normalises the SQL using a single-pass lexer so comments inside string literals
     * cannot corrupt quote boundaries and dollar-quoted strings are rejected.
     * Throws IllegalArgumentException with a model-readable reason on violation.
     */
    public static String validate(String sql) {
        if (sql == null || sql.isBlank()) throw new IllegalArgumentException("SQL is empty");
        String trimmed = sql.trim();

        StringBuilder cleanedSql = new StringBuilder(trimmed.length());
        StringBuilder codeOnly = new StringBuilder(trimmed.length());

        int len = trimmed.length();
        int i = 0;
        while (i < len) {
            char ch = trimmed.charAt(i);
            char next = (i + 1 < len) ? trimmed.charAt(i + 1) : '\0';

            // 1. Line comment (-- ...) outside quotes
            if (ch == '-' && next == '-') {
                i += 2;
                while (i < len && trimmed.charAt(i) != '\n' && trimmed.charAt(i) != '\r') {
                    i++;
                }
                cleanedSql.append(' ');
                codeOnly.append(' ');
                continue;
            }

            // 2. Nested block comment (/* /* ... */ */) outside quotes (PostgreSQL supports nesting)
            if (ch == '/' && next == '*') {
                i += 2;
                int depth = 1;
                while (i < len && depth > 0) {
                    char c = trimmed.charAt(i);
                    char cNext = (i + 1 < len) ? trimmed.charAt(i + 1) : '\0';
                    if (c == '/' && cNext == '*') {
                        depth++;
                        i += 2;
                    } else if (c == '*' && cNext == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                if (depth > 0) {
                    throw new IllegalArgumentException("Unclosed block comment in SQL");
                }
                cleanedSql.append(' ');
                codeOnly.append(' ');
                continue;
            }

            // 3a. Reject PostgreSQL E'...' / U&'...' escape string literals outside quotes
            char prev = (i > 0) ? trimmed.charAt(i - 1) : '\0';
            boolean prevIsIdent = Character.isLetterOrDigit(prev) || prev == '_';
            if (!prevIsIdent && (ch == 'E' || ch == 'e') && next == '\'') {
                throw new IllegalArgumentException("Escape string literals (E'...') are not allowed in read-only queries");
            }
            if (!prevIsIdent && (ch == 'U' || ch == 'u') && next == '&' && i + 2 < len
                    && (trimmed.charAt(i + 2) == '\'' || trimmed.charAt(i + 2) == '"')) {
                throw new IllegalArgumentException("Unicode escape literals/identifiers (U&'...' / U&\"...\") are not allowed in read-only queries");
            }

            // 3b. Single-quoted string literal ('...' with '' escapes)
            if (ch == '\'') {
                cleanedSql.append(ch);
                codeOnly.append("''");
                i++;
                boolean closed = false;
                while (i < len) {
                    char c = trimmed.charAt(i);
                    cleanedSql.append(c);
                    if (c == '\'') {
                        if (i + 1 < len && trimmed.charAt(i + 1) == '\'') {
                            cleanedSql.append('\'');
                            i += 2;
                            continue;
                        }
                        i++;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new IllegalArgumentException("Unclosed string literal in SQL");
                }
                continue;
            }

            // 4. Double-quoted identifier ("..." with "" escapes) — preserve identifier words in codeOnly so quoted dangerous functions cannot bypass FORBIDDEN
            if (ch == '"') {
                cleanedSql.append(ch);
                codeOnly.append(' ');
                i++;
                boolean closed = false;
                while (i < len) {
                    char c = trimmed.charAt(i);
                    cleanedSql.append(c);
                    if (c == '"') {
                        if (i + 1 < len && trimmed.charAt(i + 1) == '"') {
                            cleanedSql.append('"');
                            codeOnly.append('"');
                            i += 2;
                            continue;
                        }
                        i++;
                        closed = true;
                        break;
                    }
                    codeOnly.append(c);
                    i++;
                }
                codeOnly.append(' ');
                if (!closed) {
                    throw new IllegalArgumentException("Unclosed double-quoted identifier in SQL");
                }
                continue;
            }

            // 5. Reject PostgreSQL dollar-quoted strings ($$ or $tag$) outside quotes
            if (ch == '$' && (next == '$' || Character.isLetter(next) || next == '_')) {
                throw new IllegalArgumentException("Dollar-quoted strings are not allowed in read-only queries");
            }

            cleanedSql.append(ch);
            codeOnly.append(ch);
            i++;
        }

        String s = cleanedSql.toString().trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        if (s.isEmpty()) throw new IllegalArgumentException("SQL is empty");

        String code = codeOnly.toString().trim();
        while (code.endsWith(";")) {
            code = code.substring(0, code.length() - 1).trim();
        }
        code = code.toLowerCase(Locale.ROOT);
        if (code.contains(";")) throw new IllegalArgumentException("Only a single statement is allowed (no ';')");
        if (!(code.startsWith("select") || code.startsWith("with"))) {
            throw new IllegalArgumentException("Only SELECT queries (optionally starting with WITH) are allowed");
        }
        java.util.regex.Matcher m = FORBIDDEN.matcher(code);
        if (m.find()) throw new IllegalArgumentException("Forbidden keyword/function in read-only query: " + m.group(1));
        java.util.regex.Matcher restricted = RESTRICTED_TABLE_PATTERN.matcher(code);
        if (restricted.find()) {
            throw new IllegalArgumentException("Access to restricted or private table is not allowed: " + restricted.group(1));
        }
        return s;
    }

    public QueryResult execute(String rawSql) throws Exception {
        if (dataSource == null) throw new IllegalStateException("Database unavailable");
        final String sql;
        try {
            sql = validate(rawSql);
        } catch (IllegalArgumentException rejected) {
            log.warn("Read-only SQL rejected ({}): {}", rejected.getMessage(), compactSql(rawSql));
            throw rejected;
        }
        long start = System.currentTimeMillis();
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            boolean oldReadOnly = c.isReadOnly();
            try {
                c.setReadOnly(true);        // must precede setAutoCommit(false): pgjdbc then issues BEGIN READ ONLY
                c.setAutoCommit(false);
                try (Statement st = c.createStatement()) {
                    st.execute("SET TRANSACTION READ ONLY");
                    st.execute("SET LOCAL statement_timeout = " + timeoutMs);
                    st.setFetchSize(maxRows + 1);
                    st.setMaxRows(maxRows + 1);
                    try (ResultSet rs = st.executeQuery(sql)) {
                        QueryResult result = readResult(rs, start);
                        log.info("Read-only SQL executed in {}ms (rows={}, truncated={}): {}",
                            result.elapsedMs(), result.rows().size(), result.truncated(), compactSql(sql));
                        return result;
                    }
                }
            } finally {
                try { c.rollback(); } catch (Exception ex) { log.debug("Read-only rollback notice: {}", ex.getMessage()); }
                try { c.setAutoCommit(oldAutoCommit); } catch (Exception ex) { log.debug("Connection autoCommit restore notice: {}", ex.getMessage()); }
                try { c.setReadOnly(oldReadOnly); } catch (Exception ex) { log.debug("Connection readOnly restore notice: {}", ex.getMessage()); }
            }
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("Read-only SQL failed after {}ms ({}): {}", elapsed, e.getMessage(), compactSql(sql));
            throw e;
        }
    }

    private static String compactSql(String sql) {
        if (sql == null) return "";
        String single = sql.replaceAll("\\s+", " ").trim();
        return single.length() > 240 ? single.substring(0, 240) + "…" : single;
    }

    private QueryResult readResult(ResultSet rs, long start) throws Exception {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        List<String> cols = new ArrayList<>();
        for (int i = 1; i <= n; i++) cols.add(md.getColumnLabel(i));
        List<List<Object>> rows = new ArrayList<>();
        boolean truncated = false;
        while (rs.next()) {
            if (rows.size() >= maxRows) { truncated = true; break; }
            List<Object> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) row.add(cell(rs.getObject(i)));
            rows.add(row);
        }
        return new QueryResult(cols, rows, truncated, System.currentTimeMillis() - start);
    }

    private Object cell(Object v) {
        if (v == null || v instanceof Number || v instanceof Boolean) return v;
        String s = v instanceof byte[] b ? "<" + b.length + " bytes>" : String.valueOf(v);
        return s.length() > maxCellChars ? s.substring(0, maxCellChars) + "…[truncated]" : s;
    }

    /** Compact schema description for the model's system prompt (cached for 10 minutes). */
    public String describeSchema() {
        long now = System.currentTimeMillis();
        String cached = cachedSchema;
        if (cached != null && now - cachedSchemaAt < 600_000L) return cached;
        if (dataSource == null) return "(database unavailable)";
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            Map<String, List<String>> tables = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery("""
                SELECT table_name, column_name, data_type, udt_name
                FROM information_schema.columns
                WHERE table_schema = 'public'
                ORDER BY table_name, ordinal_position
                """)) {
                while (rs.next()) {
                    String type = "USER-DEFINED".equals(rs.getString("data_type")) ? rs.getString("udt_name") : rs.getString("data_type");
                    tables.computeIfAbsent(rs.getString("table_name"), k -> new ArrayList<>())
                        .add(rs.getString("column_name") + " " + type);
                }
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, List<String>> e : tables.entrySet()) {
                if (PRIVATE_OR_SYSTEM_TABLES.contains(e.getKey().toLowerCase(Locale.ROOT))) continue;
                sb.append("- ").append(e.getKey()).append("(").append(String.join(", ", e.getValue())).append(")");
                try (ResultSet rs = st.executeQuery("SELECT count(*) FROM \"" + e.getKey().replace("\"", "") + "\"")) {
                    if (rs.next()) sb.append("  -- ").append(rs.getLong(1)).append(" rows");
                } catch (Exception ex) { log.debug("Schema row count skipped for {}: {}", e.getKey(), ex.getMessage()); }
                sb.append('\n');
            }
            if (tables.containsKey("indexed_properties")) {
                try (ResultSet rs = st.executeQuery("SELECT DISTINCT property_type FROM indexed_properties WHERE property_type IS NOT NULL LIMIT 12")) {
                    List<String> vals = new ArrayList<>();
                    while (rs.next()) vals.add(rs.getString(1));
                    if (!vals.isEmpty()) sb.append("indexed_properties.property_type values: ").append(vals).append('\n');
                } catch (Exception ex) { log.debug("Schema sample property_type values skipped: {}", ex.getMessage()); }
            }
            cachedSchema = sb.toString();
            cachedSchemaAt = now;
            return cachedSchema;
        } catch (Exception e) {
            log.warn("Could not introspect schema for chat assistant: {}", e.getMessage());
            return "(schema unavailable: " + e.getMessage() + ")";
        }
    }
}
