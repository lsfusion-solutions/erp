package lsfusion.erp.utils.backup;

import java.util.*;

public class AnonymizeConfig {

    public enum Mode {
        PSEUDONYM,
        NAME,
        PHONE,
        EMAIL,
        PASSPORT,
        LOGIN,
        PASSWORD,
        FIXED_DATE,
        NULLIFY
    }

    public static class ColumnRule {
        public final String columnName; // lowercase
        public final Mode mode;
        public final String prefix; // optional custom prefix
        public final int maxLength; // <= 0 means unlimited
        public final String filterId; // optional RowFilter id
        public final boolean isDateTime;

        public ColumnRule(String columnName, Mode mode, String prefix, int maxLength, String filterId, boolean isDateTime) {
            this.columnName = columnName.toLowerCase(Locale.ROOT);
            this.mode = mode;
            this.prefix = (prefix != null && !prefix.isEmpty()) ? prefix : null;
            this.maxLength = maxLength;
            this.filterId = (filterId != null && !filterId.isEmpty()) ? filterId : null;
            this.isDateTime = isDateTime;
        }
    }

    public static class RowFilter {
        public final String id;
        public final String name;
        public final String sourceTable; // lowercase
        public final String discriminatorColumn; // lowercase
        public final Set<String> matchValues;

        public RowFilter(String id, String name, String sourceTable, String discriminatorColumn, Set<String> matchValues) {
            this.id = id;
            this.name = name;
            this.sourceTable = sourceTable.toLowerCase(Locale.ROOT);
            this.discriminatorColumn = discriminatorColumn.toLowerCase(Locale.ROOT);
            this.matchValues = Collections.unmodifiableSet(new HashSet<>(matchValues));
        }
    }

    public static class TablePlan {
        public final String tableName; // lowercase
        public final boolean excludeData;
        public final Map<String, ColumnRule> columnRules; // lowercase column -> rule

        public TablePlan(String tableName, boolean excludeData, Map<String, ColumnRule> columnRules) {
            this.tableName = tableName.toLowerCase(Locale.ROOT);
            this.excludeData = excludeData;
            this.columnRules = Collections.unmodifiableMap(new LinkedHashMap<>(columnRules));
        }
    }

    public final Map<String, TablePlan> tablePlans; // lowercase table -> plan
    public final Map<String, RowFilter> rowFilters; // filterId -> filter
    public final Set<String> keepLoginsLower;
    public final String replacementAdminPasswordHash; // nullable -> leave admin password untouched
    public final boolean useHardLinks;
    public final int threads;
    public final String zstdExecutable;
    public final String loginColumnName; // lowercase DB column name of Authentication.login[CustomUser]

    public AnonymizeConfig(Map<String, TablePlan> tablePlans,
                           Map<String, RowFilter> rowFilters,
                           Set<String> keepLoginsLower,
                           String replacementAdminPasswordHash,
                           boolean useHardLinks,
                           int threads,
                           String zstdExecutable) {
        this(tablePlans, rowFilters, keepLoginsLower, replacementAdminPasswordHash, useHardLinks, threads, zstdExecutable, null);
    }

