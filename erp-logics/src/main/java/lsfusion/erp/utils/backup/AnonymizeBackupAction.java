package lsfusion.erp.utils.backup;

import com.google.common.base.Throwables;
import lsfusion.base.col.MapFact;
import lsfusion.base.col.interfaces.immutable.ImMap;
import lsfusion.base.col.interfaces.immutable.ImOrderMap;
import lsfusion.base.col.interfaces.immutable.ImRevMap;
import lsfusion.erp.utils.backup.AnonymizeConfig.*;
import lsfusion.server.data.expr.key.KeyExpr;
import lsfusion.server.data.query.build.QueryBuilder;
import lsfusion.server.data.sql.exception.SQLHandledException;
import lsfusion.server.data.value.DataObject;
import lsfusion.server.data.value.ObjectValue;
import lsfusion.server.language.ScriptingErrorLog;
import lsfusion.server.language.ScriptingLogicsModule;
import lsfusion.server.logics.action.controller.context.ExecutionContext;
import lsfusion.server.logics.classes.ValueClass;
import lsfusion.server.logics.classes.user.ConcreteCustomClass;
import lsfusion.server.logics.property.classes.ClassPropertyInterface;
import lsfusion.server.physics.dev.integration.internal.to.InternalAction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class AnonymizeBackupAction extends InternalAction {
    private static final Object TARGET_PATH_LOCK = new Object();
    private static final int MAX_BACKUP_FILE_LEN = 200;
    private static final int MAX_BACKUP_NAME_LEN = 100;

    private final ClassPropertyInterface backupInterface;

    public AnonymizeBackupAction(ScriptingLogicsModule LM, ValueClass... classes) {
        super(LM, classes);
        Iterator<ClassPropertyInterface> i = interfaces.iterator();
        backupInterface = i.next();
    }

    @Override
    protected void executeInternal(ExecutionContext<ClassPropertyInterface> context) throws SQLException, SQLHandledException {
        try {
            DataObject sourceBackupObject = context.getDataKeyValue(backupInterface);
            String sourceFileStr = trimToNull((String) findProperty("Backup.file[Backup]").read(context, sourceBackupObject));
            if (sourceFileStr == null) {
                context.messageError("У выбранной резервной копии не указан путь к файлу.");
                return;
            }
            Path sourcePath = Paths.get(sourceFileStr);
            if (!Files.exists(sourcePath)) {
                context.messageError("Файл или каталог резервной копии не найден: " + sourcePath);
                return;
            }

            AnonymizeConfig config = loadConfig(context);
            if (config == null) {
                return;
            }
            if (config.tablePlans.isEmpty()) {
                context.messageError("Не задано ни одного правила обезличивания (таблицы/колонки). Заполните правила на вкладке «Обезличивание ПД».");
                return;
            }

            String targetDirStr = trimToNull((String) findProperty("anonymizeDir[]").read(context));
            List<DataObject> excludedTableObjects = loadExcludedTableObjects(context, sourceBackupObject);

            Path targetPath;
            Path targetLogPath;
            AnonymizeReport report;
            int attempt = 0;
            while (true) {
                synchronized (TARGET_PATH_LOCK) {
                    targetPath = buildTargetPath(sourcePath, targetDirStr);
                    targetLogPath = Paths.get(targetPath.toString() + ".log");
                }
                if (targetPath.toString().length() > MAX_BACKUP_FILE_LEN || targetLogPath.toString().length() > MAX_BACKUP_FILE_LEN) {
                    context.messageError("Путь к обезличенной копии превышает 200 символов (ограничение поля Backup.file / fileLog): " + targetLogPath);
                    return;
                }
                if (targetPath.getFileName().toString().length() > MAX_BACKUP_NAME_LEN) {
                    context.messageError("Имя файла обезличенной копии превышает 100 символов (ограничение поля Backup.name): " + targetPath.getFileName());
                    return;
                }
                try {
                    report = PgDumpArchive.anonymize(sourcePath, targetPath, config);
                    break;
                } catch (FileAlreadyExistsException e) {
                    if (++attempt >= 5) {
                        throw e;
                    }
                }
            }
            String reportText = report.formatLog().replace("\u0000", "");
            Files.write(targetLogPath, reportText.getBytes(StandardCharsets.UTF_8));

            boolean isMultithread = Files.isDirectory(targetPath);
            boolean srcPartial = findProperty("Backup.partial[Backup]").read(context, sourceBackupObject) != null;
            boolean isPartial = srcPartial || report.excludedTablesCount > 0 || !excludedTableObjects.isEmpty();

            try (ExecutionContext.NewSession newContext = context.newSession()) {
                DataObject newBackup = newContext.addObject((ConcreteCustomClass) findClass("Backup.Backup"));
                LocalDateTime now = LocalDateTime.now();
                findProperty("Backup.date[Backup]").change(now.toLocalDate(), newContext, newBackup);
                findProperty("Backup.time[Backup]").change(now.toLocalTime(), newContext, newBackup);
                findProperty("Backup.file[Backup]").change(targetPath.toString(), newContext, newBackup);
                findProperty("Backup.name[Backup]").change(targetPath.getFileName().toString(), newContext, newBackup);
                findProperty("Backup.fileLog[Backup]").change(targetLogPath.toString(), newContext, newBackup);
                findProperty("Backup.isMultithread[Backup]").change(isMultithread ? true : null, newContext, newBackup);
                findProperty("Backup.partial[Backup]").change(isPartial ? true : null, newContext, newBackup);
                findProperty("Backup.log[Backup]").change(reportText, newContext, newBackup);
                findProperty("anonymized[Backup]").change(true, newContext, newBackup);
                findProperty("sourceBackup[Backup]").change(sourceBackupObject, newContext, newBackup);
                for (DataObject tblObj : excludedTableObjects) {
                    findProperty("Backup.exclude[Backup, Table]").change(true, newContext, newBackup, tblObj);
                }
                newContext.apply();
            }

            context.messageSuccess(
                    String.format("Обезличенная копия создана: %s\nОбезличено таблиц: %d, очищено: %d, скопировано без изменений: %d, время: %d с.",
                            targetPath.getFileName(),
                            report.anonymizedTablesCount,
                            report.excludedTablesCount,
                            report.copiedTablesCount,
                            report.durationMs / 1000),
                    "Обезличивание завершено");
        } catch (Exception e) {
            throw Throwables.propagate(e);
        }
    }

    private AnonymizeConfig loadConfig(ExecutionContext<ClassPropertyInterface> context)
            throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {

        String keepLoginsStr = trimToNull((String) findProperty("keepLogins[]").read(context));
        Set<String> keepLogins = new LinkedHashSet<>();
        if (keepLoginsStr == null) {
            keepLogins.add("admin");
        } else {
            for (String part : keepLoginsStr.split("[,;\\s]+")) {
                if (!part.trim().isEmpty()) {
                    keepLogins.add(part.trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        boolean resetAdminPwd = findProperty("resetAdminPassword[]").read(context) != null;
        String replacementPwdHash = null;
        if (resetAdminPwd) {
            replacementPwdHash = trimToNull((String) findProperty("adminPasswordHash[]").read(context));
            if (replacementPwdHash == null) {
                context.messageError("Для сброса пароля сохранённых логинов необходимо задать новый пароль (или отключить флаг сброса пароля).");
                return null;
            }
        }

        boolean useHardLinks = findProperty("useHardLinks[]").read(context) != null;
        Integer threadsObj = (Integer) findProperty("anonymizeThreadCount[]").read(context);
        int threads = (threadsObj != null && threadsObj > 0) ? threadsObj : 4;
        String zstdPath = trimToNull((String) findProperty("zstdPath[]").read(context));
        String loginColSid = trimToNull((String) findProperty("loginColumnSid[]").read(context));

        Map<String, RowFilter> rowFilters = loadRowFilters(context);
        Set<String> excludedTables = loadExcludedTables(context);
        Map<String, Map<String, ColumnRule>> columnRulesByTable = loadColumnRules(context, rowFilters);
        if (columnRulesByTable == null) {
            return null;
        }

        Map<String, TablePlan> tablePlans = new LinkedHashMap<>();
        Set<String> allTables = new LinkedHashSet<>();
        allTables.addAll(excludedTables);
        allTables.addAll(columnRulesByTable.keySet());

        for (String tbl : allTables) {
            boolean exclude = excludedTables.contains(tbl);
            Map<String, ColumnRule> rules = columnRulesByTable.getOrDefault(tbl, Collections.emptyMap());
            tablePlans.put(tbl, new TablePlan(tbl, exclude, rules));
        }

        return new AnonymizeConfig(tablePlans, rowFilters, keepLogins, replacementPwdHash, useHardLinks, threads, zstdPath, loginColSid);
    }

    private Map<String, RowFilter> loadRowFilters(ExecutionContext<ClassPropertyInterface> context)
            throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Map<String, RowFilter> filters = new LinkedHashMap<>();

        KeyExpr fExpr = new KeyExpr("AnonymizeFilter");
        ImRevMap<Object, KeyExpr> keys = MapFact.singletonRev("AnonymizeFilter", fExpr);
        QueryBuilder<Object, Object> q = new QueryBuilder<>(keys);
        q.addProperty("sid", findProperty("sid[AnonymizeFilter]").getExpr(context.getModifier(), fExpr));
        q.addProperty("name", findProperty("name[AnonymizeFilter]").getExpr(context.getModifier(), fExpr));
        q.addProperty("sourceTable", findProperty("sidSourceTable[AnonymizeFilter]").getExpr(context.getModifier(), fExpr));
        q.addProperty("column", findProperty("sidColumn[AnonymizeFilter]").getExpr(context.getModifier(), fExpr));
        q.addProperty("matchValues", findProperty("matchValues[AnonymizeFilter]").getExpr(context.getModifier(), fExpr));
        q.and(findProperty("sid[AnonymizeFilter]").getExpr(context.getModifier(), fExpr).getWhere());
        q.and(findProperty("sidSourceTable[AnonymizeFilter]").getExpr(context.getModifier(), fExpr).getWhere());
        q.and(findProperty("sidColumn[AnonymizeFilter]").getExpr(context.getModifier(), fExpr).getWhere());
        q.and(findProperty("matchValues[AnonymizeFilter]").getExpr(context.getModifier(), fExpr).getWhere());

        ImOrderMap<ImMap<Object, Object>, ImMap<Object, Object>> res = q.execute(context.getSession());
        for (ImMap<Object, Object> row : res.values()) {
            String sid = trimToNull((String) row.get("sid"));
            String name = trimToNull((String) row.get("name"));
            String srcTable = trimToNull((String) row.get("sourceTable"));
            String col = trimToNull((String) row.get("column"));
            String matchStr = trimToNull((String) row.get("matchValues"));
            if (sid == null || srcTable == null || col == null || matchStr == null) {
                continue;
            }
            Set<String> vals = new HashSet<>();
            for (String v : matchStr.split("[,;\\s]+")) {
                if (!v.trim().isEmpty()) {
                    vals.add(v.trim());
                }
            }
            if (!vals.isEmpty()) {
                filters.put(sid, new RowFilter(sid, name != null ? name : sid, srcTable, col, vals));
            }
        }
        return filters;
    }

    private Set<String> loadExcludedTables(ExecutionContext<ClassPropertyInterface> context)
            throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Set<String> excluded = new LinkedHashSet<>();

        KeyExpr tExpr = new KeyExpr("Table");
        ImRevMap<Object, KeyExpr> keys = MapFact.singletonRev("Table", tExpr);
        QueryBuilder<Object, Object> q = new QueryBuilder<>(keys);
        q.addProperty("sid", findProperty("Reflection.sid[Table]").getExpr(context.getModifier(), tExpr));
        q.and(findProperty("excludeAnonymize[Table]").getExpr(context.getModifier(), tExpr).getWhere());

        ImOrderMap<ImMap<Object, Object>, ImMap<Object, Object>> res = q.execute(context.getSession());
        for (ImMap<Object, Object> row : res.values()) {
            String sid = trimToNull((String) row.get("sid"));
            if (sid != null) {
                excluded.add(sid.toLowerCase(Locale.ROOT));
            }
        }
        return excluded;
    }

    private List<DataObject> loadExcludedTableObjects(ExecutionContext<ClassPropertyInterface> context, DataObject sourceBackupObject)
            throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        List<DataObject> result = new ArrayList<>();

        KeyExpr tExpr = new KeyExpr("Table");
        ImRevMap<Object, KeyExpr> keys = MapFact.singletonRev("Table", tExpr);
        QueryBuilder<Object, Object> q = new QueryBuilder<>(keys);
        q.and(findProperty("Backup.exclude[Backup, Table]").getExpr(context.getModifier(), sourceBackupObject.getExpr(), tExpr).getWhere()
                .or(findProperty("excludeAnonymize[Table]").getExpr(context.getModifier(), tExpr).getWhere()));

        ImOrderMap<ImMap<Object, DataObject>, ImMap<Object, ObjectValue>> res = q.executeClasses(context.getSession());
        for (ImMap<Object, DataObject> keyRow : res.keyIt()) {
            result.add(keyRow.get("Table"));
        }
        return result;
    }

    private Map<String, Map<String, ColumnRule>> loadColumnRules(ExecutionContext<ClassPropertyInterface> context,
                                                                 Map<String, RowFilter> rowFilters)
            throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Map<String, Map<String, ColumnRule>> result = new LinkedHashMap<>();

        KeyExpr tcExpr = new KeyExpr("TableColumn");
        ImRevMap<Object, KeyExpr> keys = MapFact.singletonRev("TableColumn", tcExpr);
        QueryBuilder<Object, Object> q = new QueryBuilder<>(keys);
        q.addProperty("sidTable", findProperty("Reflection.sidTable[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("sidCol", findProperty("Reflection.sid[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("retType", findProperty("Reflection.return[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("modeSid", findProperty("sidAnonymizeMode[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("prefix", findProperty("anonymizePrefix[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("filterObj", findProperty("anonymizeFilter[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.addProperty("filterSid", findProperty("sidAnonymizeFilter[TableColumn]").getExpr(context.getModifier(), tcExpr));
        q.and(findProperty("anonymizeMode[TableColumn]").getExpr(context.getModifier(), tcExpr).getWhere());

        ImOrderMap<ImMap<Object, Object>, ImMap<Object, Object>> res = q.execute(context.getSession());
        for (ImMap<Object, Object> row : res.values()) {
            String sidTable = trimToNull((String) row.get("sidTable"));
            String sidCol = trimToNull((String) row.get("sidCol"));
            String retType = trimToNull((String) row.get("retType"));
            String modeSid = trimToNull((String) row.get("modeSid"));
            String prefix = (String) row.get("prefix");
            Object filterObj = row.get("filterObj");
            String filterSid = trimToNull((String) row.get("filterSid"));

            if (sidTable == null || sidCol == null || modeSid == null) {
                continue;
            }
            Mode mode = parseMode(modeSid);
            if (mode == null) {
                continue;
            }
            if (filterObj != null && (filterSid == null || !rowFilters.containsKey(filterSid))) {
                context.messageError("У колонки " + sidTable + "." + sidCol
                        + " выбран некорректный или неполностью заполненный фильтр строк. Проверьте вкладку «Фильтры строк».");
                return null;
            }

            String tblLower = sidTable.toLowerCase(Locale.ROOT);
            String colLower = sidCol.toLowerCase(Locale.ROOT);
            int maxLen = AnonymizeConfig.parseMaxLength(retType);
            boolean isDateTime = AnonymizeConfig.isDateTimeType(retType);

            ColumnRule rule = new ColumnRule(colLower, mode, prefix, maxLen, filterSid, isDateTime);
            result.computeIfAbsent(tblLower, k -> new LinkedHashMap<>()).put(colLower, rule);
        }
        return result;
    }

    private static Mode parseMode(String sid) {
        switch (sid) {
            case "pseudonym": return Mode.PSEUDONYM;
            case "name": return Mode.NAME;
            case "phone": return Mode.PHONE;
            case "email": return Mode.EMAIL;
            case "passport": return Mode.PASSPORT;
            case "login": return Mode.LOGIN;
            case "password": return Mode.PASSWORD;
            case "fixedDate": return Mode.FIXED_DATE;
            case "nullify": return Mode.NULLIFY;
            default: return null;
        }
    }

    private static Path buildTargetPath(Path sourcePath, String targetDirStr) throws IOException {
        Path parentDir;
        if (targetDirStr != null) {
            parentDir = Paths.get(targetDirStr);
            Files.createDirectories(parentDir);
        } else {
            parentDir = sourcePath.getParent();
            if (parentDir == null) {
                parentDir = Paths.get(".");
            }
        }

        String srcName = sourcePath.getFileName().toString();
        String base;
        String ext;
        if (srcName.endsWith(".backup")) {
            base = srcName.substring(0, srcName.length() - ".backup".length());
            ext = ".backup";
        } else if (Files.isRegularFile(sourcePath) && srcName.contains(".")) {
            int dot = srcName.lastIndexOf('.');
            base = srcName.substring(0, dot);
            ext = srcName.substring(dot);
        } else {
            base = srcName;
            ext = "";
        }

        Path candidate = parentDir.resolve(base + "_anon" + ext);
        if (!targetOrPartExists(candidate)) {
            return candidate;
        }
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        candidate = parentDir.resolve(base + "_anon_" + ts + ext);
        int idx = 2;
        while (targetOrPartExists(candidate)) {
            candidate = parentDir.resolve(base + "_anon_" + ts + "_" + idx + ext);
            idx++;
        }
        return candidate;
    }

    private static boolean targetOrPartExists(Path candidate) {
        Path part = candidate.resolveSibling(candidate.getFileName().toString() + ".part");
        return Files.exists(candidate) || Files.exists(part);
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
