package com.myshop.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myshop.context.RequestContext;
import com.myshop.exception.BusinessException;
import com.myshop.service.ManagedMediaReferences;
import com.myshop.service.MediaLegacyIndexer;
import com.myshop.service.UploadStorage;
import com.myshop.service.impl.IntegrationPostgres;
import com.myshop.supplier.SupplierSecretCipher;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;

import com.myshop.config.CsrfCookieFilter;
import com.myshop.service.AuthCookieService;
import jakarta.servlet.http.Cookie;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("postgresAvailable")
class BackupArchivePostgresTest {
    static final IntegrationPostgres PG = new IntegrationPostgres();
    static boolean postgresAvailable() { return PG.available(); }
    @AfterAll static void stop() { PG.close(); }
    @AfterEach void clear() { RequestContext.clear(); }
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();

    @Test void gatedExportDecryptsAndRestoresIntoEmptyDatabase() throws Exception {
        String base = PG.getJdbcUrl();
        var source = new DriverManagerDataSource(base, PG.getUsername(), PG.getPassword());
        JdbcTemplate sql = new JdbcTemplate(source);
        Path media = Files.createDirectory(temp.resolve("public")), attachments = Files.createDirectory(temp.resolve("private"));
        Flyway flyway = Flyway.configure().dataSource(source).cleanDisabled(false).load();
        flyway.clean();
        Flyway.configure().dataSource(source).target("63").load().migrate();
        UploadStorage storage = new UploadStorage(media.toString());
        storage.initialize();
        new MediaLegacyIndexer(sql, storage, new ManagedMediaReferences(sql, "/api/uploads", "http://localhost:3000")).indexBeforeCutover();
        flyway.migrate();
        sql.execute("CREATE TABLE recovery_probe (id bigserial primary key, label text)");
        sql.update("INSERT INTO recovery_probe (label) VALUES ('restored')");
        sql.update("INSERT INTO product_categories (name) VALUES ('restore category')");
        String master = Base64.getEncoder().encodeToString(new byte[32]);
        String pass = "灾备 pass phrase ! '";
        var settings = new BackupSettings(sql, new SupplierSecretCipher(master));
        var archive = new BackupArchive(source, json, base, PG.getUsername(), PG.getPassword(), media.toString(), attachments.toString(), "test-revision");
        var operations = new BackupOperations();
        var controller = new AdminBackupController(settings, archive, operations);
        RequestContext.set(new RequestContext.UserInfo(UUID.randomUUID(), "root", "SUPER_ADMIN"));
        assertFalse(controller.status().getData().enabled());
        var denied = new MockHttpServletResponse();
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.export(true, "same-origin", denied)).getHttpStatus().value());
        controller.toggle(new AdminBackupController.Toggle(true));
        assertEquals(409, assertThrows(BusinessException.class, () -> controller.export(true, "same-origin", denied)).getHttpStatus().value());
        assertEquals(0, denied.getContentAsByteArray().length);
        assertThrows(BusinessException.class, () -> settings.setPassword("a password\nwith newline"));
        controller.password(new AdminBackupController.Password("earlier password"));
        String safeResponse = json.writeValueAsString(controller.password(new AdminBackupController.Password(pass)).getData());
        assertEquals(Set.of("enabled", "backup_password_configured"), json.readValue(safeResponse, Map.class).keySet());
        assertTrue(json.readTree(safeResponse).get("backup_password_configured").asBoolean());
        String stored = sql.queryForObject("SELECT encrypted_password FROM backup_settings", String.class);
        assertFalse(stored.contains(pass));
        assertEquals(pass, new SupplierSecretCipher(master).decrypt(stored));

        Path fixture = Files.writeString(temp.resolve(".env"), "DB_PASSWORD=local-test-only");
        Files.createSymbolicLink(media.resolve("outside"), fixture);
        Files.copy(fixture, media.resolve(".env"));
        Files.writeString(media.resolve("照片.txt"), "photo");
        Files.writeString(attachments.resolve("note.txt"), "private");

        for (boolean include : List.of(false, true)) {
            var response = new MockHttpServletResponse();
            controller.export(include, "same-origin", response);
            assertEquals("private, no-store", response.getHeader("Cache-Control"));
            assertTrue(response.getHeader("Content-Disposition").endsWith(".tar.gz.enc\""));
            Path client = Files.createDirectory(temp.resolve("client-" + include));
            Files.write(client.resolve("backup.enc"), response.getContentAsByteArray());
            assertEquals("Salted__", new String(response.getContentAsByteArray(), 0, 8, java.nio.charset.StandardCharsets.US_ASCII));
            run(client, Map.of("TEST_PASSPHRASE", pass), "openssl", "enc", "-d", "-aes-256-cbc", "-pbkdf2", "-iter", "100000",
                    "-md", "sha256", "-pass", "env:TEST_PASSPHRASE", "-in", "backup.enc", "-out", "backup.tar.gz");
            run(client, Map.of(), "tar", "-xzf", "backup.tar.gz");
            var manifest = json.readTree(client.resolve("manifest.json").toFile());
            assertEquals(include, manifest.get("include_media").asBoolean());
            assertEquals("test-revision", manifest.get("git_sha").asText());
            assertTrue(manifest.hasNonNull("postgresql_version"));
            assertFalse(Files.exists(client.resolve("uploads/outside")));
            assertFalse(Files.exists(client.resolve("uploads/.env")));
            assertEquals(include, Files.exists(client.resolve("uploads")));
            assertEquals(include, Files.exists(client.resolve("private-uploads")));
            if (include) {
                assertEquals("photo", Files.readString(client.resolve("uploads/照片.txt")));
                assertEquals("private", Files.readString(client.resolve("private-uploads/note.txt")));
                restore(client, sql, base);
            }
        }
        // Disconnect after the first write. The next export must be able to use the released resources.
        var before = ProcessHandle.current().descendants().map(ProcessHandle::pid).toList();
        try (var lock = source.getConnection(); var statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute("LOCK TABLE recovery_probe IN ACCESS EXCLUSIVE MODE");
            assertThrows(IOException.class, () -> archive.write(pass, true, Instant.now(), new OutputStream() {
                @Override public void write(int b) throws IOException { throw new IOException("client disconnected"); }
            }));
            String sessions = "SELECT count(*) FROM pg_stat_activity WHERE application_name='pg_dump' AND datname=current_database()";
            for (int i = 0; i < 50 && sql.queryForObject(sessions, Integer.class) > 0; i++) Thread.sleep(100);
            assertEquals(0, sql.queryForObject(sessions, Integer.class));
            lock.rollback();
        }
        assertTrue(ProcessHandle.current().descendants().allMatch(p -> before.contains(p.pid())));
        controller.export(false, "same-origin", new MockHttpServletResponse());
        controller.toggle(new AdminBackupController.Toggle(false));
        assertThrows(BusinessException.class, () -> controller.export(false, "same-origin", new MockHttpServletResponse()));
        try (var entries = Files.list(temp)) {
            assertEquals(Set.of(".env", "public", "private", "client-true", "client-false"),
                    entries.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toSet()));
        }
        Path work = Files.createDirectory(temp.resolve("restore-work"));
        var imports = new BackupImports(operations, new RestoreArchive(archive, json), media.toString(),
                attachments.toString(), work.toString());

        Path backup = temp.resolve("client-true/backup.enc");
        sql.update("DELETE FROM product_categories WHERE name='restore category'");
        sql.update("UPDATE recovery_probe SET label='current'");
        Files.delete(media.resolve("照片.txt"));
        Files.writeString(attachments.resolve("note.txt"), "current private");
        var wrong = importFile(imports, backup, "wrong password");
        assertEquals("invalid", wrong.phase());
        assertFalse(wrong.message().isBlank());
        assertEquals("current", sql.queryForObject("SELECT label FROM recovery_probe", String.class));
        assertFalse(Files.exists(media.resolve("照片.txt")));
        assertEquals("current private", Files.readString(attachments.resolve("note.txt")));
        assertEmpty(work);

        // A target-only dependent view makes pg_restore --clean fail after media was switched.
        sql.execute("CREATE VIEW current_probe AS SELECT label FROM recovery_probe");
        assertEquals("failed", importFile(imports, backup, pass).phase());
        assertEquals("current", sql.queryForObject("SELECT label FROM current_probe", String.class));
        assertFalse(Files.exists(media.resolve("照片.txt")));
        assertEquals("current private", Files.readString(attachments.resolve("note.txt")));
        assertEmpty(work);
        sql.execute("DROP VIEW current_probe");

        var databaseOnly = importFile(imports, temp.resolve("client-false/backup.enc"), pass);
        assertEquals("complete", databaseOnly.phase(), databaseOnly.message());
        assertEquals("restored", sql.queryForObject("SELECT label FROM recovery_probe", String.class));
        assertFalse(Files.exists(media.resolve("照片.txt")));
        assertEquals("current private", Files.readString(attachments.resolve("note.txt")));
        assertEmpty(work);

        var full = importFile(imports, backup, pass);
        assertEquals("complete", full.phase(), full.message());
        assertEquals(1, sql.queryForObject("SELECT count(*) FROM product_categories WHERE name='restore category'", Integer.class));
        assertEquals(2L, sql.queryForObject("SELECT nextval('recovery_probe_id_seq')", Long.class));
        assertEquals(80, sql.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL", Integer.class));
        assertEquals("photo", Files.readString(media.resolve("照片.txt")));
        assertEquals("private", Files.readString(attachments.resolve("note.txt")));
        assertFalse(Files.exists(media.resolve("outside"), LinkOption.NOFOLLOW_LINKS));
        assertEmpty(work);
        byte[] otherKey = new byte[32]; new java.security.SecureRandom().nextBytes(otherKey);
        var otherSettings = new BackupSettings(sql, new SupplierSecretCipher(Base64.getEncoder().encodeToString(otherKey)));
        assertFalse(otherSettings.status().passwordConfigured());
        assertEquals(409, assertThrows(BusinessException.class, otherSettings::exportPassword).getHttpStatus().value());
        assertTrue(otherSettings.setPassword("replacement password").passwordConfigured());
    }

    static void assertEmpty(Path work) throws IOException {
        try (var entries = Files.list(work)) { assertEquals(0, entries.count()); }
    }

    private BackupImports.Status importFile(BackupImports imports, Path backup, String pass) throws Exception {
        long size = Files.size(backup);
        var cookies = new AuthCookieService(false);
        var mvc = MockMvcBuilders.standaloneSetup(new AdminRestoreController(imports, cookies))
                .addFilters(new RestoreMaintenanceFilter(imports, cookies, json, "https://shop.example"), new CsrfCookieFilter(json))
                .defaultRequest(get("/").header("Host","shop.example").header("Sec-Fetch-Site","same-origin")
                        .header("X-CSRF-Token","csrf").cookie(new Cookie("myshop_csrf","csrf"),
                                new Cookie("myshop_access_token","fixture-cookie"))).build();
        String path = "/admin/backup/import";
        var opened = mvc.perform(post(path).contentType("application/json").content(json.writeValueAsBytes(Map.of("size",size))))
                .andExpect(status().isOk()).andReturn();
        var ticket = json.readTree(opened.getResponse().getContentAsByteArray()).required("data");
        String id = ticket.required("id").textValue();
        int chunkSize = ticket.required("chunk_size").intValue();
        assertEquals(BackupImports.CHUNK, chunkSize);
        try (var stream = Files.newInputStream(backup)) {
            for (long offset = 0; offset < size; offset += chunkSize) {
                mvc.perform(put(path+"/chunk").header(AdminRestoreController.TICKET,id).param("offset",String.valueOf(offset))
                        .contentType("application/octet-stream").content(stream.readNBytes(chunkSize))).andExpect(status().isOk());
            }
        }
        mvc.perform(post(path+"/execute").header(AdminRestoreController.TICKET,id).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("password",pass,"confirmed",true)))).andExpect(status().isOk());
        imports.shutdown();
        assertNull(imports.receipt(id, "another-cookie"));
        var reply = mvc.perform(get(path+"/status").header(AdminRestoreController.TICKET,id)).andReturn().getResponse();
        var result = json.treeToValue(json.readTree(reply.getContentAsByteArray()).required("data"), BackupImports.Status.class);
        assertEquals(AdminRestoreController.httpStatus(result), reply.getStatus());
        return result;
    }

    @Test void slowMeasurementKeepsTheDownloadAliveAndProducesReadableGzipMembers() throws Exception {
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        var db = new JdbcTemplate(source);
        String table = "measurement_probe_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("CREATE TABLE " + table + " (id int)");
        var archive = new BackupArchive(source, json, PG.getJdbcUrl(), PG.getUsername(), PG.getPassword(),
                temp.toString(), temp.toString(), "test");
        String password = "slow-test-password";
        var firstByte = new java.util.concurrent.CountDownLatch(1);
        Path encrypted = temp.resolve("slow.enc");
        try (var connection = source.getConnection();
             var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
             var file = Files.newOutputStream(encrypted)) {
            connection.setAutoCommit(false);
            try (var lock = connection.createStatement()) { lock.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE"); }
            var result = workers.submit(() -> {
                archive.write(password, false, Instant.now(), new FilterOutputStream(file) {
                    @Override public void write(byte[] bytes, int off, int len) throws IOException {
                        out.write(bytes, off, len);
                        firstByte.countDown();
                    }
                });
                return null;
            });
            try {
                assertTrue(firstByte.await(20, java.util.concurrent.TimeUnit.SECONDS), "must stream while the database is locked");
            } finally { connection.rollback(); }
            result.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally { db.execute("DROP TABLE " + table); }
        run(temp, Map.of("TEST_PASSPHRASE", password), "openssl", "enc", "-d", "-aes-256-cbc", "-pbkdf2",
                "-iter", "100000", "-md", "sha256", "-pass", "env:TEST_PASSPHRASE", "-in", "slow.enc", "-out", "slow.tgz");
        run(temp, Map.of(), "gzip", "-t", "slow.tgz");
        run(temp, Map.of(), "tar", "-xzf", "slow.tgz");
        run(temp, Map.of(), "pg_restore", "--list", "database.dump");
        assertFalse(json.readTree(temp.resolve("manifest.json").toFile()).get("include_media").asBoolean());
    }

    void restore(Path client, JdbcTemplate source, String base) throws Exception {
        String name = "myshop_test_restore_" + UUID.randomUUID().toString().replace("-", "");
        String url = base.substring(0, base.lastIndexOf('/') + 1) + name;
        source.execute("CREATE DATABASE " + name);
        try {
            run(client, Map.of("PGUSER", PG.getUsername(), "PGPASSWORD", PG.getPassword()), "pg_restore",
                    "--exit-on-error", "--single-transaction", "--no-owner", "--no-privileges",
                    "-d", url.substring("jdbc:".length()), "database.dump");
            var restored = new JdbcTemplate(new DriverManagerDataSource(url, PG.getUsername(), PG.getPassword()));
            assertEquals("restored", restored.queryForObject("SELECT label FROM recovery_probe", String.class));
            assertEquals(2L, restored.queryForObject("SELECT nextval('recovery_probe_id_seq')", Long.class));
            assertEquals(80, restored.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL", Integer.class));
            assertTrue(restored.queryForObject("SELECT enabled FROM backup_settings", Boolean.class));
            assertEquals(source.queryForObject("SELECT count(*) FROM pg_tables WHERE schemaname='public'", Integer.class),
                    restored.queryForObject("SELECT count(*) FROM pg_tables WHERE schemaname='public'", Integer.class));
        } finally { source.execute("DROP DATABASE " + name); }
    }

    static void run(Path cwd, Map<String, String> env, String... args) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(args).directory(cwd.toFile()).redirectErrorStream(true);
        builder.environment().putAll(env);
        Process process = builder.start();
        try (var out = process.getInputStream()) {
            String diagnostic = new String(out.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), diagnostic);
        }
    }
}
