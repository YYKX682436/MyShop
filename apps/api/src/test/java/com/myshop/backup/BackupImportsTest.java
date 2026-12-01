package com.myshop.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myshop.context.RequestContext;
import com.myshop.context.SiteRequestContext;
import com.myshop.entity.Subsite;
import com.myshop.exception.BusinessException;
import com.myshop.service.AuthCookieService;
import org.apache.commons.compress.archivers.tar.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;

import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupImportsTest {
    @TempDir Path temp;
    final UUID owner = UUID.randomUUID();
    final BackupOperations operations = new BackupOperations();
    final RestoreArchive archive = mock(RestoreArchive.class);
    BackupImports imports;
    @BeforeEach void init() { imports = new BackupImports(operations, archive, "", "", temp.toString()); }
    @AfterEach void clear() { SiteRequestContext.clear(); RequestContext.clear(); }

    @Test void importRoutesRequireSameOriginMainSuperAdmin() {
        var controller = new AdminRestoreController(imports, new AuthCookieService(false));
        var req = new MockHttpServletRequest();
        for (String site : List.of("same-origin", "cross-site", "same-site"))
            for (String role : List.of("ADMIN","USER","SUPER_ADMIN"))
                for (boolean subsite : List.of(false,true)) {
                    if (role.equals("SUPER_ADMIN") && site.equals("same-origin") && !subsite) continue;
                    req.removeHeader("Sec-Fetch-Site"); req.addHeader("Sec-Fetch-Site",site);
                    RequestContext.set(new RequestContext.UserInfo(owner,"test",role));
                    if (subsite) SiteRequestContext.set(mock(Subsite.class)); else SiteRequestContext.clear();
                    assertThrows(BusinessException.class, () -> controller.open(new AdminRestoreController.Start(100), req));
                    assertThrows(BusinessException.class, () -> controller.chunk(owner, 0, req));
                    assertThrows(BusinessException.class, () -> controller.cancel(owner, req));
                    assertThrows(BusinessException.class, () -> controller.execute(owner, new AdminRestoreController.Restore("pass",true), req));
                    assertThrows(BusinessException.class, () -> controller.status(owner, req, new MockHttpServletResponse()));
                }
        verifyNoInteractions(archive);
    }

    @Test void chunksAreMergedOnDiskAndAllExitPathsReleaseTheSlot() throws Exception {
        int chunks = 6; // 36 MiB plus a tail, beyond the server multipart request limit
        var ticket = imports.open(owner,"cookie",(long)BackupImports.CHUNK * chunks + 3);
        assertThrows(BusinessException.class, operations::acquire);
        assertThrows(BusinessException.class, () -> imports.cancel(ticket.id(), UUID.randomUUID()));
        byte[] bytes = new byte[ticket.chunkSize()]; Arrays.fill(bytes,(byte)42);
        for (int i = 0; i < chunks; i++) imports.append(ticket.id(), owner, (long)i * bytes.length, new ByteArrayInputStream(bytes));
        imports.append(ticket.id(), owner, (long)chunks * bytes.length, new ByteArrayInputStream(new byte[]{1,2,3}));
        Path work;
        try (var paths = Files.list(temp)) { work = paths.findFirst().orElseThrow(); }
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(work)));
        try (var data = Files.newInputStream(work.resolve("upload.enc"))) {
            for (int i = 0; i < chunks; i++) assertArrayEquals(bytes, data.readNBytes(bytes.length));
            assertArrayEquals(new byte[]{1,2,3},data.readAllBytes());
        }
        imports.cancel(ticket.id(),owner);
        BackupArchivePostgresTest.assertEmpty(temp);
        var malformed = imports.open(owner,"cookie",100);
        assertThrows(BusinessException.class, () -> imports.append(malformed.id(),owner,0,new ByteArrayInputStream(new byte[101])));
        BackupArchivePostgresTest.assertEmpty(temp);
        imports.open(owner,"cookie",100);
        imports.expire(Instant.now().plus(BackupImports.TTL));
        BackupArchivePostgresTest.assertEmpty(temp);
        operations.acquire(); operations.release();
    }

    @Test void unsafeTarEntriesCannotEscapeOrCreateLinks() throws Exception {
        for (String path : List.of("../escape","uploads/../escape","/uploads/absolute","C:/escape","unexpected")) {
            assertThrows(IOException.class, () -> unpack(path, TarConstants.LF_NORMAL), path);
        }
        for (byte type : new byte[]{TarConstants.LF_SYMLINK,TarConstants.LF_LINK,TarConstants.LF_CHR,TarConstants.LF_BLK,TarConstants.LF_FIFO})
            assertThrows(IOException.class, () -> unpack("database.dump",type));
        BackupArchivePostgresTest.assertEmpty(temp);
    }
    void unpack(String name, byte flag) throws IOException {
        RestoreArchive.unpack(new ByteArrayInputStream(tar(name,flag)),temp);
    }

    static byte[] tar(String name, byte flag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(bytes)) {
            var entry = new TarArchiveEntry(name, flag, true);
            tar.putArchiveEntry(entry); tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    @Test void encryptedUnsafeOrCorruptArchivesNeverReachTheDatabase() throws Exception {
        Path spool = Files.createDirectory(temp.resolve("work"));
        var database = mock(BackupArchive.class);
        var realImports = new BackupImports(operations, new RestoreArchive(database,new ObjectMapper()),
                temp.toString(),temp.toString(),spool.toString());
        for (int i = 0; i < 3; i++) {
            Path gzip = temp.resolve("fixture.gz"), encrypted = temp.resolve("fixture.enc");
            if (i == 0) Files.writeString(gzip,"damaged gzip");
            else try (var out = new java.util.zip.GZIPOutputStream(Files.newOutputStream(gzip))) {
                out.write(i == 1 ? tar("uploads/../outside",TarConstants.LF_NORMAL) : tar("database.dump",TarConstants.LF_SYMLINK));
            }
            BackupArchivePostgresTest.run(temp,Map.of("TEST_PASSPHRASE","fixture"),"openssl","enc","-aes-256-cbc",
                    "-pbkdf2","-iter","100000","-md","sha256","-salt","-pass","env:TEST_PASSPHRASE",
                    "-in",gzip.toString(),"-out",encrypted.toString());
            var ticket = realImports.open(owner,"cookie",Files.size(encrypted));
            try (var in = Files.newInputStream(encrypted)) { realImports.append(ticket.id(),owner,0,in); }
            realImports.execute(ticket.id(),owner,"fixture",true);
            realImports.shutdown();
            assertEquals("invalid",realImports.status(ticket.id(),owner).phase());
            BackupArchivePostgresTest.assertEmpty(spool);
        }
        verifyNoInteractions(database);
        assertFalse(Files.exists(temp.resolve("outside")));
    }

    @Test void emptyMediaDirectoriesReplaceAllOldFiles() throws IOException {
        Path mount = Files.createDirectory(temp.resolve("mount")), empty = Files.createDirectory(temp.resolve("empty"));
        Files.writeString(mount.resolve("old"),"old");
        try (var media = new RestoreMedia(mount,empty)) { media.install(); media.commit(); }
        BackupArchivePostgresTest.assertEmpty(mount);
    }

    @Test void maintenanceDrainsQueuedWorkAndAllowsOnlyLocalHealthAndBoundReceipt() throws Exception {
        var cookies = new AuthCookieService(false);
        var filter = new RestoreMaintenanceFilter(imports,cookies,new ObjectMapper(),"https://shop.example");
        var ticket = imports.open(owner,"cookie",32);
        imports.append(ticket.id(),owner,0,new ByteArrayInputStream(new byte[32]));
        CountDownLatch queued = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            RestoreTraffic.tracked(pool).execute(() -> {
                try { queued.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            imports.execute(ticket.id(),owner,"pass",true);
            try {
                for (int i=0; i<100 && call(filter,"/orders","shop.example",ticket.id(),"cookie") != 503; i++) Thread.sleep(10);
                assertEquals(503,call(filter,"/orders","shop.example",ticket.id(),"cookie"));
                verify(archive,never()).restoreDatabase(any());
                assertEquals(200,call(filter,"/site/config","127.0.0.1",ticket.id(),"cookie"));
                assertEquals(200,call(filter,"/admin/backup/import/status","shop.example",ticket.id(),"cookie"));
                assertEquals(503,call(filter,"/admin/backup/import/status","bad.example",ticket.id(),"cookie"));
                assertEquals(503,call(filter,"/admin/backup/import/status","shop.example",ticket.id(),"wrong"));
            } finally { queued.countDown(); }
        }
        imports.shutdown();
        assertEquals("complete",imports.status(ticket.id(),owner).phase());
        assertEquals(204,call(filter,"/orders","shop.example",ticket.id(),"cookie"));
    }
    static int call(RestoreMaintenanceFilter filter,String path,String host,UUID id,String cookie) throws Exception {
        var req = new MockHttpServletRequest("GET","/api"+path);
        req.setContextPath("/api"); req.addHeader("Host",host); req.setServerName(host);
        req.setRemoteAddr("127.0.0.1"); req.addHeader(AdminRestoreController.TICKET,id.toString());
        req.setCookies(new jakarta.servlet.http.Cookie("myshop_access_token",cookie));
        var response = new MockHttpServletResponse();
        filter.doFilter(req,response,(request,res) -> ((MockHttpServletResponse)res).setStatus(204));
        return response.getStatus();
    }
}
