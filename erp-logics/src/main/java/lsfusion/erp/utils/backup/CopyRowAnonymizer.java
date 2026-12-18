package lsfusion.erp.utils.backup;

import lsfusion.erp.utils.backup.AnonymizeConfig.*;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Streaming transformer for PostgreSQL COPY TEXT format (tab-delimited, \N = NULL, \. = EOF).
 */
public class CopyRowAnonymizer {

    private static final String NULL_TOKEN = "\\N";
    private static final String END_MARKER = "\\.";

    /**
     * First pass for row filters: collects key0 values from a COPY stream where discriminatorColumn matches any value in filter.matchValues.
     */
    public static Map<String, Set<String>> collectFilterKeys(InputStream in,
                                                             List<String> copyColumns,
                                                             List<RowFilter> filtersForTable) throws IOException {
        return collectFilterKeys(in, copyColumns, filtersForTable, StandardCharsets.UTF_8);
    }

    public static Map<String, Set<String>> collectFilterKeys(InputStream in,
                                                             List<String> copyColumns,
                                                             List<RowFilter> filtersForTable,
                                                             Charset charset) throws IOException {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        int keyIdx = findColumnIndex(copyColumns, "key0");
        if (keyIdx < 0) {
            String tbl = filtersForTable.isEmpty() ? "<unknown>" : filtersForTable.get(0).sourceTable;
            throw new IOException("Key column 'key0' not found in COPY statement for filter source table '" + tbl + "'");
        }
        int[] discIdx = new int[filtersForTable.size()];
        for (int i = 0; i < filtersForTable.size(); i++) {
            RowFilter f = filtersForTable.get(i);
            result.put(f.id, new HashSet<>());
            discIdx[i] = findColumnIndex(copyColumns, f.discriminatorColumn);
            if (discIdx[i] < 0) {
                throw new IOException("Discriminator column '" + f.discriminatorColumn + "' not found in COPY statement for filter source table '"
                        + f.sourceTable + "' (filter '" + f.id + "')");
            }
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, charset), 65536);
        String line;
        while ((line = reader.readLine()) != null) {
            if (END_MARKER.equals(line)) {
                break;
            }
            String[] fields = splitCopyRow(line, copyColumns.size());
            if (keyIdx >= fields.length) {
                continue;
            }
            String keyVal = fields[keyIdx];
            if (NULL_TOKEN.equals(keyVal)) {
                continue;
            }
            for (int i = 0; i < filtersForTable.size(); i++) {
                int idx = discIdx[i];
                if (idx < fields.length) {
                    String raw = fields[idx];
                    if (!NULL_TOKEN.equals(raw)) {
                        String val = unescapeCopyValue(raw).trim();
                        if (filtersForTable.get(i).matchValues.contains(val)) {
                            result.get(filtersForTable.get(i).id).add(keyVal);
                        }
                    }
                }
            }
        }
        return result;
    }

    /**
     * Streams a COPY TEXT input stream to output stream, anonymizing configured columns in-place.
     */
    public static TableStats transformStream(InputStream in,
                                             OutputStream out,
                                             String tableName,
                                             List<String> copyColumns,
                                             TablePlan plan,
                                             AnonymizeConfig config,
                                             Map<String, Set<String>> resolvedFilterKeys) throws IOException {
        return transformStream(in, out, tableName, copyColumns, plan, config, resolvedFilterKeys, StandardCharsets.UTF_8);
    }

    public static TableStats transformStream(InputStream in,
                                             OutputStream out,
                                             String tableName,
                                             List<String> copyColumns,
                                             TablePlan plan,
                                             AnonymizeConfig config,
                                             Map<String, Set<String>> resolvedFilterKeys,
                                             Charset charset) throws IOException {
        int colCount = copyColumns.size();
        int key0Idx = findColumnIndex(copyColumns, "key0");
        int keyIdx = key0Idx >= 0 ? key0Idx : findKeyColumnIndex(copyColumns);
        int loginIdx = findLoginColumnIndex(copyColumns, plan, config);

        ColumnRule[] rulesByPos = new ColumnRule[colCount];
        long[] countsByPos = new long[colCount];
        Set<String> matchedCols = new HashSet<>();

        for (int i = 0; i < colCount; i++) {
            ColumnRule rule = plan.columnRules.get(copyColumns.get(i));
            if (rule != null) {
                if (rule.filterId != null) {
                    if (key0Idx < 0) {
                        throw new IOException("Key column 'key0' not found in COPY statement for filtered table '" + tableName + "'");
                    }
                    if (!resolvedFilterKeys.containsKey(rule.filterId)) {
                        throw new IOException("Row filter '" + rule.filterId + "' was not resolved before transforming table '" + tableName + "'");
                    }
                }
                rulesByPos[i] = rule;
                matchedCols.add(copyColumns.get(i));
            }
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, charset), 65536);
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, charset), 65536);

        long rowNum = 0;
        boolean sawEndMarker = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if (END_MARKER.equals(line)) {
                writer.write(END_MARKER);
                writer.write('\n');
                sawEndMarker = true;
                break;
            }
            rowNum++;
            String[] fields = splitCopyRow(line, colCount);
            String rowId = (keyIdx >= 0 && keyIdx < fields.length && !NULL_TOKEN.equals(fields[keyIdx]))
                    ? fields[keyIdx]
                    : String.valueOf(rowNum);

            boolean isKeepLoginRow = false;
            if (loginIdx >= 0 && loginIdx < fields.length && !NULL_TOKEN.equals(fields[loginIdx])) {
                String loginVal = unescapeCopyValue(fields[loginIdx]).trim().toLowerCase(Locale.ROOT);
                isKeepLoginRow = config.keepLoginsLower.contains(loginVal);
            }

            for (int i = 0; i < fields.length && i < colCount; i++) {
                ColumnRule rule = rulesByPos[i];
                if (rule == null) {
                    continue;
                }
                if (rule.filterId != null) {
                    Set<String> allowed = resolvedFilterKeys.get(rule.filterId);
                    if (allowed == null || !allowed.contains(rowId)) {
                        continue;
                    }
                }
                String orig = fields[i];
                String replaced = applyRule(orig, rowId, rule, isKeepLoginRow, config);
                if (!orig.equals(replaced)) {
                    fields[i] = replaced;
                    countsByPos[i]++;
                }
            }

            for (int i = 0; i < fields.length; i++) {
                if (i > 0) {
                    writer.write('\t');
                }
                writer.write(fields[i]);
            }
            writer.write('\n');
        }

        // Copy any trailing lines after \. verbatim (normally empty)
        if (sawEndMarker) {
            while ((line = reader.readLine()) != null) {
                writer.write(line);
                writer.write('\n');
            }
        }
        writer.flush();

        TableStats stats = new TableStats(tableName, false, rowNum);
        for (int i = 0; i < colCount; i++) {
            if (rulesByPos[i] != null) {
                stats.columnMaskedCounts.put(copyColumns.get(i), countsByPos[i]);
            }
        }
        for (String expectedCol : plan.columnRules.keySet()) {
            if (!matchedCols.contains(expectedCol)) {
                stats.missingColumns.add(expectedCol);
            }
        }
        return stats;
    }

    /**
     * Writes an empty valid COPY data payload (just terminator line "\.\n").
     */
    public static void writeEmptyCopyData(OutputStream out) throws IOException {
        out.write("\\.\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static String applyRule(String rawCopyVal,
                            String rowId,
                            ColumnRule rule,
                            boolean isKeepLoginRow,
                            AnonymizeConfig config) {
        if (rule.mode == Mode.PASSWORD) {
            if (isKeepLoginRow) {
                if (config.replacementAdminPasswordHash != null) {
                    return escapeCopyValue(fitLength(config.replacementAdminPasswordHash, rule.maxLength, false));
                }
                return rawCopyVal;
            }
            return NULL_TOKEN;
        }

        if (NULL_TOKEN.equals(rawCopyVal)) {
            return NULL_TOKEN;
        }

        switch (rule.mode) {
            case NULLIFY:
                return NULL_TOKEN;

            case LOGIN: {
                String unescaped = unescapeCopyValue(rawCopyVal).trim().toLowerCase(Locale.ROOT);
                if (config.keepLoginsLower.contains(unescaped)) {
                    return rawCopyVal;
                }
                String prefix = rule.prefix != null ? rule.prefix : "user_";
                return escapeCopyValue(buildIdValue(prefix, rowId, rule.maxLength));
            }

            case NAME: {
                String prefix = rule.prefix != null ? rule.prefix : "ФИО_";
                return escapeCopyValue(buildIdValue(prefix, rowId, rule.maxLength));
            }

            case PSEUDONYM: {
                String prefix = rule.prefix != null ? rule.prefix : "ПД_";
                return escapeCopyValue(buildIdValue(prefix, rowId, rule.maxLength));
            }

            case PHONE: {
                String digits = extractDigitsOrHash(rowId, 9);
                String prefix = rule.prefix != null ? rule.prefix : "+000";
                String candidate = prefix + digits;
                return escapeCopyValue(fitLength(candidate, rule.maxLength, true));
            }

            case EMAIL: {
                String prefix = rule.prefix != null ? rule.prefix : "u";
                String suffix = "@anon.local";
                String candidate = prefix + sanitizeId(rowId) + suffix;
                if (rule.maxLength > 0 && candidate.length() > rule.maxLength) {
                    int avail = rule.maxLength - suffix.length();
                    if (avail >= 1) {
                        candidate = buildIdValue(prefix, sanitizeId(rowId), avail) + suffix;
                    } else {
                        candidate = fitLength(candidate, rule.maxLength, false);
                    }
                }
                return escapeCopyValue(candidate);
            }

            case PASSPORT: {
                String prefix = rule.prefix != null ? rule.prefix : "P";
                return escapeCopyValue(buildIdValue(prefix, sanitizeId(rowId), rule.maxLength));
            }

            case FIXED_DATE: {
                if (rule.isDateTime || rawCopyVal.contains(":")) {
                    return "1970-01-01 00:00:00";
                }
                return "1970-01-01";
            }

            default:
                return rawCopyVal;
        }
    }

    /**
     * Builds prefix + id fitting maxLength while preserving the trailing (most-unique) part of id.
     */
    static String buildIdValue(String prefix, String id, int maxLength) {
        String full = prefix + id;
        if (maxLength <= 0 || full.length() <= maxLength) {
            return full;
        }
        if (id.length() >= maxLength) {
            return id.substring(id.length() - maxLength);
        }
        int keepPrefix = maxLength - id.length();
        return prefix.substring(0, keepPrefix) + id;
    }

    private static String fitLength(String value, int maxLength, boolean keepTail) {
        if (maxLength <= 0 || value.length() <= maxLength) {
            return value;
        }
        return keepTail ? value.substring(value.length() - maxLength) : value.substring(0, maxLength);
    }

    private static String sanitizeId(String id) {
        StringBuilder sb = new StringBuilder(id.length());
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : String.valueOf(Math.abs(id.hashCode()));
    }

    private static String extractDigitsOrHash(String id, int len) {
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.length() == 0) {
            digits.append(Math.abs((long) id.hashCode()));
        }
        while (digits.length() < len) {
            digits.insert(0, '0');
        }
        if (digits.length() > len) {
            return digits.substring(digits.length() - len);
        }
        return digits.toString();
    }

    private static int findKeyColumnIndex(List<String> copyColumns) {
        for (int i = 0; i < copyColumns.size(); i++) {
            if ("key0".equals(copyColumns.get(i))) {
                return i;
            }
        }
        return copyColumns.isEmpty() ? -1 : 0;
    }

    private static int findColumnIndex(List<String> copyColumns, String colLower) {
        for (int i = 0; i < copyColumns.size(); i++) {
            if (colLower.equals(copyColumns.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int findLoginColumnIndex(List<String> copyColumns, TablePlan plan, AnonymizeConfig config) {
        for (int i = 0; i < copyColumns.size(); i++) {
            ColumnRule r = plan.columnRules.get(copyColumns.get(i));
            if (r != null && r.mode == Mode.LOGIN) {
                return i;
            }
        }
        // Also recognize Authentication.login[CustomUser] column (from Reflection) even if login itself isn't anonymized
        String loginCol = config.loginColumnName;
        if (loginCol != null) {
            for (int i = 0; i < copyColumns.size(); i++) {
                if (loginCol.equals(copyColumns.get(i))) {
                    return i;
                }
            }
        }
        return -1;
    }

    static String[] splitCopyRow(String line, int expectedCols) {
        List<String> parts = new ArrayList<>(Math.max(expectedCols, 8));
        int start = 0;
        int len = line.length();
        for (int i = 0; i < len; i++) {
            if (line.charAt(i) == '\t') {
                parts.add(line.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(line.substring(start));
        return parts.toArray(new String[0]);
    }

    static String unescapeCopyValue(String raw) {
        if (raw.indexOf('\\') < 0) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char n = raw.charAt(++i);
                switch (n) {
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'v': sb.append('\u000B'); break;
                    case '\\': sb.append('\\'); break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String escapeCopyValue(String val) {
        StringBuilder sb = new StringBuilder(val.length());
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\t': sb.append("\\t"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default: sb.append(c); break;
            }
        }
        return sb.toString();
    }
}
