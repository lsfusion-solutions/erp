package lsfusion.erp.utils.backup;

import lsfusion.erp.utils.backup.AnonymizeConfig.*;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.*;

/**
 * Streaming reader & anonymizer for PostgreSQL binary archive formats PGDMP:
 * - Directory format (-Fd, format=3): keeps toc.dat verbatim, transforms only PD table .dat[.gz|.zst] files in parallel,
 *   copies or hardlinks all other table files without decompression.
 * - Custom format (-Fc, format=1): streams blocks, copies untouched table blocks as raw compressed chunks without decompression,
 *   transforms PD tables and clears excluded tables, then patches dataPos offsets in the new archive TOC.
 *
 * Compatible with PostgreSQL 9..18+ (PGDMP archive versions 1.12 .. 1.16).
 */
public class PgDumpArchive {

    private static final byte[] PGDMP_MAGIC = "PGDMP".getBytes(StandardCharsets.US_ASCII);

    private static final int ARCH_CUSTOM = 1;
    private static final int ARCH_DIRECTORY = 3;

    private static final int COMP_NONE = 0;
    private static final int COMP_GZIP = 1;
    private static final int COMP_LZ4 = 2;
    private static final int COMP_ZSTD = 3;

    private static final int BLK_DATA = 1;
    private static final int BLK_BLOBS = 3;

    private static final int K_OFFSET_POS_NOT_SET = 1;
    private static final int K_OFFSET_POS_SET = 2;

    private static final int MIN_PGDMP_VERSION = 0x010C00; // 1.12 (PostgreSQL 9.x)
    private static final int MAX_PGDMP_VERSION = 0x0110FF; // 1.16.x (PostgreSQL 18)
    private static final int MAX_TOC_STRING_LEN = 64 * 1024 * 1024;

    private static final int CUSTOM_CHUNK_SIZE = 4096;

    public static class TocEntry {
        public int dumpId;
        public int hadDumper;
        public String tag;
        public String desc;
        public String namespace;
        public String copyStmt;
        public String filename; // for -Fd
        public int dataState;   // for -Fc
        public long dataPos;    // for -Fc
        public long dataPosFileOffset; // byte offset in archive where dataPos is stored (for -Fc patching)
        public List<String> copyColumns = Collections.emptyList();

        public boolean isTableData() {
            return "TABLE DATA".equals(desc);
        }

        public String normalizedTableName() {
            return tag == null ? "" : stripQuotes(tag).toLowerCase(Locale.ROOT);
        }
    }

    public static class ArchiveHeader {
        public int vmaj, vmin, vrev;
        public int intSize;
        public int offSize;
        public int format;
        public int compressionAlgorithm; // COMP_NONE, COMP_GZIP, COMP_LZ4, COMP_ZSTD
        public int legacyCompressionLevel; // for version < 1.15
        public String dbName;
        public String remoteVersion;
        public String dumpVersion;
        public String encoding = "UTF8";
        public Charset charset = StandardCharsets.UTF_8;
        public long tocEndOffset;
        public final List<TocEntry> entries = new ArrayList<>();
        public final Map<Integer, TocEntry> entryByDumpId = new LinkedHashMap<>();

        public int versionCode() {
            return (vmaj << 16) | (vmin << 8) | vrev;
        }

        public String compressionName() {
            switch (compressionAlgorithm) {
                case COMP_NONE: return "none";
                case COMP_GZIP: return "gzip";
                case COMP_LZ4: return "lz4";
                case COMP_ZSTD: return "zstd";
                default: return "unknown(" + compressionAlgorithm + ")";
            }
        }
    }