    public AnonymizeConfig(Map<String, TablePlan> tablePlans,
                           Map<String, RowFilter> rowFilters,
                           Set<String> keepLoginsLower,
                           String replacementAdminPasswordHash,
                           boolean useHardLinks,
                           int threads,
                           String zstdExecutable,
                           String loginColumnName) {
        this.tablePlans = Collections.unmodifiableMap(new LinkedHashMap<>(tablePlans));
        this.rowFilters = Collections.unmodifiableMap(new LinkedHashMap<>(rowFilters));
        Set<String> kl = new HashSet<>();
        if (keepLoginsLower != null) {
            for (String s : keepLoginsLower) {
                if (s != null && !s.trim().isEmpty()) {
                    kl.add(s.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.keepLoginsLower = Collections.unmodifiableSet(kl);
        this.replacementAdminPasswordHash = replacementAdminPasswordHash;
        this.useHardLinks = useHardLinks;
        this.threads = Math.max(1, threads);
        this.zstdExecutable = (zstdExecutable != null && !zstdExecutable.trim().isEmpty()) ? zstdExecutable.trim() : "zstd";
        this.loginColumnName = (loginColumnName != null && !loginColumnName.trim().isEmpty())
                ? loginColumnName.trim().toLowerCase(Locale.ROOT)
                : "authentication_login_customuser";
    }

    public Set<String> getUsedFilterIds() {
        Set<String> used = new LinkedHashSet<>();
        for (TablePlan plan : tablePlans.values()) {
            if (!plan.excludeData) {
                for (ColumnRule rule : plan.columnRules.values()) {
                    if (rule.filterId != null) {
                        used.add(rule.filterId);
                    }
                }
            }
        }
        return used;
    }

    public static int parseMaxLength(String returnType) {
        if (returnType == null) {
            return 0;
        }
        // Reflection.return uses e.g. ISTRING_100, STRING_255, BPSTRING_10; also support [100]
        int idx = returnType.lastIndexOf('_');
        if (idx > 0 && idx < returnType.length() - 1) {
            String tail = returnType.substring(idx + 1);
            try {
                return Integer.parseInt(tail);
            } catch (NumberFormatException ignored) {
            }
        }
        int lb = returnType.indexOf('[');
        int rb = returnType.indexOf(']');
        if (lb > 0 && rb > lb + 1) {
            String inside = returnType.substring(lb + 1, rb);
            int comma = inside.indexOf(',');
            if (comma > 0) {
                inside = inside.substring(0, comma);
            }
            try {
                return Integer.parseInt(inside.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    public static boolean isDateTimeType(String returnType) {
        if (returnType == null) {
            return false;
        }
        String u = returnType.trim().toUpperCase(Locale.ROOT);
        return u.equals("DATETIME") || u.equals("ZDATETIME") || u.equals("TIMESTAMP") || u.startsWith("TIMESTAMP ");
    }

    public static class TableStats {
        public final String tableName;
        public final boolean excluded;
        public final long rowsRead;
        public final Map<String, Long> columnMaskedCounts = new LinkedHashMap<>();
        public final List<String> missingColumns = new ArrayList<>();

        public TableStats(String tableName, boolean excluded, long rowsRead) {
            this.tableName = tableName;
            this.excluded = excluded;
            this.rowsRead = rowsRead;
        }
    }

    public static class AnonymizeReport {
        public String sourcePath;
        public String targetPath;
        public String formatDescription;
        public String compressionDescription;
        public String encodingDescription;
        public long durationMs;
        public int totalTablesInDump;
        public int excludedTablesCount;
        public int anonymizedTablesCount;
        public int copiedTablesCount;
        public int hardLinkedFilesCount;
        public final Map<String, Integer> filterMatchCounts = new LinkedHashMap<>();
        public final List<TableStats> tableStats = Collections.synchronizedList(new ArrayList<>());
        public final List<String> warnings = Collections.synchronizedList(new ArrayList<>());

        public String formatLog() {
            StringBuilder sb = new StringBuilder();
            sb.append("# anonymized backup\n");
            sb.append("Source: ").append(sourcePath).append('\n');
            sb.append("Target: ").append(targetPath).append('\n');
            sb.append("Format: ").append(formatDescription)
              .append(", compression: ").append(compressionDescription);
            if (encodingDescription != null && !encodingDescription.isEmpty()) {
                sb.append(", encoding: ").append(encodingDescription);
            }
            sb.append('\n');
            sb.append("Duration: ").append(durationMs / 1000).append(" s (").append(durationMs).append(" ms)\n");
            sb.append("Tables in dump: ").append(totalTablesInDump)
              .append(", anonymized: ").append(anonymizedTablesCount)
              .append(", excluded: ").append(excludedTablesCount)
              .append(", copied as-is: ").append(copiedTablesCount);
            if (hardLinkedFilesCount > 0) {
                sb.append(" (hardlinked files: ").append(hardLinkedFilesCount).append(')');
            }
            sb.append("\n\n");

            if (!filterMatchCounts.isEmpty()) {
                sb.append("--- Row filters ---\n");
                for (Map.Entry<String, Integer> e : filterMatchCounts.entrySet()) {
                    sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append(" matching keys\n");
                }
                sb.append('\n');
            }

            List<TableStats> sorted = new ArrayList<>(tableStats);
            sorted.sort(Comparator.comparing(s -> s.tableName));

            sb.append("--- Excluded tables (data cleared) ---\n");
            boolean anyExcluded = false;
            for (TableStats st : sorted) {
                if (st.excluded) {
                    anyExcluded = true;
                    sb.append("  ").append(st.tableName).append('\n');
                }
            }
            if (!anyExcluded) {
                sb.append("  (none)\n");
            }
            sb.append('\n');

            sb.append("--- Anonymized tables & columns ---\n");
            boolean anyAnon = false;
            for (TableStats st : sorted) {
                if (!st.excluded) {
                    anyAnon = true;
                    sb.append("  ").append(st.tableName).append(" (rows: ").append(st.rowsRead).append("):\n");
                    for (Map.Entry<String, Long> ce : st.columnMaskedCounts.entrySet()) {
                        sb.append("    - ").append(ce.getKey()).append(": ").append(ce.getValue()).append(" values modified\n");
                    }
                    for (String missing : st.missingColumns) {
                        sb.append("    ! column not found in dump COPY statement: ").append(missing).append('\n');
                    }
                }
            }
            if (!anyAnon) {
                sb.append("  (none)\n");
            }

            if (!warnings.isEmpty()) {
                sb.append("\n--- Warnings ---\n");
                for (String w : warnings) {
                    sb.append("  ! ").append(w).append('\n');
                }
            }
            return sb.toString();
        }
    }
}
