package lsfusion.erp.utils.backup;

import lsfusion.erp.utils.backup.AnonymizeConfig.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

import static org.junit.Assert.*;

public class PgDumpArchiveTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testCopyRowAnonymizerAllModesAndFilters() throws Exception {
        List<String> cols = Arrays.asList(
                "key0",
                "first_name",
                "last_name",
                "phone",
                "email",
                "passport",
                "birthday",
                "login",
                "password",
                "xml_file",
                "ownership"
        );

        Map<String, ColumnRule> rules = new LinkedHashMap<>();
        rules.put("first_name", new ColumnRule("first_name", Mode.NAME, "Имя_", 100, "ind", false));
        rules.put("last_name", new ColumnRule("last_name", Mode.NAME, "Фамилия_", 100, "ind", false));
        rules.put("phone", new ColumnRule("phone", Mode.PHONE, null, 20, "ind", false));
        rules.put("email", new ColumnRule("email", Mode.EMAIL, "u", 50, "ind", false));
        rules.put("passport", new ColumnRule("passport", Mode.PASSPORT, "P", 20, null, false));
        rules.put("birthday", new ColumnRule("birthday", Mode.FIXED_DATE, null, 0, null, false));
        rules.put("login", new ColumnRule("login", Mode.LOGIN, "user_", 50, null, false));
        rules.put("password", new ColumnRule("password", Mode.PASSWORD, null, 100, null, false));
        rules.put("xml_file", new ColumnRule("xml_file", Mode.NULLIFY, null, 0, null, false));

        TablePlan plan = new TablePlan("test_table", false, rules);
        RowFilter filter = new RowFilter("ind", "Only individuals", "test_table", "ownership", Collections.singleton("777"));

        AnonymizeConfig cfg = new AnonymizeConfig(
                Collections.singletonMap("test_table", plan),
                Collections.singletonMap("ind", filter),
                Collections.singleton("admin"),
                "TEST_ADMIN_HASH",
                false,
                2,
                "zstd"
        );

        String inputCopy =
                "101\tИван\tИванов\t+375291112233\tivan@mail.by\tMP1234567\t1990-05-15\tadmin\tOLD_ADMIN_HASH\t<xml>secret</xml>\t777\n" +
                "102\tПётр\tПетров\t+375294445566\tpetr@mail.by\tMP7654321\t1985-11-20\tpetrov\tPETR_HASH\t<xml>data</xml>\t777\n" +
                "103\tООО Ромашка\t\\N\t+375172000000\tinfo@romashka.by\t\\N\t\\N\t\\N\t\\N\t\\N\t999\n" +
                "\\.\n";

        Map<String, Set<String>> filterKeys = CopyRowAnonymizer.collectFilterKeys(
                new ByteArrayInputStream(inputCopy.getBytes(StandardCharsets.UTF_8)),
                cols,
                Collections.singletonList(filter)
        );
        assertEquals(new HashSet<>(Arrays.asList("101", "102")), filterKeys.get("ind"));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TableStats stats = CopyRowAnonymizer.transformStream(
                new ByteArrayInputStream(inputCopy.getBytes(StandardCharsets.UTF_8)),
                out,
                "test_table",
                cols,
                plan,
                cfg,
                filterKeys
        );

        String[] outLines = out.toString(StandardCharsets.UTF_8.name()).split("\n");
        assertEquals(4, outLines.length);
        assertEquals("\\.", outLines[3]);
        assertEquals(3, stats.rowsRead);

        // Row 101: admin login kept, password replaced with TEST_ADMIN_HASH, PD masked
        String[] r101 = outLines[0].split("\t", -1);
        assertEquals("101", r101[0]);
        assertEquals("Имя_101", r101[1]);
        assertEquals("Фамилия_101", r101[2]);
        assertEquals("+000000000101", r101[3]);
        assertEquals("u101@anon.local", r101[4]);
        assertEquals("P101", r101[5]);
        assertEquals("1970-01-01", r101[6]);
        assertEquals("admin", r101[7]);
        assertEquals("TEST_ADMIN_HASH", r101[8]);
        assertEquals("\\N", r101[9]);

