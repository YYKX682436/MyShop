package com.myshop.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipParameters;
import org.apache.commons.io.output.CloseShieldOutputStream;
import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.postgresql.jdbc.SslMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;

@Component
public class BackupArchive {
    static final String ALGORITHM = "openssl enc -aes-256-cbc -pbkdf2 -iter 100000 -md sha256 -salt";
    private final DataSource dataSource;
    private final ObjectMapper json;
    private final String jdbcUrl, dbUser, dbPassword, revision;
    private final Path uploads, privateUploads;

    public BackupArchive(DataSource dataSource, ObjectMapper json,
                         @Value("${spring.datasource.url}") String jdbcUrl,
                         @Value("${spring.datasource.username}") String dbUser,
                         @Value("${spring.datasource.password:}") String dbPassword,
                         @Value("${upload.path}") String uploads,
                         @Value("${private-upload.path:./private-uploads}") String privateUploads,
                         @Value("${MYSHOP_SOURCE_SHA:}") String revision) {
        this.dataSource = dataSource;
        this.json = json;
        this.jdbcUrl = jdbcUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.uploads = Path.of(uploads);
        this.privateUploads = Path.of(privateUploads);
        this.revision = revision;
    }

    public void write(String password, boolean media, Instant now, OutputStream response) throws Exception {
        try (var jobs = new Processes(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var encrypt = command("openssl", "enc", "-aes-256-cbc", "-pbkdf2", "-iter", "100000", "-md",
                    "sha256", "-salt", "-pass", "env:BACKUP_PASSPHRASE");
            encrypt.environment().put("BACKUP_PASSPHRASE", password);
            Process encoder = jobs.start(encrypt);
            Future<?> producer = workers.submit(() -> {
                try {
                    writeArchive(encoder.getOutputStream(), jobs, media, now);
                    encoder.getOutputStream().close();
                    return null;
                } catch (Exception failed) {
                    jobs.close();
                    throw failed;
                }
            });
            try (var ciphertext = encoder.getInputStream()) {
                byte[] chunk = new byte[65536];
                for (int read; (read = ciphertext.read(chunk)) != -1;) {
                    response.write(chunk, 0, read);
                    response.flush();
                }
                producer.get();
                check(encoder, "OpenSSL");
            } finally {
                jobs.close();
                producer.cancel(true);
            }
        }
    }

    private void writeArchive(OutputStream output, Processes jobs, boolean media, Instant now) throws Exception {
        // Both pg_dump processes write to non-seekable pipes and use the same exported MVCC snapshot.
        // A standard tar header needs the exact member length before emitting its first data byte.
        try (Connection connection = dataSource.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            String snapshot, pgVersion;
            try (var statement = connection.createStatement();
                 var rs = statement.executeQuery("SELECT pg_export_snapshot(), current_setting('server_version')")) {
                rs.next();
                snapshot = rs.getString(1);
                pgVersion = rs.getString(2);
            }
            List<Process> count = jobs.pipeline(List.of(dump(snapshot), command("wc", "-c")));
            while (!count.getLast().waitFor(5, TimeUnit.SECONDS)) {
                // A legal empty gzip member keeps proxies alive and detects cancelled downloads
                // while pg_dump is measuring. Its comment passes through OpenSSL's I/O buffer.
                GzipParameters ping = new GzipParameters();
                ping.setComment(" ".repeat(16384));
                new GzipCompressorOutputStream(CloseShieldOutputStream.wrap(output), ping).close();
                output.flush();
            }
            check(count.getFirst(), "pg_dump");
            check(count.getLast(), "wc");
            long size;
            try (var bytes = count.getLast().getInputStream()) {
                size = Long.parseLong(new String(bytes.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII).trim());
            }

            try (var gzip = new GZIPOutputStream(CloseShieldOutputStream.wrap(output), 65536);
                 var tar = new TarArchiveOutputStream(gzip)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
                tar.setAddPaxHeadersForNonAsciiNames(true);
                byte[] metadata = manifest(now, pgVersion, media);
                entry(tar, "manifest.json", metadata.length);
                tar.write(metadata);
                tar.closeArchiveEntry();
                entry(tar, "database.dump", size);
                Process dump = jobs.start(dump(snapshot));
                try (var data = dump.getInputStream()) { data.transferTo(tar); }
                check(dump, "pg_dump");
                tar.closeArchiveEntry(); // rejects a short (or growing) second dump
                connection.rollback();
                connection.close();  // return the pooled connection before a potentially long media transfer
                if (media) {
                    addTree(tar, uploads, "uploads");
                    addTree(tar, privateUploads, "private-uploads");
                }
            }
        }
    }

    private byte[] manifest(Instant now, String pgVersion, boolean media) throws IOException {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("created_at_utc", now.toString());
        manifest.put("created_at_shanghai", now.atOffset(ZoneOffset.ofHours(8)).toString());
        if (!revision.isBlank()) manifest.put("git_sha", revision);
        String version = getClass().getPackage().getImplementationVersion();
        if (version != null) manifest.put("app_version", version);
        manifest.put("postgresql_version", pgVersion);
        manifest.put("include_media", media);
        manifest.put("encryption", ALGORITHM);
        return json.writeValueAsBytes(manifest);
    }

    private ProcessBuilder dump(String snapshot) throws IOException, java.sql.SQLException {
        return postgresCommand("pg_dump", "-Fc", "-Z0", "--no-password", "--lock-wait-timeout=30s", "--snapshot=" + snapshot);
    }

    ProcessBuilder postgresCommand(String... args) throws IOException, java.sql.SQLException {
        Properties defaults = new Properties();
        PGProperty.USER.set(defaults, dbUser);
        PGProperty.PASSWORD.set(defaults, dbPassword);
        Properties db = Driver.parseURL(jdbcUrl, defaults);
        if (db == null) throw new IOException("无效的 PostgreSQL 数据源配置");
        var pg = command(args);
        var env = pg.environment();
        env.put("PGHOST", PGProperty.PG_HOST.getOrDefault(db));
        env.put("PGPORT", PGProperty.PG_PORT.getOrDefault(db));
        env.put("PGDATABASE", PGProperty.PG_DBNAME.getOrDefault(db));
        env.put("PGUSER", PGProperty.USER.getOrDefault(db));
        env.put("PGPASSWORD", PGProperty.PASSWORD.getOrDefault(db));
        // A killed client can otherwise leave its PostgreSQL backend waiting on a table lock.
        env.put("PGOPTIONS", "-c client_connection_check_interval=1000");
        env.put("PGSSLMODE", SslMode.of(db).value);
        for (PGProperty tls : List.of(PGProperty.SSL_CERT, PGProperty.SSL_KEY, PGProperty.SSL_ROOT_CERT)) {
            String path = tls.getOrNull(db);
            if (path != null) env.put("PG" + tls.getName().toUpperCase(Locale.ROOT), path);
        }
        return pg;
    }

    private static void entry(TarArchiveOutputStream tar, String name, long size) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(size);
        tar.putArchiveEntry(entry);
    }

