package com.myshop.backup;

import com.myshop.constant.ErrorCode;
import com.myshop.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class BackupImports {
    static final int CHUNK = 6 << 20;
    static final long MAX_BYTES = 8L << 30;
    static final Duration TTL = Duration.ofMinutes(15);
    record Ticket(UUID id, @com.fasterxml.jackson.annotation.JsonProperty("chunk_size") int chunkSize) {}
    record Status(String phase, long received, String message) {}

    private static final class Session {
        final UUID id = UUID.randomUUID(), owner;
        final byte[] cookieHash;
        final Path directory;
        final long total;
        long received;
        String phase = "uploading", message = "";
        Instant touched = Instant.now();
        Session(UUID owner, String cookie, Path directory, long total) {
            this.owner = owner; cookieHash = hash(cookie); this.directory = directory; this.total = total;
        }
        boolean terminal() { return phase.equals("complete") || phase.equals("invalid") || phase.equals("failed"); }
    }
    private final BackupOperations operations;
    private final RestoreArchive archives;
    private final Path publicMedia, privateMedia, temp;
    // Keep completed receipts available to their initiators while a subsequent job runs.
    private final Map<UUID, Session> receipts = new LinkedHashMap<>();
    private Session current;
    private Thread worker;

    public BackupImports(BackupOperations operations, RestoreArchive archives,
                         @Value("${upload.path}") String publicMedia,
                         @Value("${private-upload.path:./private-uploads}") String privateMedia,
                         @Value("${backup.restore-temp:${java.io.tmpdir}}") String temp) {
        this.operations = operations; this.archives = archives;
        this.publicMedia = Path.of(publicMedia); this.privateMedia = Path.of(privateMedia); this.temp = Path.of(temp);
    }

    synchronized Ticket open(UUID owner, String cookie, long size) throws IOException {
        if (cookie == null || cookie.isBlank()) throw forbidden();
        if (size < 32 || size > MAX_BYTES) throw bad("备份文件须在 32 字节到 8 GiB 之间");
        operations.acquire();
        try {
            if (current != null && current.terminal()) {
                cleanup(current);
                receipts.put(current.id, current);
                if (receipts.size() > 64) receipts.remove(receipts.keySet().iterator().next());
                current = null;
            }
            Path directory = Files.createTempDirectory(temp, "myshop-import-", RestoreMedia.privateMode());
            current = new Session(owner, cookie, directory, size);
            return new Ticket(current.id, CHUNK);
        } catch (IOException | RuntimeException failure) { operations.release(); throw failure; }
    }

    synchronized Status append(UUID id, UUID owner, long offset, InputStream bytes) throws IOException {
        Session s = uploading(id, owner);
        try {
            if (s.received != offset || offset >= s.total) throw bad("分片偏移量不正确");
            long size = Math.min(CHUNK, s.total - offset);
            try (var out = Files.newOutputStream(s.directory.resolve("upload.enc"),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                RestoreArchive.copyExactly(bytes, out, size);
                if (bytes.read() != -1) throw bad("分片大小不正确");
            }
            s.received += size;
            s.touched = Instant.now();
            return status(s);
        } catch (IOException failure) {
            discard(s);
            throw bad("分片上传中断或磁盘空间不足");
        } catch (RuntimeException failure) {
            discard(s);
            throw failure;
        }
    }

    synchronized Status execute(UUID id, UUID owner, String password, boolean confirmed) throws IOException {
        Session s = uploading(id, owner);
        if (!confirmed || s.received != s.total || password == null || password.isBlank()
                || password.length() > 256 || password.chars().anyMatch(Character::isISOControl)) {
            discard(s); throw bad("请完整上传文件，输入备份密码并确认覆盖");
        }
        s.phase = "checking";
        worker = Thread.ofVirtual().name("backup-restore").start(() -> run(s, password));
        return status(s);
    }

    private void run(Session s, String password) {
        boolean restoring = false;
        String phase = "complete", message = "";
        try {
            boolean media = archives.preflight(s.directory, password);
            restoring = true;
            synchronized (this) { s.phase = "restoring"; }
            RestoreTraffic.drain();
            Path archive = s.directory.resolve("archive");
            if (media) {
                Path pub = publicMedia.toRealPath(), priv = privateMedia.toRealPath();
                if (pub.startsWith(priv) || priv.startsWith(pub)) throw new IOException("媒体挂载路径重叠");
                try (var publicFiles = new RestoreMedia(pub, archive.resolve("uploads"));
                     var privateFiles = new RestoreMedia(priv, archive.resolve("private-uploads"))) {
                    publicFiles.install();
                    privateFiles.install();
                    archives.restoreDatabase(archive);
                    publicFiles.commit();
                    privateFiles.commit();
                }
            } else archives.restoreDatabase(archive);
        } catch (Exception failure) {
            phase = restoring ? "failed" : "invalid";
            message = failure instanceof IOException && failure.getMessage() != null && !failure.getMessage().startsWith("/")
                    ? failure.getMessage() : restoring ? "还原失败，请检查服务日志和目标环境" : "备份文件损坏或格式非法";
            if (!restoring) LOG.debug("Backup preflight rejected", failure);
            if (restoring) LOG.error("Restore failed for {}", s.id, failure);
        } finally {
            try { cleanup(s); }
            catch (IOException failure) {
                phase = "failed"; message = "工作目录清理失败，请检查服务器磁盘";
                LOG.error("Cannot remove restore workspace {}", s.directory, failure);
            } finally {
                synchronized (this) {
                    s.phase = phase; s.message = message; s.touched = Instant.now(); worker = null;
                    if (restoring) RestoreTraffic.reopen();
                    operations.release();
                }
            }
        }
    }
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BackupImports.class);
    private static Status status(Session s) { return new Status(s.phase, s.received, s.message); }
    private Session uploading(UUID id, UUID owner) {
        if (current == null || !current.id.equals(id) || !current.owner.equals(owner)) throw forbidden();
        if (!current.phase.equals("uploading")) throw bad("还原会话已结束上传");
        return current;
    }
    synchronized void cancel(UUID id, UUID owner) throws IOException { discard(uploading(id, owner)); }

    synchronized Status status(UUID id, UUID owner) {
        Session s = lookup(id);
        if (s == null || !s.owner.equals(owner)) throw forbidden();
        return status(s);
    }

    // During the database switch the original login may no longer exist. Only its
    // exact cookie plus the random session ticket can read the receipt.
    synchronized Status receipt(String id, String cookie) {
        if (id == null || id.length() != 36 || cookie == null) return null;
        Session s;
        try { s = lookup(UUID.fromString(id)); }
        catch (IllegalArgumentException invalidTicket) { return null; }
        if (s == null || !(s.phase.equals("restoring") || s.terminal())
                || !MessageDigest.isEqual(s.cookieHash, hash(cookie))) return null;
        return status(s);
    }
    private Session lookup(UUID id) {
        return current != null && current.id.equals(id) ? current : receipts.get(id);
    }

    @Scheduled(fixedDelay = 10000)
    public synchronized void expire() throws IOException { expire(Instant.now()); }
    synchronized void expire(Instant now) throws IOException {
        receipts.values().removeIf(s -> !s.touched.plus(TTL).isAfter(now));
        if (current == null || current.touched.plus(TTL).isAfter(now)) return;
        if (current.phase.equals("uploading")) discard(current);
        else if (current.terminal()) { cleanup(current); current = null; }
    }
    private static void cleanup(Session session) throws IOException {
        if (Files.exists(session.directory, LinkOption.NOFOLLOW_LINKS)) RestoreMedia.remove(session.directory);
    }
    private void discard(Session session) throws IOException {
        cleanup(session); current = null; operations.release();
    }
    @PreDestroy public void shutdown() throws InterruptedException, IOException {
        Thread running;
        synchronized (this) {
            if (current != null && current.phase.equals("uploading")) discard(current);
            running = worker;
        }
        if (running != null) running.join();
    }
    private static byte[] hash(String text) {
        try { return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static BusinessException bad(String message) { return new BusinessException(ErrorCode.BAD_REQUEST, message); }
    private static BusinessException forbidden() {
        return new BusinessException(ErrorCode.FORBIDDEN, "无权访问该还原会话", HttpStatus.FORBIDDEN);
    }
}