    /**
     * Entry point: anonymizes either a -Fd directory or a -Fc custom archive file into targetPath (atomically via .part).
     */
    public static AnonymizeReport anonymize(Path sourcePath, Path targetPath, AnonymizeConfig config) throws IOException {
        long startMs = System.currentTimeMillis();
        if (!Files.exists(sourcePath)) {
            throw new FileNotFoundException("Backup source does not exist: " + sourcePath);
        }
        if (Files.exists(targetPath)) {
            throw new IOException("Target backup already exists: " + targetPath);
        }

        Path partPath = targetPath.resolveSibling(targetPath.getFileName().toString() + ".part");
        boolean isDir = Files.isDirectory(sourcePath);

        // Atomically reserve .part without deleting an active concurrent run's directory/file
        if (isDir) {
            Files.createDirectory(partPath);
        } else {
            Files.createFile(partPath);
        }

        AnonymizeReport report = new AnonymizeReport();
        report.sourcePath = sourcePath.toString();
        report.targetPath = targetPath.toString();

        try {
            if (isDir) {
                anonymizeDirectory(sourcePath, partPath, config, report);
            } else {
                anonymizeCustomFile(sourcePath, partPath, config, report);
            }
            Files.move(partPath, targetPath);
        } catch (Throwable t) {
            try {
                deleteRecursivelyIfExists(partPath);
            } catch (IOException ignored) {
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("Failed to anonymize backup: " + t.getMessage(), t);
        }

        report.durationMs = System.currentTimeMillis() - startMs;
        return report;
    }

    // ==================== Directory format (-Fd) ====================

    private static void anonymizeDirectory(Path sourceDir, Path partDir, AnonymizeConfig config, AnonymizeReport report) throws IOException {
        Path tocPath = sourceDir.resolve("toc.dat");
        if (!Files.isRegularFile(tocPath)) {
            throw new IOException("Not a valid pg_dump directory backup (toc.dat missing): " + sourceDir);
        }

        ArchiveHeader header = readHeaderAndToc(tocPath);
        if (header.format != ARCH_DIRECTORY) {
            throw new IOException("Unexpected archive format in toc.dat: " + header.format);
        }
        validateCopyFormatDump(header);
        report.formatDescription = "directory (-Fd), PGDMP " + header.vmaj + "." + header.vmin + "." + header.vrev;
        report.compressionDescription = header.compressionName();
        report.encodingDescription = header.encoding;

        Map<String, TocEntry> tableEntriesByFile = new HashMap<>();
        Map<String, List<TocEntry>> entriesByTable = new HashMap<>();
        int tableDataCount = 0;

        for (TocEntry te : header.entries) {
            if (te.isTableData() && te.filename != null && !te.filename.isEmpty()) {
                if (te.hadDumper != 0 && resolveDataFile(sourceDir, te.filename) == null) {
                    throw new IOException("Incomplete -Fd backup: missing data file '" + te.filename + "' for table '" + te.normalizedTableName() + "'");
                }
                tableDataCount++;
                tableEntriesByFile.put(te.filename, te);
                entriesByTable.computeIfAbsent(te.normalizedTableName(), k -> new ArrayList<>()).add(te);
            }
        }
        report.totalTablesInDump = tableDataCount;

        // Pass 1: collect row-filter key sets from source tables in the dump
        Map<String, Set<String>> resolvedFilterKeys = collectFilterKeysDirectory(sourceDir, header, entriesByTable, config, report);

        // Pass 2: create target directory, copy toc.dat verbatim, process all data files in parallel
        Files.createDirectories(partDir);
        Files.copy(tocPath, partDir.resolve("toc.dat"), StandardCopyOption.COPY_ATTRIBUTES);

        List<Path> allFiles = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(sourceDir)) {
            for (Path p : ds) {
                if (!"toc.dat".equals(p.getFileName().toString())) {
                    allFiles.add(p);
                }
            }
        }

        AtomicInteger excludedCount = new AtomicInteger();
        AtomicInteger anonymizedCount = new AtomicInteger();
        AtomicInteger copiedCount = new AtomicInteger();
        AtomicInteger hardLinkedCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(config.threads);
        List<Future<?>> futures = new ArrayList<>();

        for (Path srcFile : allFiles) {
            futures.add(pool.submit(() -> {
                String fname = srcFile.getFileName().toString();
                Path dstFile = partDir.resolve(fname);

                if (Files.isDirectory(srcFile)) {
                    throw new IOException("Unexpected subdirectory inside -Fd dump: " + srcFile);
                }

                String baseDatName = stripCompressionExt(fname);
                TocEntry te = tableEntriesByFile.get(baseDatName);
                TablePlan plan = (te != null) ? config.tablePlans.get(te.normalizedTableName()) : null;

                if (plan == null) {
                    copyOrHardLink(srcFile, dstFile, config.useHardLinks, hardLinkedCount);
                    if (te != null) {
                        copiedCount.incrementAndGet();
                    }
                    return null;
                }

                int fileComp = detectFileCompression(fname, header.compressionAlgorithm);
                if (plan.excludeData) {
                    writeCompressedFile(dstFile, fileComp, config.zstdExecutable, CopyRowAnonymizer::writeEmptyCopyData);
                    report.tableStats.add(new TableStats(te.normalizedTableName(), true, 0));
                    excludedCount.incrementAndGet();
                } else if (!plan.columnRules.isEmpty()) {
                    TableStats[] statsHolder = new TableStats[1];
                    transformCompressedFile(srcFile, dstFile, fileComp, config.zstdExecutable, (in, out) -> {
                        statsHolder[0] = CopyRowAnonymizer.transformStream(
                                in, out, te.normalizedTableName(), te.copyColumns, plan, config, resolvedFilterKeys, header.charset);
                    });
                    if (statsHolder[0] != null) {
                        report.tableStats.add(statsHolder[0]);
                    }
                    anonymizedCount.incrementAndGet();
                } else {
                    copyOrHardLink(srcFile, dstFile, config.useHardLinks, hardLinkedCount);
                    copiedCount.incrementAndGet();
                }
                return null;
            }));
        }

        pool.shutdown();
        try {
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
            throw new IOException("Backup anonymization interrupted", e);
        } catch (ExecutionException e) {
            pool.shutdownNow();
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            throw new IOException("Error processing dump file: " + cause.getMessage(), cause);
        }

        report.excludedTablesCount = excludedCount.get();
        report.anonymizedTablesCount = anonymizedCount.get();
        report.copiedTablesCount = copiedCount.get();
        report.hardLinkedFilesCount = hardLinkedCount.get();

        recordMissingTablesWarnings(entriesByTable.keySet(), config, report);
    }

    private static Map<String, Set<String>> collectFilterKeysDirectory(Path sourceDir,
                                                                       ArchiveHeader header,
                                                                       Map<String, List<TocEntry>> entriesByTable,
                                                                       AnonymizeConfig config,
                                                                       AnonymizeReport report) throws IOException {
        Map<String, Set<String>> resolved = new LinkedHashMap<>();
        Set<String> usedFilterIds = config.getUsedFilterIds();
        if (usedFilterIds.isEmpty()) {
            return resolved;
        }
        Map<String, List<RowFilter>> filtersByTable = new LinkedHashMap<>();
        List<RowFilter> activeFilters = new ArrayList<>();
        for (String fid : usedFilterIds) {
            RowFilter rf = config.rowFilters.get(fid);
            if (rf == null) {
                throw new IOException("Row filter '" + fid + "' referenced by a column rule is missing or incomplete");
            }
            activeFilters.add(rf);
            filtersByTable.computeIfAbsent(rf.sourceTable, k -> new ArrayList<>()).add(rf);
            resolved.put(rf.id, new HashSet<>());
        }

        for (Map.Entry<String, List<RowFilter>> entry : filtersByTable.entrySet()) {
            String tbl = entry.getKey();
            List<TocEntry> tes = entriesByTable.get(tbl);
            if (tes == null || tes.isEmpty()) {
                throw new IOException("Row filter source table '" + tbl + "' not found in dump (cannot safely apply filtered anonymization)");
            }
            for (TocEntry te : tes) {
                Path dataFile = resolveDataFile(sourceDir, te.filename);
                if (dataFile == null) {
                    throw new IOException("Data file not found for filter source table '" + tbl + "': " + te.filename);
                }
                int fileComp = detectFileCompression(dataFile.getFileName().toString(), header.compressionAlgorithm);
                readCompressedFile(dataFile, fileComp, config.zstdExecutable, in -> {
                    Map<String, Set<String>> found = CopyRowAnonymizer.collectFilterKeys(in, te.copyColumns, entry.getValue(), header.charset);
                    for (Map.Entry<String, Set<String>> fe : found.entrySet()) {
                        resolved.get(fe.getKey()).addAll(fe.getValue());
                    }
                });
            }
        }

        for (RowFilter rf : activeFilters) {
            report.filterMatchCounts.put(rf.name + " (" + rf.id + ")", resolved.get(rf.id).size());
        }
        return resolved;
    }

    // ==================== Custom format (-Fc) ====================