    private static void addTree(TarArchiveOutputStream tar, Path root, String prefix) throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("媒体目录不可用: " + prefix);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            private String name(Path p) { return prefix + "/" + root.relativize(p).toString(); }
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String name = name(dir);
                entry(tar, name.endsWith("/") ? name : name + "/", 0);
                tar.closeArchiveEntry();
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String filename = file.getFileName().toString();
                if (attrs.isRegularFile() && !filename.equals(".env") && !filename.startsWith(".env.")) {
                    try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        entry(tar, name(file), attrs.size());
                        input.transferTo(tar);
                        tar.closeArchiveEntry();
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static ProcessBuilder command(String... args) {
        var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        builder.environment().put("PATH", System.getenv("PATH"));
        builder.environment().put("LC_ALL", "C");
        return builder;
    }

    private static void check(Process process, String program) throws IOException, InterruptedException {
        if (process.waitFor() != 0) throw new IOException(program + " 执行失败");
    }

    // Cancellation can race with a producer starting its next process.
    private static class Processes implements AutoCloseable {
        private final List<Process> children = new ArrayList<>();
        private boolean closed;

        synchronized List<Process> pipeline(List<ProcessBuilder> commands) throws IOException {
            if (closed) throw new IOException("备份已中断");
            List<Process> processes = ProcessBuilder.startPipeline(commands);
            children.addAll(processes);
            return processes;
        }

        Process start(ProcessBuilder command) throws IOException { return pipeline(List.of(command)).getFirst(); }

        @Override public synchronized void close() {
            closed = true;
            for (Process child : children) if (child.isAlive()) child.destroyForcibly();
            for (Process child : children) child.onExit().join();
        }
    }
}