        // Row 102: petrov login pseudonymized, password nullified
        String[] r102 = outLines[1].split("\t", -1);
        assertEquals("user_102", r102[7]);
        assertEquals("\\N", r102[8]);
        assertEquals("P102", r102[5]);
        assertEquals("\\N", r102[9]);

        // Row 103: ownership=999 -> filtered columns NOT touched!
        String[] r103 = outLines[2].split("\t", -1);
        assertEquals("ООО Ромашка", r103[1]);
        assertEquals("+375172000000", r103[3]);
        assertEquals("info@romashka.by", r103[4]);
    }

    @Test
    public void testMaxLengthAndTypeParsing() {
        assertEquals("P123456789", CopyRowAnonymizer.buildIdValue("P", "123456789", 10));
        assertEquals("9876543210", CopyRowAnonymizer.buildIdValue("P", "999876543210", 10));
        assertEquals("Им12345678", CopyRowAnonymizer.buildIdValue("Имя_", "12345678", 10));
        assertEquals(10, AnonymizeConfig.parseMaxLength("BPSTRING_10"));
        assertEquals(100, AnonymizeConfig.parseMaxLength("ISTRING_100"));
        assertEquals(255, AnonymizeConfig.parseMaxLength("STRING[255]"));
        assertEquals(0, AnonymizeConfig.parseMaxLength("TEXT"));

        assertTrue(AnonymizeConfig.isDateTimeType("DATETIME"));
        assertTrue(AnonymizeConfig.isDateTimeType("ZDATETIME"));
        assertFalse(AnonymizeConfig.isDateTimeType("DATE"));
        assertFalse(AnonymizeConfig.isDateTimeType("DATEINTERVAL"));
        assertFalse(AnonymizeConfig.isDateTimeType("DATETIMEINTERVAL"));
        assertFalse(AnonymizeConfig.isDateTimeType("ZDATETIMEINTERVAL"));
    }

    @Test
    public void testParseCopyColumnsWithQuotes() {
        List<String> cols = PgDumpArchive.parseCopyColumns(
                "COPY public.authentication_contact (key0, \"Mixed_Col\", authentication_firstname_contact) FROM stdin;\n");
        assertEquals(Arrays.asList("key0", "mixed_col", "authentication_firstname_contact"), cols);
    }

    @Test
    public void testAnonymizeDirectoryFormatGzip() throws Exception {
        Path srcDir = tmp.newFolder("src_fd").toPath();
        Path dstDir = tmp.getRoot().toPath().resolve("dst_fd");

        List<SynthTable> tables = sampleTables();
        writeSyntheticDirectoryDump(srcDir, tables, "UTF8", StandardCharsets.UTF_8);

        AnonymizeConfig cfg = buildSampleConfig();
        AnonymizeReport report = PgDumpArchive.anonymize(srcDir, dstDir, cfg);

        assertEquals(5, report.totalTablesInDump);
        assertEquals(3, report.anonymizedTablesCount);
        assertEquals(1, report.excludedTablesCount);
        assertEquals(1, report.copiedTablesCount);
        assertEquals("UTF8", report.encodingDescription);
        assertTrue(Files.isRegularFile(dstDir.resolve("toc.dat")));

        // Verify users table (dumpId=10 -> 10.dat.gz)
        String usersOut = readGzipString(dstDir.resolve("10.dat.gz"), StandardCharsets.UTF_8);
        assertEquals(
                "1\tadmin\tNEW_HASH\n" +
                "2\tuser_2\t\\N\n" +
                "\\.\n",
                usersOut
        );

        // Verify legalentity table (dumpId=11 -> 11.dat.gz): 501 is individual (masked), 502 is company (untouched)
        String leOut = readGzipString(dstDir.resolve("11.dat.gz"), StandardCharsets.UTF_8);
        assertEquals(
                "501\tФЛ_501\t777\n" +
                "502\tООО Вектор\t999\n" +
                "\\.\n",
                leOut
        );

        // Verify child table legalentity_addr (dumpId=12 -> 12.dat.gz): filtered via key0 from legalentity!
        String addrOut = readGzipString(dstDir.resolve("12.dat.gz"), StandardCharsets.UTF_8);
        assertEquals(
                "501\t2026-01-01\tАдрес_501\n" +
                "502\t2026-01-01\tг. Минск, ул. Ленина 1\n" +
                "\\.\n",
                addrOut
        );

        // Verify excluded audit_log (dumpId=13 -> 13.dat.gz): empty COPY data
        String auditOut = readGzipString(dstDir.resolve("13.dat.gz"), StandardCharsets.UTF_8);
        assertEquals("\\.\n", auditOut);

        // Verify untouched_items (dumpId=14 -> 14.dat.gz): copied verbatim
        String itemsOut = readGzipString(dstDir.resolve("14.dat.gz"), StandardCharsets.UTF_8);
        assertEquals("9001\tМолоко 3.2%\n\\.\n", itemsOut);
    }

    @Test
    public void testAnonymizeCustomFormatZlib() throws Exception {
        Path srcFile = tmp.getRoot().toPath().resolve("src_fc_zlib.backup");
        Path dstFile = tmp.getRoot().toPath().resolve("dst_fc_zlib.backup");

        writeSyntheticCustomDump(srcFile, sampleTables(), 1 /* COMP_GZIP (zlib) */, "UTF8", StandardCharsets.UTF_8);

        AnonymizeConfig cfg = buildSampleConfig();
        AnonymizeReport report = PgDumpArchive.anonymize(srcFile, dstFile, cfg);

        assertEquals(5, report.totalTablesInDump);
        assertEquals(3, report.anonymizedTablesCount);
        assertEquals(1, report.excludedTablesCount);
        assertEquals(1, report.copiedTablesCount);
        assertEquals("gzip", report.compressionDescription);
        assertEquals("UTF8", report.encodingDescription);

        // Re-read TOC from dstFile and verify patched dataPos offsets work with seek!
        PgDumpArchive.ArchiveHeader outHeader = PgDumpArchive.readHeaderAndToc(dstFile);
        assertEquals("UTF8", outHeader.encoding);
        Map<String, String> payloads = readAllCustomTablePayloads(dstFile, outHeader, StandardCharsets.UTF_8);

        assertEquals("1\tadmin\tNEW_HASH\n2\tuser_2\t\\N\n\\.\n", payloads.get("custom_user"));
        assertEquals("501\tФЛ_501\t777\n502\tООО Вектор\t999\n\\.\n", payloads.get("legalentity"));
        assertEquals("501\t2026-01-01\tАдрес_501\n502\t2026-01-01\tг. Минск, ул. Ленина 1\n\\.\n", payloads.get("legalentity_addr"));
        assertEquals("\\.\n", payloads.get("audit_log"));
        assertEquals("9001\tМолоко 3.2%\n\\.\n", payloads.get("untouched_items"));
    }

    @Test
    public void testAnonymizeCustomFormatUncompressedAndWin1251() throws Exception {
        Path srcFile = tmp.getRoot().toPath().resolve("src_fc_win1251.backup");
        Path dstFile = tmp.getRoot().toPath().resolve("dst_fc_win1251.backup");
        Charset win1251 = Charset.forName("windows-1251");

        writeSyntheticCustomDump(srcFile, sampleTables(), 0 /* COMP_NONE */, "WIN1251", win1251);

        AnonymizeConfig cfg = buildSampleConfig();
        AnonymizeReport report = PgDumpArchive.anonymize(srcFile, dstFile, cfg);

        assertEquals("none", report.compressionDescription);
        assertEquals("WIN1251", report.encodingDescription);

        PgDumpArchive.ArchiveHeader outHeader = PgDumpArchive.readHeaderAndToc(dstFile);
        assertEquals("WIN1251", outHeader.encoding);
        assertEquals(win1251, outHeader.charset);

        Map<String, String> payloads = readAllCustomTablePayloads(dstFile, outHeader, win1251);
        assertEquals("501\tФЛ_501\t777\n502\tООО Вектор\t999\n\\.\n", payloads.get("legalentity"));
        assertEquals("501\t2026-01-01\tАдрес_501\n502\t2026-01-01\tг. Минск, ул. Ленина 1\n\\.\n", payloads.get("legalentity_addr"));
        assertEquals("9001\tМолоко 3.2%\n\\.\n", payloads.get("untouched_items"));
    }

    @Test
    public void testPipedCustomFormatPatchesDataStateAndOffsets() throws Exception {
        Path srcFile = tmp.getRoot().toPath().resolve("src_fc_piped.backup");
        Path dstFile = tmp.getRoot().toPath().resolve("dst_fc_piped.backup");

        writeSyntheticCustomDump(srcFile, sampleTables(), 1 /* zlib */, "UTF8", StandardCharsets.UTF_8, true /* piped: dataState=1, dataPos=0 */);

        PgDumpArchive.ArchiveHeader inHeader = PgDumpArchive.readHeaderAndToc(srcFile);
        for (PgDumpArchive.TocEntry te : inHeader.entries) {
            if (te.isTableData()) {
                assertEquals(1 /* K_OFFSET_POS_NOT_SET */, te.dataState);
                assertEquals(0L, te.dataPos);
            }
        }

        PgDumpArchive.anonymize(srcFile, dstFile, buildSampleConfig());

        PgDumpArchive.ArchiveHeader outHeader = PgDumpArchive.readHeaderAndToc(dstFile);
        for (PgDumpArchive.TocEntry te : outHeader.entries) {
            if (te.isTableData()) {
                assertEquals("Patched TOC must mark dataState=K_OFFSET_POS_SET", 2, te.dataState);
                assertTrue(te.dataPos > 0);
            }
        }
        Map<String, String> payloads = readAllCustomTablePayloads(dstFile, outHeader, StandardCharsets.UTF_8);
        assertEquals("501\tФЛ_501\t777\n502\tООО Вектор\t999\n\\.\n", payloads.get("legalentity"));
        assertEquals("\\.\n", payloads.get("audit_log"));
    }

    @Test
    public void testRejectInsertsDump() throws Exception {
        Path srcFile = tmp.getRoot().toPath().resolve("src_inserts.backup");
        Path dstFile = tmp.getRoot().toPath().resolve("dst_inserts.backup");

        List<SynthTable> insertsTables = Collections.singletonList(
                new SynthTable(10, "custom_user", null /* --inserts has no COPY stmt */, "INSERT INTO public.custom_user VALUES (1, 'admin');\n")
        );
        writeSyntheticCustomDump(srcFile, insertsTables, 0, "UTF8", StandardCharsets.UTF_8, false);

        try {
            PgDumpArchive.anonymize(srcFile, dstFile, buildSampleConfig());
            fail("Expected IOException for --inserts dump");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("--inserts"));
        }
    }

    @Test
    public void testFailClosedWhenFilterSourceTableOrColumnMissing() throws Exception {
        Path srcDir = tmp.newFolder("src_missing_filter_tbl").toPath();
        Path dstDir = tmp.getRoot().toPath().resolve("dst_missing_filter_tbl");

        // Dump only has legalentity_addr (missing filter source table 'legalentity')
        List<SynthTable> partialTables = Collections.singletonList(
                new SynthTable(12, "legalentity_addr",
                        "COPY public.legalentity_addr (key0, key1, addr_col) FROM stdin;\n",
                        "501\t2026-01-01\tг. Брест\n\\.\n")
        );
        writeSyntheticDirectoryDump(srcDir, partialTables, "UTF8", StandardCharsets.UTF_8);

        try {
            PgDumpArchive.anonymize(srcDir, dstDir, buildSampleConfig());
            fail("Expected IOException when active filter source table is missing");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("legalentity"));
        }

        // Now dump has legalentity without discriminator column 'ownership_col'
        Path srcDir2 = tmp.newFolder("src_missing_disc_col").toPath();
        Path dstDir2 = tmp.getRoot().toPath().resolve("dst_missing_disc_col");
        List<SynthTable> wrongCols = Collections.singletonList(
                new SynthTable(11, "legalentity",
                        "COPY public.legalentity (key0, name_col) FROM stdin;\n",
                        "501\tИванов\n\\.\n")
        );
        writeSyntheticDirectoryDump(srcDir2, wrongCols, "UTF8", StandardCharsets.UTF_8);

        try {
            PgDumpArchive.anonymize(srcDir2, dstDir2, buildSampleConfig());
            fail("Expected IOException when filter discriminator column is missing");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("ownership_col"));
        }
    }

    @Test
    public void testUnusedFilterIgnoredAndMissingDatFileRejectedAndPartProtected() throws Exception {
        Path srcDir = tmp.newFolder("src_unused_filter").toPath();
        Path dstDir = tmp.getRoot().toPath().resolve("dst_unused_filter");

        List<SynthTable> tables = Collections.singletonList(
                new SynthTable(10, "custom_user",
                        "COPY public.custom_user (key0, login_col, pwd_col) FROM stdin;\n",
                        "1\tadmin\tOLD\n2\tpetrov\tP\n\\.\n")
        );
        writeSyntheticDirectoryDump(srcDir, tables, "UTF8", StandardCharsets.UTF_8);

        // Config has an UNUSED filter pointing to non-existent table 'ghost_table'
        Map<String, ColumnRule> userRules = new LinkedHashMap<>();
        userRules.put("login_col", new ColumnRule("login_col", Mode.LOGIN, "user_", 50, null, false));
        Map<String, TablePlan> plans = Collections.singletonMap("custom_user", new TablePlan("custom_user", false, userRules));
        RowFilter unused = new RowFilter("unusedF", "Unused", "ghost_table", "col_x", Collections.singleton("1"));
        AnonymizeConfig cfg = new AnonymizeConfig(plans, Collections.singletonMap("unusedF", unused),
                Collections.singleton("admin"), null, false, 1, "zstd", "login_col");

        // Pre-existing .part must NOT be deleted (race protection)
        Path partDir = dstDir.resolveSibling(dstDir.getFileName().toString() + ".part");
        Files.createDirectory(partDir);
        try {
            PgDumpArchive.anonymize(srcDir, dstDir, cfg);
            fail("Expected FileAlreadyExistsException when .part exists");
        } catch (FileAlreadyExistsException expected) {
            assertTrue(Files.isDirectory(partDir));
        }
        Files.delete(partDir);

        // Without .part, unused filter succeeds
        AnonymizeReport rep = PgDumpArchive.anonymize(srcDir, dstDir, cfg);
        assertEquals(1, rep.anonymizedTablesCount);

        // Missing .dat file in -Fd must fail
        Files.delete(srcDir.resolve("10.dat.gz"));
        Path dstDir2 = tmp.getRoot().toPath().resolve("dst_missing_dat");
        try {
            PgDumpArchive.anonymize(srcDir, dstDir2, cfg);
            fail("Expected IOException for missing .dat file in -Fd dump");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("10.dat"));
        }
    }

    @Test
    public void testRejectUnsupportedPgdmpVersionAndEmailMaxLen12() throws Exception {
        Path badVer = tmp.getRoot().toPath().resolve("bad_ver.backup");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write("PGDMP".getBytes(StandardCharsets.US_ASCII));
        buf.write(1);  // vmaj
        buf.write(17); // vmin = 1.17 (unsupported future)
        buf.write(0);
        buf.write(4);
        buf.write(8);
        buf.write(1);
        Files.write(badVer, buf.toByteArray());

        try {
            PgDumpArchive.readHeaderAndToc(badVer);
            fail("Expected IOException for unsupported PGDMP 1.17");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("1.17"));
        }

        // Email with maxLength = 12 (avail = 1) must preserve @anon.local
        List<String> cols = Arrays.asList("key0", "email");
        ColumnRule emailRule = new ColumnRule("email", Mode.EMAIL, "u", 12, null, false);
        TablePlan plan = new TablePlan("t", false, Collections.singletonMap("email", emailRule));
        AnonymizeConfig cfg = new AnonymizeConfig(Collections.singletonMap("t", plan),
                Collections.emptyMap(), Collections.emptySet(), null, false, 1, "zstd");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CopyRowAnonymizer.transformStream(
                new ByteArrayInputStream("101\ta@b.by\n\\.\n".getBytes(StandardCharsets.UTF_8)),
                out, "t", cols, plan, cfg, Collections.emptyMap());
        String[] line = out.toString(StandardCharsets.UTF_8.name()).split("\n")[0].split("\t");
        assertEquals("1@anon.local", line[1]);
        assertEquals(12, line[1].length());
    }

    // ==================== Synthetic PGDMP 1.16 builders for unit tests ====================

    private static class SynthTable {
        final int dumpId;
        final String name;
        final String copyStmt;
        final String copyData;

        SynthTable(int dumpId, String name, String copyStmt, String copyData) {
            this.dumpId = dumpId;
            this.name = name;
            this.copyStmt = copyStmt;
            this.copyData = copyData;
        }
    }

    private static List<SynthTable> sampleTables() {
        return Arrays.asList(
                new SynthTable(10, "custom_user",
                        "COPY public.custom_user (key0, login_col, pwd_col) FROM stdin;\n",
                        "1\tadmin\tOLD_ADMIN_HASH\n2\tsidorov\tSID_HASH\n\\.\n"),
                new SynthTable(11, "legalentity",
                        "COPY public.legalentity (key0, name_col, ownership_col) FROM stdin;\n",
                        "501\tИванов Иван\t777\n502\tООО Вектор\t999\n\\.\n"),
                new SynthTable(12, "legalentity_addr",
                        "COPY public.legalentity_addr (key0, key1, addr_col) FROM stdin;\n",
                        "501\t2026-01-01\tг. Брест, ул. Пушкина 5\n502\t2026-01-01\tг. Минск, ул. Ленина 1\n\\.\n"),
                new SynthTable(13, "audit_log",
                        "COPY public.audit_log (key0, msg) FROM stdin;\n",
                        "1\tsecret audit entry\n\\.\n"),
                new SynthTable(14, "untouched_items",
                        "COPY public.untouched_items (key0, title) FROM stdin;\n",
                        "9001\tМолоко 3.2%\n\\.\n")
        );
    }

    private static AnonymizeConfig buildSampleConfig() {
        Map<String, TablePlan> plans = new LinkedHashMap<>();

        Map<String, ColumnRule> userRules = new LinkedHashMap<>();
        userRules.put("login_col", new ColumnRule("login_col", Mode.LOGIN, "user_", 50, null, false));
        userRules.put("pwd_col", new ColumnRule("pwd_col", Mode.PASSWORD, null, 100, null, false));
        plans.put("custom_user", new TablePlan("custom_user", false, userRules));

        Map<String, ColumnRule> leRules = new LinkedHashMap<>();
        leRules.put("name_col", new ColumnRule("name_col", Mode.NAME, "ФЛ_", 100, "onlyIndividuals", false));
        plans.put("legalentity", new TablePlan("legalentity", false, leRules));

        Map<String, ColumnRule> addrRules = new LinkedHashMap<>();
        addrRules.put("addr_col", new ColumnRule("addr_col", Mode.PSEUDONYM, "Адрес_", 100, "onlyIndividuals", false));
        plans.put("legalentity_addr", new TablePlan("legalentity_addr", false, addrRules));

        plans.put("audit_log", new TablePlan("audit_log", true, Collections.emptyMap()));

        RowFilter indFilter = new RowFilter("onlyIndividuals", "Individuals", "legalentity", "ownership_col", Collections.singleton("777"));
        return new AnonymizeConfig(
                plans,
                Collections.singletonMap("onlyIndividuals", indFilter),
                Collections.singleton("admin"),
                "NEW_HASH",
                false,
                2,
                "zstd"
        );
    }

    private static void writeSyntheticDirectoryDump(Path dir, List<SynthTable> tables, String pgEnc, Charset cs) throws IOException {
        Files.createDirectories(dir);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(dir.resolve("toc.dat")))) {
            writePgdmpHeader(out, 3 /* ARCH_DIRECTORY */, 1 /* COMP_GZIP */, tables.size() + 1);
            writeTocEntry(out, 3, 1, 0, "ENCODING", "ENCODING", "SET client_encoding = '" + pgEnc + "';\n", null, null, null);
            for (SynthTable t : tables) {
                String fname = t.dumpId + ".dat";
                writeTocEntry(out, 3, t.dumpId, 1, t.name, "TABLE DATA", null, t.copyStmt, fname, null);
                try (GZIPOutputStream gz = new GZIPOutputStream(Files.newOutputStream(dir.resolve(fname + ".gz")))) {
                    gz.write(t.copyData.getBytes(cs));
                }
            }
        }
    }

    private static void writeSyntheticCustomDump(Path file, List<SynthTable> tables, int compAlg, String pgEnc, Charset cs) throws IOException {
        writeSyntheticCustomDump(file, tables, compAlg, pgEnc, cs, false);
    }

    private static void writeSyntheticCustomDump(Path file, List<SynthTable> tables, int compAlg, String pgEnc, Charset cs, boolean piped) throws IOException {
        Map<Integer, Long> dataPosOffsets = new LinkedHashMap<>();
        Map<Integer, Long> blockStartPositions = new LinkedHashMap<>();

        try (ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            writePgdmpHeader(buf, 1 /* ARCH_CUSTOM */, compAlg, tables.size() + 1);
            writeTocEntry(buf, 1, 1, 0, "ENCODING", "ENCODING", "SET client_encoding = '" + pgEnc + "';\n", null, null, null, false);
            for (SynthTable t : tables) {
                writeTocEntry(buf, 1, t.dumpId, 1, t.name, "TABLE DATA", null, t.copyStmt, null, dataPosOffsets, piped);
            }
            for (SynthTable t : tables) {
                blockStartPositions.put(t.dumpId, (long) buf.size());
                buf.write(1 /* BLK_DATA */);
                writePgInt(buf, t.dumpId);
                byte[] rawPayload = t.copyData.getBytes(cs);
                byte[] blockPayload;
                if (compAlg == 0) {
                    blockPayload = rawPayload;
                } else {
                    ByteArrayOutputStream zout = new ByteArrayOutputStream();
                    try (DeflaterOutputStream def = new DeflaterOutputStream(zout, new Deflater(Deflater.DEFAULT_COMPRESSION, false))) {
                        def.write(rawPayload);
                    }
                    blockPayload = zout.toByteArray();
                }
                writePgInt(buf, blockPayload.length);
                buf.write(blockPayload);
                writePgInt(buf, 0); // end of chunked block
            }
            byte[] allBytes = buf.toByteArray();
            // Patch dataPos fields in TOC unless simulating piped dump
            if (!piped) {
                for (Map.Entry<Integer, Long> e : dataPosOffsets.entrySet()) {
                    long offPos = e.getValue();
                    long blkPos = blockStartPositions.get(e.getKey());
                    for (int i = 0; i < 8; i++) {
                        allBytes[(int) offPos + i] = (byte) ((blkPos >>> (i * 8)) & 0xFF);
                    }
                }
            }
            Files.write(file, allBytes);
        }
    }

    private static void writePgdmpHeader(OutputStream out, int format, int compAlg, int tocCount) throws IOException {
        out.write("PGDMP".getBytes(StandardCharsets.US_ASCII));
        out.write(1);  // vmaj
        out.write(16); // vmin (PG 18 -> 1.16)
        out.write(0);  // vrev
        out.write(4);  // intSize
        out.write(8);  // offSize
        out.write(format);
        out.write(compAlg); // ver >= 1.15 -> 1-byte compression algorithm
        for (int i = 0; i < 7; i++) {
            writePgInt(out, 0); // timestamp
        }
        writePgStr(out, "testdb");
        writePgStr(out, "18.3");
        writePgStr(out, "18.3");
        writePgInt(out, tocCount);
    }

    private static void writeTocEntry(OutputStream out, int format, int dumpId, int hadDumper,
                                      String tag, String desc, String defn, String copyStmt,
                                      String filename, Map<Integer, Long> dataPosOffsets) throws IOException {
        writeTocEntry(out, format, dumpId, hadDumper, tag, desc, defn, copyStmt, filename, dataPosOffsets, false);
    }

    private static void writeTocEntry(OutputStream out, int format, int dumpId, int hadDumper,
                                      String tag, String desc, String defn, String copyStmt,
                                      String filename, Map<Integer, Long> dataPosOffsets, boolean piped) throws IOException {
        writePgInt(out, dumpId);
        writePgInt(out, hadDumper);
        writePgStr(out, "0"); // tableOid
        writePgStr(out, "0"); // oid
        writePgStr(out, tag);
        writePgStr(out, desc);
        writePgInt(out, 2); // section
        writePgStr(out, defn);
        writePgStr(out, null); // dropStmt
        writePgStr(out, copyStmt);
        writePgStr(out, "public"); // namespace
        writePgStr(out, null); // tablespace
        writePgStr(out, null); // tableam (ver >= 1.14)
        writePgInt(out, 0); // relkind (ver >= 1.16)
        writePgStr(out, "postgres"); // owner
        writePgStr(out, "false"); // withOids
        writePgStr(out, null); // dependencies terminator

        if (format == 3) {
            writePgStr(out, filename);
        } else if (format == 1) {
            int dataState = (hadDumper == 0) ? 3 /* K_OFFSET_NO_DATA */ : (piped ? 1 /* K_OFFSET_POS_NOT_SET */ : 2 /* K_OFFSET_POS_SET */);
            out.write(dataState);
            if (dataPosOffsets != null && hadDumper != 0 && out instanceof ByteArrayOutputStream) {
                dataPosOffsets.put(dumpId, (long) ((ByteArrayOutputStream) out).size());
            }
            for (int i = 0; i < 8; i++) {
                out.write(0);
            }
        }
    }

    private static void writePgInt(OutputStream out, int value) throws IOException {
        int sign = value < 0 ? 1 : 0;
        int abs = value < 0 ? -value : value;
        out.write(sign);
        for (int i = 0; i < 4; i++) {
            out.write((abs >>> (i * 8)) & 0xFF);
        }
    }

    private static void writePgStr(OutputStream out, String s) throws IOException {
        if (s == null) {
            writePgInt(out, -1);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writePgInt(out, b.length);
        out.write(b);
    }

    private static String readGzipString(Path file, Charset cs) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPInputStream gz = new GZIPInputStream(Files.newInputStream(file))) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = gz.read(buf)) != -1) {
                baos.write(buf, 0, r);
            }
        }
        return new String(baos.toByteArray(), cs);
    }

    private static Map<String, String> readAllCustomTablePayloads(Path file, PgDumpArchive.ArchiveHeader header, Charset cs) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            for (PgDumpArchive.TocEntry te : header.entries) {
                if (!te.isTableData()) {
                    continue;
                }
                assertTrue("Expected positive dataPos for " + te.tag, te.dataPos > 0);
                raf.seek(te.dataPos);
                int btype = raf.read();
                assertEquals(1 /* BLK_DATA */, btype);
                int dumpId = readPgIntRaf(raf);
                assertEquals(te.dumpId, dumpId);

                ByteArrayOutputStream rawBlock = new ByteArrayOutputStream();
                while (true) {
                    int len = readPgIntRaf(raf);
                    if (len <= 0) {
                        break;
                    }
                    byte[] chunk = new byte[len];
                    raf.readFully(chunk);
                    rawBlock.write(chunk);
                }

                byte[] payload;
                if (header.compressionAlgorithm == 0) {
                    payload = rawBlock.toByteArray();
                } else {
                    ByteArrayOutputStream dec = new ByteArrayOutputStream();
                    try (InflaterInputStream inf = new InflaterInputStream(new ByteArrayInputStream(rawBlock.toByteArray()), new Inflater(false))) {
                        byte[] buf = new byte[4096];
                        int r;
                        while ((r = inf.read(buf)) != -1) {
                            dec.write(buf, 0, r);
                        }
                    }
                    payload = dec.toByteArray();
                }
                result.put(te.normalizedTableName(), new String(payload, cs));
            }
        }
        return result;
    }

    private static int readPgIntRaf(RandomAccessFile raf) throws IOException {
        int sign = raf.readUnsignedByte();
        int v = 0;
        for (int i = 0; i < 4; i++) {
            v |= (raf.readUnsignedByte() << (i * 8));
        }
        return sign != 0 ? -v : v;
    }
}