    private static void anonymizeCustomFile(Path sourceFile, Path partFile, AnonymizeConfig config, AnonymizeReport report) throws IOException {
        ArchiveHeader header = readHeaderAndToc(sourceFile);
        if (header.format != ARCH_CUSTOM) {
            throw new IOException("Unsupported pg_dump archive format (expected custom -Fc or directory -Fd), format code: " + header.format);
        }
        validateCopyFormatDump(header);
        report.formatDescription = "custom (-Fc), PGDMP " + header.vmaj + "." + header.vmin + "." + header.vrev;
        report.compressionDescription = header.compressionName();
        report.encodingDescription = header.encoding;

        Map<String, List<TocEntry>> entriesByTable = new HashMap<>();
        int tableDataCount = 0;
        for (TocEntry te : header.entries) {
            if (te.isTableData()) {
                tableDataCount++;
                entriesByTable.computeIfAbsent(te.normalizedTableName(), k -> new ArrayList<>()).add(te);
            }
        }
        report.totalTablesInDump = tableDataCount;

        // Pass 1: collect row-filter key sets using seek by dataPos
        Map<String, Set<String>> resolvedFilterKeys = collectFilterKeysCustom(sourceFile, header, entriesByTable, config, report);

        // Pass 2: stream header + all data blocks to partFile, recording updated dataPos
        Map<Integer, Long> newDataPositions = new HashMap<>();
        int excludedCount = 0;
        int anonymizedCount = 0;
        int copiedCount = 0;

        try (BufferedInputStream rawIn = new BufferedInputStream(Files.newInputStream(sourceFile), 65536);
             CountingOutputStream out = new CountingOutputStream(new BufferedOutputStream(Files.newOutputStream(partFile), 65536))) {

            // Copy header + TOC verbatim first
            copyExactBytes(rawIn, out, header.tocEndOffset);

            PgBinaryReader binIn = new PgBinaryReader(rawIn, header.intSize, header.offSize);
            PgBinaryWriter binOut = new PgBinaryWriter(out, header.intSize, header.offSize);

            int btype;
            while ((btype = rawIn.read()) != -1) {
                long blockStartPos = out.getBytesWritten();
                int dumpId = binIn.readInt();
                newDataPositions.put(dumpId, blockStartPos);

                binOut.writeByte(btype);
                binOut.writeInt(dumpId);

                if (btype == BLK_BLOBS) {
                    // Copy large object blobs verbatim (oid != 0 -> chunk sequence terminated by 0; terminated by oid == 0)
                    while (true) {
                        int blobOid = binIn.readInt();
                        binOut.writeInt(blobOid);
                        if (blobOid == 0) {
                            break;
                        }
                        copyRawChunks(binIn, binOut);
                    }
                    continue;
                }

                if (btype != BLK_DATA) {
                    throw new IOException("Unsupported PGDMP custom block type: " + btype + " for dumpId=" + dumpId);
                }

                TocEntry te = header.entryByDumpId.get(dumpId);
                TablePlan plan = (te != null && te.isTableData()) ? config.tablePlans.get(te.normalizedTableName()) : null;

                if (plan == null) {
                    copyRawChunks(binIn, binOut);
                    if (te != null && te.isTableData()) {
                        copiedCount++;
                    }
                } else if (plan.excludeData) {
                    skipRawChunks(binIn);
                    writeCustomCompressedBlock(binOut, header.compressionAlgorithm, config.zstdExecutable, CopyRowAnonymizer::writeEmptyCopyData);
                    report.tableStats.add(new TableStats(te.normalizedTableName(), true, 0));
                    excludedCount++;
                } else if (!plan.columnRules.isEmpty()) {
                    TableStats[] statsHolder = new TableStats[1];
                    transformCustomCompressedBlock(binIn, binOut, header.compressionAlgorithm, config.zstdExecutable, (in, outStream) -> {
                        statsHolder[0] = CopyRowAnonymizer.transformStream(
                                in, outStream, te.normalizedTableName(), te.copyColumns, plan, config, resolvedFilterKeys, header.charset);
                    });
                    if (statsHolder[0] != null) {
                        report.tableStats.add(statsHolder[0]);
                    }
                    anonymizedCount++;
                } else {
                    copyRawChunks(binIn, binOut);
                    copiedCount++;
                }
            }
            out.flush();
        }

        // Patch updated dataState (K_OFFSET_POS_SET) and dataPos offsets in the TOC of partFile
        try (RandomAccessFile raf = new RandomAccessFile(partFile.toFile(), "rw")) {
            byte[] offBuf = new byte[header.offSize];
            for (TocEntry te : header.entries) {
                Long newPos = newDataPositions.get(te.dumpId);
                if (newPos != null && te.dataPosFileOffset > 0) {
                    raf.seek(te.dataPosFileOffset - 1);
                    raf.writeByte(K_OFFSET_POS_SET);
                    encodeLittleEndian(newPos, offBuf);
                    raf.write(offBuf);
                }
            }
        }

        report.excludedTablesCount = excludedCount;
        report.anonymizedTablesCount = anonymizedCount;
        report.copiedTablesCount = copiedCount;
        recordMissingTablesWarnings(entriesByTable.keySet(), config, report);
    }

