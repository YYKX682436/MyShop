package com.myshop.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarUtils;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

@Component
public class RestoreArchive {
    private static final long MAX_EXPANDED = 32L << 30;
    private final BackupArchive database;
    private final ObjectMapper json;

    public RestoreArchive(BackupArchive database, ObjectMapper json) {
        this.database = database;
        this.json = json;
    }

    boolean preflight(Path dir, String password) throws Exception {
        var decrypt = BackupArchive.command("openssl", "enc", "-d", "-aes-256-cbc", "-pbkdf2", "-iter", "100000",
                "-md", "sha256", "-salt", "-pass", "env:BACKUP_PASSPHRASE", "-in", "upload.enc", "-out", "backup.gz");
        decrypt.environment().put("BACKUP_PASSPHRASE", password);
        run(decrypt, dir, "解密失败，请检查备份密码和文件");
        Files.delete(dir.resolve("upload.enc"));
        run(BackupArchive.command("gzip", "-t", "backup.gz"), dir, "压缩包损坏");
        Path unpacked = Files.createDirectory(dir.resolve("archive"));
        try (var gzip = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(dir.resolve("backup.gz")), 65536))) {
            unpack(gzip, unpacked);
        }
        Files.delete(dir.resolve("backup.gz"));
        var manifest = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(Files.readAllBytes(unpacked.resolve("manifest.json")));
        if (manifest == null || !manifest.path("include_media").isBoolean()
                || !BackupArchive.ALGORITHM.equals(manifest.path("encryption").textValue())
                || manifest.path("postgresql_version").asText("").isBlank()) throw invalid();
        Instant created = Instant.parse(manifest.path("created_at_utc").asText());
        if (!created.equals(java.time.OffsetDateTime.parse(manifest.path("created_at_shanghai").asText()).toInstant())) throw invalid();
        boolean media = manifest.get("include_media").booleanValue();
        for (String root : List.of("uploads", "private-uploads"))
            if (Files.isDirectory(unpacked.resolve(root)) != media) throw invalid();

        Path dump = unpacked.resolve("database.dump");
        try (var stream = Files.newInputStream(dump)) {
            if (!Arrays.equals(stream.readNBytes(5), "PGDMP".getBytes(StandardCharsets.US_ASCII))) throw invalid();
        }
        Path toc = dir.resolve("toc");
        run(BackupArchive.command("pg_restore", "--list", "database.dump").redirectOutput(toc.toFile()), unpacked, "数据库快照目录损坏");
        Set<String> required = new HashSet<>(Set.of("flyway_schema_history"));
        try (var contract = RestoreArchive.class.getResourceAsStream("/db/production-schema-contract.json")) {
            if (contract == null) throw new IOException("无法读取商城结构契约");
            json.readTree(contract).required("tables").fieldNames().forEachRemaining(required::add);
        }
        var table = java.util.regex.Pattern.compile("^\\d+; \\d+ \\d+ TABLE DATA public (\\w+) .*$");
        try (var lines = Files.lines(toc)) {
            lines.map(table::matcher).filter(java.util.regex.Matcher::matches)
                    .forEach(match -> required.remove(match.group(1)));
        }
        if (!required.isEmpty()) throw new IOException("数据库快照缺少商城数据表，请核对备份和应用版本");
        // --list only reads the TOC. Expand all data before acquiring the maintenance gate.
        run(BackupArchive.command("pg_restore", "--file=/dev/null", "database.dump"), unpacked, "数据库快照内容损坏");
        return media;
    }

    void restoreDatabase(Path archive) throws Exception {
        var restore = database.postgresCommand("pg_restore", "--clean", "--if-exists", "--exit-on-error",
                "--single-transaction", "--no-owner", "--no-privileges", "--no-password", "database.dump");
        var args = new ArrayList<>(restore.command());
        args.add(1, "--dbname=" + restore.environment().get("PGDATABASE"));
        restore.command(args);
        restore.environment().merge("PGOPTIONS", " -c lock_timeout=30s", String::concat);
        run(restore, archive, "数据库还原失败，请核对 PostgreSQL 版本、磁盘空间及外部连接");
    }

    static void run(ProcessBuilder builder, Path dir, String error) throws Exception {
        if (builder.redirectOutput() == ProcessBuilder.Redirect.PIPE) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process child = builder.directory(dir.toFile()).start();
        try {
            child.getOutputStream().close();
            if (!child.waitFor(2, TimeUnit.HOURS) || child.exitValue() != 0) throw new IOException(error);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    static IOException invalid() { return new IOException("备份条目或清单格式非法"); }

    // Read the exporter’s POSIX tar format. Validate raw names and bounded local PAX
    // overrides before a tar library can normalize an absolute path or hide a special entry.
    static void unpack(InputStream input, Path root) throws IOException {
        byte[] zero = new byte[512];
        Map<String,String> pax = Map.of();
        long expanded = 0;
        for (int count = 0; count < 250000; count++) {
            byte[] header = input.readNBytes(512);
            if (Arrays.equals(header, zero)) {
                if (!pax.isEmpty() || !Arrays.equals(input.readNBytes(512), zero)) throw invalid();
                byte[] padding = new byte[8192];
                for (int n; (n = input.read(padding)) != -1;)
                    for (int i = 0; i < n; i++) if (padding[i] != 0) throw invalid();
                return;
            }
            if (header.length != 512 || !TarUtils.verifyCheckSum(header)) throw invalid();
            var entry = new TarArchiveEntry(header);
            String raw = entry.getName();
            // Commons Compress labels local PAX metadata "./PaxHeaders.X/...".
            validateRelative(header[156] == 'x' && raw.startsWith("./") ? raw.substring(2) : raw);
            long size = entry.getSize();
            int type = header[156];
            if (type == 'x') {
                if (!pax.isEmpty() || size <= 0 || size > 65536) throw invalid();
                pax = readPax(input.readNBytes((int)size));
            } else {
                String name = pax.getOrDefault("path", raw);
                if (pax.containsKey("size")) {
                    try { size = Long.parseLong(pax.get("size")); }
                    catch (NumberFormatException invalidSize) { throw invalid(); }
                }
                pax = Map.of();
                validateRelative(name);
                if (type != 0 && type != '0' && type != '5') throw invalid();
                boolean directory = type == '5';
                if (!directory && name.endsWith("/")) throw invalid();
                if (directory && name.endsWith("/")) name = name.substring(0, name.length()-1);
                if (size < 0 || size > MAX_EXPANDED - expanded) throw invalid();
                expanded += size;
                boolean metadata = name.equals("manifest.json") || name.equals("database.dump");
                boolean mediaRoot = name.equals("uploads") || name.equals("private-uploads");
                boolean mediaChild = name.startsWith("uploads/") || name.startsWith("private-uploads/");
                if ((!metadata && !mediaRoot && !mediaChild) || (metadata && directory) || (mediaRoot && !directory))
                    throw invalid();
                if (name.equals("manifest.json") && size > 65536) throw invalid();
                Path target = root.resolve(name);
                if (directory) {
                    if (size != 0) throw invalid();
                    Files.createDirectory(target);
                } else {
                    // Exporter always writes parent directories first. No links are created.
                    try (var out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                        copyExactly(input, out, size);
                    }
                }
            }
            input.skipNBytes((512 - size % 512) % 512);
        }
        throw invalid();
    }

    static void copyExactly(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buffer = new byte[65536];
        while (size > 0) {
            int n = in.read(buffer, 0, (int)Math.min(size, buffer.length));
            if (n < 0) throw new EOFException("文件不完整");
            out.write(buffer, 0, n);
            size -= n;
        }
    }

    private static void validateRelative(String name) throws IOException {
        if (name.endsWith("/")) name = name.substring(0, name.length()-1);
        if (name.contains("\\") || name.length() > 4096 || name.matches("^[A-Za-z]:.*")) throw invalid();
        for (String part : name.split("/", -1))
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.chars().anyMatch(Character::isISOControl)) throw invalid();
    }

    private static Map<String,String> readPax(byte[] data) throws IOException {
        Map<String,String> values = new HashMap<>();
        for (int start = 0; start < data.length;) {
            int space = start;
            while (space < data.length && data[space] >= '0' && data[space] <= '9') space++;
            if (space == start || space-start > 5 || space >= data.length || data[space] != ' ') throw invalid();
            int end = start + Integer.parseInt(new String(data, start, space-start, StandardCharsets.US_ASCII));
            if (end <= space+2 || end > data.length || data[end-1] != '\n') throw invalid();
            String field = new String(data, space+1, end-space-2, StandardCharsets.UTF_8);
            int eq = field.indexOf('=');
            if (eq <= 0) throw invalid();
            String key = field.substring(0, eq);
            if (!Set.of("path", "size", "mtime", "ctime", "atime", "LIBARCHIVE.creationtime").contains(key) || values.put(key, field.substring(eq+1)) != null) throw invalid();
            start = end;
        }
        return values;
    }
}