    private static Map<String, Set<String>> collectFilterKeysCustom(Path sourceFile,
                                                                    ArchiveHeader header,
                                                                    Map<String, List<TocEntry>> entriesByTable,
                                                                    AnonymizeConfig config,
                                                                    AnonymizeReport report) throws IOException {
        Map<String, Set<String>> resolved = new LinkedHashMap<>();
        Set<String> usedFilterIds = config.getUsedFilterIds();
        if (usedFilterIds.isEmpty()) {
            return resolved;
        }
        Map<String, List<RowFilter>> filtersByTable = new LinkedHashMap<>();
        List<RowFilter> activeFilters = new ArrayList<>();
        for (String fid : usedFilterIds) {
            RowFilter rf = config.rowFilters.get(fid);
            if (rf == null) {
                throw new IOException("Row filter '" + fid + "' referenced by a column rule is missing or incomplete");
            }
            activeFilters.add(rf);
            filtersByTable.computeIfAbsent(rf.sourceTable, k -> new ArrayList<>()).add(rf);
            resolved.put(rf.id, new HashSet<>());
        }

        try (RandomAccessFile raf = new RandomAccessFile(sourceFile.toFile(), "r")) {
            for (Map.Entry<String, List<RowFilter>> entry : filtersByTable.entrySet()) {
                String tbl = entry.getKey();
                List<TocEntry> tes = entriesByTable.get(tbl);
                if (tes == null || tes.isEmpty()) {
                    throw new IOException("Row filter source table '" + tbl + "' not found in dump (cannot safely apply filtered anonymization)");
                }
                for (TocEntry te : tes) {
                    if (te.dataState == K_OFFSET_POS_SET && te.dataPos > 0) {
                        raf.seek(te.dataPos);
                        InputStream rafIn = new BufferedInputStream(new RandomAccessFileInputStream(raf), 65536);
                        PgBinaryReader binIn = new PgBinaryReader(rafIn, header.intSize, header.offSize);
                        int btype = rafIn.read();
                        int dumpId = binIn.readInt();
                        if (btype != BLK_DATA || dumpId != te.dumpId) {
                            throw new IOException("Unexpected block at dataPos=" + te.dataPos + " for table " + tbl);
                        }
                        readCustomCompressedBlock(binIn, header.compressionAlgorithm, config.zstdExecutable, in -> {
                            Map<String, Set<String>> found = CopyRowAnonymizer.collectFilterKeys(in, te.copyColumns, entry.getValue(), header.charset);
                            for (Map.Entry<String, Set<String>> fe : found.entrySet()) {
                                resolved.get(fe.getKey()).addAll(fe.getValue());
                            }
                        });
                    } else {
                        // Fallback for non-seekable (piped) custom dumps where dataState == K_OFFSET_POS_NOT_SET
                        raf.seek(header.tocEndOffset);
                        InputStream rafIn = new BufferedInputStream(new RandomAccessFileInputStream(raf), 65536);
                        PgBinaryReader binIn = new PgBinaryReader(rafIn, header.intSize, header.offSize);
                        boolean foundBlock = false;
                        int btype;
                        while ((btype = rafIn.read()) != -1) {
                            int dumpId = binIn.readInt();
                            if (btype == BLK_BLOBS) {
                                while (binIn.readInt() != 0) {
                                    skipRawChunks(binIn);
                                }
                            } else if (btype == BLK_DATA) {
                                if (dumpId == te.dumpId) {
                                    readCustomCompressedBlock(binIn, header.compressionAlgorithm, config.zstdExecutable, in -> {
                                        Map<String, Set<String>> found = CopyRowAnonymizer.collectFilterKeys(in, te.copyColumns, entry.getValue(), header.charset);
                                        for (Map.Entry<String, Set<String>> fe : found.entrySet()) {
                                            resolved.get(fe.getKey()).addAll(fe.getValue());
                                        }
                                    });
                                    foundBlock = true;
                                    break;
                                } else {
                                    skipRawChunks(binIn);
                                }
                            }
                        }
                        if (!foundBlock) {
                            throw new IOException("Data block not found in -Fc dump for filter source table '" + tbl + "' (dumpId=" + te.dumpId + ")");
                        }
                    }
                }
            }
        }

        for (RowFilter rf : activeFilters) {
            report.filterMatchCounts.put(rf.name + " (" + rf.id + ")", resolved.get(rf.id).size());
        }
        return resolved;
    }

    private static void validateCopyFormatDump(ArchiveHeader header) throws IOException {
        for (TocEntry te : header.entries) {
            if (te.isTableData() && te.hadDumper != 0) {
                if (te.copyStmt == null
                        || !te.copyStmt.trim().toUpperCase(Locale.ROOT).startsWith("COPY ")
                        || te.copyColumns.isEmpty()) {
                    throw new IOException("Unsupported pg_dump format (--inserts / --column-inserts): table '"
                            + te.normalizedTableName() + "' has no COPY statement. Only COPY format dumps are supported.");
                }
            }
        }
    }

    // ==================== PGDMP Header & TOC Reader ====================

    public static ArchiveHeader readHeaderAndToc(Path file) throws IOException {
        try (CountingInputStream cis = new CountingInputStream(new BufferedInputStream(Files.newInputStream(file), 65536))) {
            byte[] magic = new byte[5];
            readFully(cis, magic);
            if (!Arrays.equals(magic, PGDMP_MAGIC)) {
                throw new IOException("Invalid PGDMP header magic in: " + file);
            }

            ArchiveHeader h = new ArchiveHeader();
            h.vmaj = readUnsignedByte(cis);
            h.vmin = readUnsignedByte(cis);
            h.vrev = readUnsignedByte(cis);
            h.intSize = readUnsignedByte(cis);
            h.offSize = readUnsignedByte(cis);
            h.format = readUnsignedByte(cis);

            PgBinaryReader r = new PgBinaryReader(cis, h.intSize, h.offSize);
            int ver = h.versionCode();
            if (ver < MIN_PGDMP_VERSION || ver > MAX_PGDMP_VERSION) {
                throw new IOException("Unsupported PGDMP archive version: " + h.vmaj + "." + h.vmin + "." + h.vrev
                        + " (supported: 1.12..1.16)");
            }
            if (h.intSize < 1 || h.intSize > 4) {
                throw new IOException("Unsupported PGDMP intSize: " + h.intSize + " (supported: 1..4)");
            }
            if (h.offSize != 4 && h.offSize != 8) {
                throw new IOException("Unsupported PGDMP offSize: " + h.offSize + " (supported: 4 or 8)");
            }

            if (ver >= 0x010F00) {
                // PG 16+: 1-byte compression algorithm enum
                h.compressionAlgorithm = readUnsignedByte(cis);
            } else {
                // PG < 16: int compression level (0 = none, -1 or 1..9 = gzip)
                h.legacyCompressionLevel = r.readInt();
                h.compressionAlgorithm = (h.legacyCompressionLevel == 0) ? COMP_NONE : COMP_GZIP;
            }

            // Timestamp (7 ints)
            for (int i = 0; i < 7; i++) {
                r.readInt();
            }

            h.dbName = r.readStr();
            if (ver >= 0x010400) {
                h.remoteVersion = r.readStr();
                h.dumpVersion = r.readStr();
            }

            int tocCount = r.readInt();
            for (int i = 0; i < tocCount; i++) {
                TocEntry te = new TocEntry();
                te.dumpId = r.readInt();
                te.hadDumper = r.readInt();
                /* tableOid */ r.readStr();
                /* oid */ r.readStr();
                te.tag = r.readStr();
                te.desc = r.readStr();
                if (ver >= 0x010B00) {
                    /* section */ r.readInt();
                }
                String defn = r.readStr();
                /* dropStmt */ r.readStr();
                te.copyStmt = r.readStr();
                te.namespace = r.readStr();
                /* tablespace */ r.readStr();
                if (ver >= 0x010E00) {
                    /* tableam */ r.readStr();
                }
                if (ver >= 0x011000) {
                    /* relkind */ r.readInt();
                }
                /* owner */ r.readStr();
                /* withOids */ r.readStr();
                // Dependencies list terminated by null string
                while (r.readStr() != null) {
                    // skip
                }

                if (h.format == ARCH_DIRECTORY) {
                    te.filename = r.readStr();
                } else if (h.format == ARCH_CUSTOM) {
                    te.dataState = readUnsignedByte(cis);
                    te.dataPosFileOffset = cis.getBytesRead();
                    te.dataPos = r.readOffset();
                }

                if (te.copyStmt != null) {
                    te.copyColumns = parseCopyColumns(te.copyStmt);
                }
                if ("ENCODING".equals(te.desc) && defn != null) {
                    String pgEnc = parseClientEncoding(defn);
                    if (pgEnc != null) {
                        h.encoding = pgEnc;
                        h.charset = resolvePgCharset(pgEnc);
                    }
                }
                h.entries.add(te);
                h.entryByDumpId.put(te.dumpId, te);
            }
            h.tocEndOffset = cis.getBytesRead();
            return h;
        }
    }

    /**
     * Parses column list from: COPY public.table_name (col1, "Col2", col3) FROM stdin;
     */
    static List<String> parseCopyColumns(String copyStmt) {
        int lp = copyStmt.indexOf('(');
        int rp = copyStmt.lastIndexOf(')');
        if (lp < 0 || rp <= lp) {
            return Collections.emptyList();
        }
        String inside = copyStmt.substring(lp + 1, rp);
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '"') {
                if (inQuotes && i + 1 < inside.length() && inside.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (c == ',' && !inQuotes) {
                cols.add(cur.toString().trim().toLowerCase(Locale.ROOT));
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String last = cur.toString().trim();
        if (!last.isEmpty()) {
            cols.add(last.toLowerCase(Locale.ROOT));
        }
        return cols;
    }

    private static final Pattern CLIENT_ENCODING_PATTERN =
            Pattern.compile("client_encoding\\s*=\\s*'([^']+)'", Pattern.CASE_INSENSITIVE);

    static String parseClientEncoding(String defn) {
        if (defn == null) {
            return null;
        }
        Matcher m = CLIENT_ENCODING_PATTERN.matcher(defn);
        return m.find() ? m.group(1).trim().toUpperCase(Locale.ROOT) : null;
    }

    static Charset resolvePgCharset(String pgEncoding) throws IOException {
        if (pgEncoding == null || pgEncoding.isEmpty()) {
            return StandardCharsets.UTF_8;
        }
        String enc = pgEncoding.trim().toUpperCase(Locale.ROOT);
        switch (enc) {
            case "UTF8":
            case "UTF-8":
            case "UNICODE":
                return StandardCharsets.UTF_8;
            case "SQL_ASCII":
            case "LATIN1":
            case "ISO88591":
            case "ISO-8859-1":
                return StandardCharsets.ISO_8859_1;
            case "WIN1251":
            case "WINDOWS-1251":
                return Charset.forName("windows-1251");
            case "WIN1252":
            case "WINDOWS-1252":
                return Charset.forName("windows-1252");
            case "KOI8R":
            case "KOI8-R":
                return Charset.forName("KOI8-R");
            case "KOI8U":
            case "KOI8-U":
                return Charset.forName("KOI8-U");
            default:
                try {
                    return Charset.forName(enc);
                } catch (Exception e) {
                    throw new IOException("Unsupported PostgreSQL dump encoding: " + pgEncoding, e);
                }
        }
    }

    // ==================== Compression helpers ====================

    @FunctionalInterface
    private interface StreamConsumer {
        void accept(InputStream in) throws IOException;
    }

    @FunctionalInterface
    private interface StreamWriter {
        void write(OutputStream out) throws IOException;
    }

    @FunctionalInterface
    private interface StreamTransformer {
        void transform(InputStream in, OutputStream out) throws IOException;
    }

    private static int detectFileCompression(String filename, int headerComp) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gz")) {
            return COMP_GZIP;
        }
        if (lower.endsWith(".zst")) {
            return COMP_ZSTD;
        }
        if (lower.endsWith(".lz4")) {
            return COMP_LZ4;
        }
        if (lower.endsWith(".dat")) {
            return COMP_NONE;
        }
        return headerComp;
    }

    private static String stripCompressionExt(String filename) {
        if (filename.endsWith(".gz")) {
            return filename.substring(0, filename.length() - 3);
        }
        if (filename.endsWith(".zst")) {
            return filename.substring(0, filename.length() - 4);
        }
        if (filename.endsWith(".lz4")) {
            return filename.substring(0, filename.length() - 4);
        }
        return filename;
    }

    private static Path resolveDataFile(Path dir, String baseFilename) {
        String[] candidates = {baseFilename, baseFilename + ".gz", baseFilename + ".zst", baseFilename + ".lz4"};
        for (String c : candidates) {
            Path p = dir.resolve(c);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private static void readCompressedFile(Path file, int comp, String zstdExe, StreamConsumer consumer) throws IOException {
        if (comp == COMP_NONE) {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(file), 65536)) {
                consumer.accept(in);
            }
        } else if (comp == COMP_GZIP) {
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file), 65536), 65536)) {
                consumer.accept(in);
            }
        } else if (comp == COMP_ZSTD) {
            ManagedProcess p = ManagedProcess.start(zstdExe, "-dc", file.toString());
            boolean failed = false;
            try (InputStream in = new BufferedInputStream(p.getInputStream(), 65536)) {
                consumer.accept(in);
            } catch (Throwable t) {
                failed = true;
                p.kill();
                throw t;
            } finally {
                if (failed) {
                    p.kill();
                } else {
                    p.finish("zstd -dc");
                }
            }
        } else {
            throw new IOException("Unsupported compression algorithm in dump: " + comp);
        }
    }

    private static void writeCompressedFile(Path file, int comp, String zstdExe, StreamWriter writer) throws IOException {
        if (comp == COMP_NONE) {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(file), 65536)) {
                writer.write(out);
            }
        } else if (comp == COMP_GZIP) {
            try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 65536), 65536)) {
                writer.write(out);
            }
        } else if (comp == COMP_ZSTD) {
            ManagedProcess p = ManagedProcess.start(zstdExe, "-3", "-q", "-f", "-o", file.toString());
            boolean failed = false;
            try (OutputStream out = new BufferedOutputStream(p.getOutputStream(), 65536)) {
                writer.write(out);
            } catch (Throwable t) {
                failed = true;
                p.kill();
                throw t;
            } finally {
                if (failed) {
                    p.kill();
                } else {
                    p.finish("zstd -3");
                }
            }
        } else {
            throw new IOException("Unsupported compression algorithm in dump: " + comp);
        }
    }

    private static void transformCompressedFile(Path srcFile, Path dstFile, int comp, String zstdExe, StreamTransformer transformer) throws IOException {
        if (comp == COMP_NONE) {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(srcFile), 65536);
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(dstFile), 65536)) {
                transformer.transform(in, out);
            }
        } else if (comp == COMP_GZIP) {
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(srcFile), 65536), 65536);
                 OutputStream out = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(dstFile), 65536), 65536)) {
                transformer.transform(in, out);
            }
        } else if (comp == COMP_ZSTD) {
            ManagedProcess dec = ManagedProcess.start(zstdExe, "-dc", srcFile.toString());
            ManagedProcess enc = null;
            boolean failed = false;
            try {
                enc = ManagedProcess.start(zstdExe, "-3", "-q", "-f", "-o", dstFile.toString());
                try (InputStream in = new BufferedInputStream(dec.getInputStream(), 65536);
                     OutputStream out = new BufferedOutputStream(enc.getOutputStream(), 65536)) {
                    transformer.transform(in, out);
                }
            } catch (Throwable t) {
                failed = true;
                dec.kill();
                if (enc != null) {
                    enc.kill();
                }
                throw t;
            } finally {
                if (failed) {
                    dec.kill();
                    if (enc != null) {
                        enc.kill();
                    }
                } else {
                    IOException err = null;
                    try {
                        dec.finish("zstd -dc");
                    } catch (IOException e) {
                        err = e;
                    }
                    if (enc != null) {
                        try {
                            enc.finish("zstd -3");
                        } catch (IOException e) {
                            if (err == null) err = e;
                        }
                    }
                    if (err != null) throw err;
                }
            }
        } else {
            throw new IOException("Unsupported compression algorithm in dump: " + comp);
        }
    }

    // ==================== Custom (-Fc) chunked block helpers ====================

    private static void copyRawChunks(PgBinaryReader binIn, PgBinaryWriter binOut) throws IOException {
        byte[] buf = new byte[65536];
        while (true) {
            int len = binIn.readInt();
            binOut.writeInt(len);
            if (len == 0) {
                break;
            }
            int remaining = len;
            while (remaining > 0) {
                int toRead = Math.min(remaining, buf.length);
                int r = binIn.readRaw(buf, 0, toRead);
                if (r < 0) {
                    throw new EOFException("Unexpected EOF inside PGDMP custom chunk");
                }
                binOut.writeRaw(buf, 0, r);
                remaining -= r;
            }
        }
    }

    private static void skipRawChunks(PgBinaryReader binIn) throws IOException {
        byte[] buf = new byte[65536];
        while (true) {
            int len = binIn.readInt();
            if (len == 0) {
                break;
            }
            int remaining = len;
            while (remaining > 0) {
                int toRead = Math.min(remaining, buf.length);
                int r = binIn.readRaw(buf, 0, toRead);
                if (r < 0) {
                    throw new EOFException("Unexpected EOF while skipping PGDMP custom chunk");
                }
                remaining -= r;
            }
        }
    }

    private static void readCustomCompressedBlock(PgBinaryReader binIn, int comp, String zstdExe, StreamConsumer consumer) throws IOException {
        ChunkedBlockInputStream chunkIn = new ChunkedBlockInputStream(binIn);
        if (comp == COMP_NONE) {
            consumer.accept(chunkIn);
            chunkIn.drainRemaining();
        } else if (comp == COMP_GZIP) {
            // In -Fc format, PostgreSQL writes a standard zlib stream (deflateInit/inflateInit, with zlib header — NOT gzip file header and NOT raw deflate)
            try (InflaterInputStream inf = new InflaterInputStream(chunkIn, new Inflater(false), 65536)) {
                consumer.accept(inf);
            } finally {
                chunkIn.drainRemaining();
            }
        } else if (comp == COMP_ZSTD) {
            ManagedProcess p = ManagedProcess.start(zstdExe, "-dc");
            StreamPump feeder = StreamPump.start(chunkIn, p.getOutputStream());
            boolean failed = false;
            try (InputStream in = new BufferedInputStream(p.getInputStream(), 65536)) {
                consumer.accept(in);
            } catch (Throwable t) {
                failed = true;
                p.kill();
                throw t;
            } finally {
                feeder.joinQuietly();
                if (failed) {
                    p.kill();
                } else {
                    IOException err = null;
                    try {
                        chunkIn.drainRemaining();
                    } catch (IOException e) {
                        err = e;
                    }
                    try {
                        p.finish("zstd -dc");
                    } catch (IOException e) {
                        if (err == null) err = e;
                    }
                    if (feeder.readError != null && err == null) {
                        err = feeder.readError;
                    }
                    if (err != null) throw err;
                }
            }
        } else {
            throw new IOException("Unsupported compression algorithm in -Fc dump: " + comp);
        }
    }

    private static void writeCustomCompressedBlock(PgBinaryWriter binOut, int comp, String zstdExe, StreamWriter writer) throws IOException {
        ChunkedBlockOutputStream chunkOut = new ChunkedBlockOutputStream(binOut);
        if (comp == COMP_NONE) {
            writer.write(chunkOut);
            chunkOut.finishBlock();
        } else if (comp == COMP_GZIP) {
            DeflaterOutputStream def = new DeflaterOutputStream(chunkOut, new Deflater(Deflater.DEFAULT_COMPRESSION, false), 65536);
            writer.write(def);
            def.finish();
            def.flush();
            chunkOut.finishBlock();
        } else if (comp == COMP_ZSTD) {
            ManagedProcess p = ManagedProcess.start(zstdExe, "-3", "-q");
            IOException[] drainErr = new IOException[1];
            Thread drainer = new Thread(() -> {
                try (InputStream pin = p.getInputStream()) {
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = pin.read(buf)) != -1) {
                        chunkOut.write(buf, 0, r);
                    }
                } catch (IOException e) {
                    drainErr[0] = e;
                }
            });
            drainer.start();
            boolean failed = false;
            try (OutputStream pout = new BufferedOutputStream(p.getOutputStream(), 65536)) {
                writer.write(pout);
            } catch (Throwable t) {
                failed = true;
                p.kill();
                throw t;
            } finally {
                joinQuietly(drainer);
                if (failed) {
                    p.kill();
                } else {
                    p.finish("zstd -3");
                }
            }
            if (drainErr[0] != null) throw drainErr[0];
            chunkOut.finishBlock();
        } else {
            throw new IOException("Unsupported compression algorithm in -Fc dump: " + comp);
        }
    }

    private static void transformCustomCompressedBlock(PgBinaryReader binIn,
                                                       PgBinaryWriter binOut,
                                                       int comp,
                                                       String zstdExe,
                                                       StreamTransformer transformer) throws IOException {
        ChunkedBlockInputStream chunkIn = new ChunkedBlockInputStream(binIn);
        ChunkedBlockOutputStream chunkOut = new ChunkedBlockOutputStream(binOut);

        if (comp == COMP_NONE) {
            transformer.transform(chunkIn, chunkOut);
            chunkIn.drainRemaining();
            chunkOut.finishBlock();
        } else if (comp == COMP_GZIP) {
            Inflater inflater = new Inflater(false);
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
            try {
                InflaterInputStream inf = new InflaterInputStream(chunkIn, inflater, 65536);
                DeflaterOutputStream def = new DeflaterOutputStream(chunkOut, deflater, 65536);
                transformer.transform(inf, def);
                def.finish();
                def.flush();
                chunkIn.drainRemaining();
                chunkOut.finishBlock();
            } finally {
                inflater.end();
                deflater.end();
            }
        } else if (comp == COMP_ZSTD) {
            ManagedProcess dec = ManagedProcess.start(zstdExe, "-dc");
            ManagedProcess enc = null;
            StreamPump feeder = null;
            Thread drainer = null;
            IOException[] drainErr = new IOException[1];
            boolean failed = false;
            try {
                enc = ManagedProcess.start(zstdExe, "-3", "-q");
                feeder = StreamPump.start(chunkIn, dec.getOutputStream());
                final ManagedProcess encRef = enc;
                drainer = new Thread(() -> {
                    try (InputStream pin = encRef.getInputStream()) {
                        byte[] buf = new byte[65536];
                        int r;
                        while ((r = pin.read(buf)) != -1) {
                            chunkOut.write(buf, 0, r);
                        }
                    } catch (IOException e) {
                        drainErr[0] = e;
                    }
                });
                drainer.start();
                try (InputStream in = new BufferedInputStream(dec.getInputStream(), 65536);
                     OutputStream out = new BufferedOutputStream(enc.getOutputStream(), 65536)) {
                    transformer.transform(in, out);
                }
            } catch (Throwable t) {
                failed = true;
                dec.kill();
                if (enc != null) {
                    enc.kill();
                }
                throw t;
            } finally {
                if (feeder != null) {
                    feeder.joinQuietly();
                }
                if (drainer != null) {
                    joinQuietly(drainer);
                }
                if (failed) {
                    dec.kill();
                    if (enc != null) {
                        enc.kill();
                    }
                } else {
                    IOException err = null;
                    try {
                        chunkIn.drainRemaining();
                    } catch (IOException e) {
                        err = e;
                    }
                    try {
                        dec.finish("zstd -dc");
                    } catch (IOException e) {
                        if (err == null) err = e;
                    }
                    if (enc != null) {
                        try {
                            enc.finish("zstd -3");
                        } catch (IOException e) {
                            if (err == null) err = e;
                        }
                    }
                    if (feeder != null && feeder.readError != null && err == null) {
                        err = feeder.readError;
                    }
                    if (drainErr[0] != null && err == null) {
                        err = drainErr[0];
                    }
                    if (err != null) throw err;
                }
            }
            chunkOut.finishBlock();
        } else {
            throw new IOException("Unsupported compression algorithm in -Fc dump: " + comp);
        }
    }

    // ==================== Utility helpers ====================

    private static void recordMissingTablesWarnings(Set<String> presentTables, AnonymizeConfig config, AnonymizeReport report) {
        for (TablePlan plan : config.tablePlans.values()) {
            if (!presentTables.contains(plan.tableName)) {
                report.warnings.add("Configured table not found in dump (skipped): " + plan.tableName);
            }
        }
    }

    private static void copyOrHardLink(Path src, Path dst, boolean useHardLinks, AtomicInteger hardLinkedCount) throws IOException {
        if (useHardLinks) {
            try {
                Files.createLink(dst, src);
                hardLinkedCount.incrementAndGet();
                return;
            } catch (IOException | UnsupportedOperationException ignored) {
                // Fallback to copy (e.g. cross-device or CIFS/SMB share)
            }
        }
        Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES);
    }

    private static void deleteRecursivelyIfExists(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        if (Files.isDirectory(path)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(path)) {
                for (Path child : ds) {
                    deleteRecursivelyIfExists(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }

    private static class ManagedProcess {
        private final Process process;
        private final ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        private final Thread stderrDrainer;

        private ManagedProcess(Process process) {
            this.process = process;
            this.stderrDrainer = new Thread(() -> {
                try (InputStream err = process.getErrorStream()) {
                    byte[] buf = new byte[1024];
                    int r;
                    while ((r = err.read(buf)) != -1) {
                        if (stderrBuf.size() < 8192) {
                            stderrBuf.write(buf, 0, Math.min(r, 8192 - stderrBuf.size()));
                        }
                    }
                } catch (IOException ignored) {
                }
            });
            this.stderrDrainer.setDaemon(true);
            this.stderrDrainer.start();
        }

        static ManagedProcess start(String... cmd) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            try {
                return new ManagedProcess(pb.start());
            } catch (IOException e) {
                throw new IOException("Failed to start external tool '" + cmd[0] + "' (required for zstd-compressed dumps): " + e.getMessage(), e);
            }
        }

        InputStream getInputStream() {
            return process.getInputStream();
        }

        OutputStream getOutputStream() {
            return process.getOutputStream();
        }

        void finish(String label) throws IOException {
            try {
                int rc = process.waitFor();
                joinQuietly(stderrDrainer);
                if (rc != 0) {
                    String errMsg = stderrBuf.toString(StandardCharsets.UTF_8.name()).trim();
                    throw new IOException(label + " exited with code " + rc + (errMsg.isEmpty() ? "" : ": " + errMsg));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                kill();
                throw new IOException(label + " interrupted", e);
            } finally {
                process.destroy();
            }
        }

        void kill() {
            process.destroyForcibly();
            joinQuietly(stderrDrainer);
        }
    }

    private static class StreamPump {
        private final Thread thread;
        volatile IOException readError;

        private StreamPump(InputStream in, OutputStream out) {
            this.thread = new Thread(() -> {
                try (OutputStream closeOut = out) {
                    byte[] buf = new byte[65536];
                    while (true) {
                        int r;
                        try {
                            r = in.read(buf);
                        } catch (IOException e) {
                            readError = e;
                            break;
                        }
                        if (r == -1) {
                            break;
                        }
                        closeOut.write(buf, 0, r);
                    }
                } catch (IOException ignored) {
                    // Downstream write pipe closed (e.g. zstd finished or failed)
                }
            });
            this.thread.start();
        }

        static StreamPump start(InputStream in, OutputStream out) {
            return new StreamPump(in, out);
        }

        void joinQuietly() {
            PgDumpArchive.joinQuietly(thread);
        }
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        return s;
    }

    private static void copyExactBytes(InputStream in, OutputStream out, long count) throws IOException {
        byte[] buf = new byte[65536];
        long remaining = count;
        while (remaining > 0) {
            int toRead = (int) Math.min(remaining, buf.length);
            int r = in.read(buf, 0, toRead);
            if (r < 0) {
                throw new EOFException("Unexpected EOF copying archive header");
            }
            out.write(buf, 0, r);
            remaining -= r;
        }
    }

    private static int readUnsignedByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("Unexpected EOF reading byte");
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) throw new EOFException("Unexpected EOF");
            off += r;
        }
    }

    private static void encodeLittleEndian(long value, byte[] buf) {
        for (int i = 0; i < buf.length; i++) {
            buf[i] = (byte) ((value >>> (8 * i)) & 0xFF);
        }
    }

    // ==================== Low-level binary stream wrappers ====================

    private static class PgBinaryReader {
        private final InputStream in;
        private final int intSize;
        private final int offSize;

        PgBinaryReader(InputStream in, int intSize, int offSize) {
            this.in = in;
            this.intSize = intSize;
            this.offSize = offSize;
        }

        int readInt() throws IOException {
            int sign = readUnsignedByte(in);
            int val = 0;
            for (int i = 0; i < intSize; i++) {
                int b = readUnsignedByte(in);
                val |= (b << (8 * i));
            }
            return sign != 0 ? -val : val;
        }

        long readOffset() throws IOException {
            long val = 0;
            for (int i = 0; i < offSize; i++) {
                long b = readUnsignedByte(in);
                val |= (b << (8 * i));
            }
            return val;
        }

        String readStr() throws IOException {
            int len = readInt();
            if (len < 0) {
                return null;
            }
            if (len > MAX_TOC_STRING_LEN) {
                throw new IOException("Invalid string length in PGDMP TOC: " + len);
            }
            if (len == 0) {
                return "";
            }
            byte[] buf = new byte[len];
            readFully(in, buf);
            return new String(buf, StandardCharsets.UTF_8);
        }

        int readRaw(byte[] buf, int off, int len) throws IOException {
            return in.read(buf, off, len);
        }
    }

    private static class PgBinaryWriter {
        private final OutputStream out;
        private final int intSize;

        PgBinaryWriter(OutputStream out, int intSize, int offSize) {
            this.out = out;
            this.intSize = intSize;
        }

        void writeByte(int b) throws IOException {
            out.write(b);
        }

        void writeInt(int val) throws IOException {
            int sign = 0;
            int abs = val;
            if (val < 0) {
                sign = 1;
                abs = -val;
            }
            out.write(sign);
            for (int i = 0; i < intSize; i++) {
                out.write((abs >>> (8 * i)) & 0xFF);
            }
        }

        void writeRaw(byte[] buf, int off, int len) throws IOException {
            out.write(buf, off, len);
        }
    }

    private static class ChunkedBlockInputStream extends InputStream {
        private final PgBinaryReader binIn;
        private int chunkRemaining = 0;
        private boolean eof = false;

        ChunkedBlockInputStream(PgBinaryReader binIn) {
            this.binIn = binIn;
        }

        private boolean ensureChunk() throws IOException {
            if (eof) return false;
            while (chunkRemaining == 0) {
                int len = binIn.readInt();
                if (len == 0) {
                    eof = true;
                    return false;
                }
                chunkRemaining = len;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            int r = read(b, 0, 1);
            return r < 0 ? -1 : (b[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (!ensureChunk()) return -1;
            int toRead = Math.min(len, chunkRemaining);
            int r = binIn.readRaw(b, off, toRead);
            if (r < 0) throw new EOFException("Unexpected EOF inside PGDMP chunk");
            chunkRemaining -= r;
            return r;
        }

        void drainRemaining() throws IOException {
            byte[] skipBuf = new byte[8192];
            while (read(skipBuf, 0, skipBuf.length) != -1) {
                // drain until 0-length terminator is consumed
            }
        }
    }

    private static class ChunkedBlockOutputStream extends OutputStream {
        private final PgBinaryWriter binOut;
        private final byte[] buffer = new byte[CUSTOM_CHUNK_SIZE];
        private int pos = 0;
        private boolean finished = false;

        ChunkedBlockOutputStream(PgBinaryWriter binOut) {
            this.binOut = binOut;
        }

        @Override
        public void write(int b) throws IOException {
            buffer[pos++] = (byte) b;
            if (pos == buffer.length) {
                flushChunk();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int space = buffer.length - pos;
                int n = Math.min(space, len);
                System.arraycopy(b, off, buffer, pos, n);
                pos += n;
                off += n;
                len -= n;
                if (pos == buffer.length) {
                    flushChunk();
                }
            }
        }

        private void flushChunk() throws IOException {
            if (pos > 0) {
                binOut.writeInt(pos);
                binOut.writeRaw(buffer, 0, pos);
                pos = 0;
            }
        }

        void finishBlock() throws IOException {
            if (!finished) {
                flushChunk();
                binOut.writeInt(0);
                finished = true;
            }
        }

        @Override
        public void flush() throws IOException {
            flushChunk();
        }
    }

    private static class CountingInputStream extends FilterInputStream {
        private long bytesRead = 0;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long getBytesRead() {
            return bytesRead;
        }

        @Override
        public int read() throws IOException {
            int r = super.read();
            if (r >= 0) bytesRead++;
            return r;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int r = super.read(b, off, len);
            if (r > 0) bytesRead += r;
            return r;
        }
    }

    private static class CountingOutputStream extends FilterOutputStream {
        private long bytesWritten = 0;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        long getBytesWritten() {
            return bytesWritten;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            bytesWritten++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            bytesWritten += len;
        }
    }

    private static class RandomAccessFileInputStream extends InputStream {
        private final RandomAccessFile raf;

        RandomAccessFileInputStream(RandomAccessFile raf) {
            this.raf = raf;
        }

        @Override
        public int read() throws IOException {
            return raf.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return raf.read(b, off, len);
        }
    }
}
