package com.myshop.service;

import com.myshop.service.impl.IntegrationPostgres;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@EnabledIf(value="postgresAvailable", disabledReason="Disposable PostgreSQL required")
class PublicMediaAliasPostgresTest {
    static final IntegrationPostgres POSTGRES = new IntegrationPostgres();
    static final Path ROOT = root();
    static boolean postgresAvailable() { return POSTGRES.available(); }
    static Path root() { try { return Files.createTempDirectory("myshop-public-alias-"); } catch (Exception e) { throw new RuntimeException(e); } }
    @Autowired JdbcTemplate jdbc;
    @Autowired WebApplicationContext context;
    @Autowired PublicMediaVisibility visibility;
    @Autowired ManagedMediaReferences references;
    @Autowired MediaAssetRegistry assets;
    MockMvc mvc;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.flyway.enabled", () -> true);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("upload.path", ROOT::toString);
    }
    @BeforeEach void setup() { mvc = MockMvcBuilders.webAppContextSetup(context).build(); }
    @AfterAll static void cleanup() throws Exception {
        POSTGRES.close();
        try (var paths = Files.walk(ROOT)) { for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }

    UUID insert(String name, String scope, String status) throws Exception {
        UUID id = UUID.randomUUID();
        String path = "videos/" + id + ".mp4";
        Files.createDirectories(ROOT.resolve("videos")); Files.write(ROOT.resolve(path), new byte[]{0,1,2,3,4,5,6,7});
        jdbc.update("""
                INSERT INTO media_assets(id,storage_path,display_path,original_filename,media_type,mime_type,size_bytes,scope,processing_status)
                VALUES (?,?,?,?,'VIDEO','video/mp4',8,?,?)
                """, id,path,path,name,scope,status);
        return id;
    }
    String name(UUID id) { return jdbc.queryForObject("SELECT filename FROM media_public_aliases WHERE asset_id=?", String.class, id); }

    @Test void rangeHeadAndChineseUrlsUseExistingResourceHandler() throws Exception {
        UUID id = insert("中文 视频.mov","SHARED","READY");
        String alias = name(id); assertEquals("中文 视频.mp4", alias);
        assertNotNull(visibility.aliasPath(alias));
        String url = assets.publicUrl(id, null);
        assertEquals(url,new MediaLibraryService(jdbc,"/api/uploads")
                .list(1,1,"","desc","time","","",false,false,id).items().getFirst().publicUrl());
        assertTrue(url.contains("%E4%B8%AD")); assertTrue(url.contains("%20"));
        assertEquals("videos/" + id + ".mp4", references.managedPath(url));
        mvc.perform(get(java.net.URI.create("/uploads/public" + url)))
                .andExpect(status().isOk()).andExpect(content().contentType("video/mp4"))
                .andExpect(header().doesNotExist("Location"));
        mvc.perform(head(java.net.URI.create("/uploads/public" + url)))
                .andExpect(status().isOk()).andExpect(header().string("Content-Length","8"));
        mvc.perform(get("/uploads/public/"+alias).header("Range","bytes=2-5"))
                .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range","bytes 2-5/8"))
                .andExpect(content().bytes(new byte[]{2,3,4,5}));
        mvc.perform(get("/uploads/videos/"+id+".mp4")).andExpect(status().isOk());
    }

    @Test void concurrentNamesAndTombstonesNeverChangeOwnership() throws Exception {
        String original = "parallel-"+UUID.randomUUID()+".mp4";
        try (var pool = Executors.newFixedThreadPool(6)) {
            var jobs = new ArrayList<Future<UUID>>();
            for (int i=0;i<6;i++) jobs.add(pool.submit(() -> insert(original,"SHARED","READY")));
            var aliases = new HashSet<String>();
            for (var job : jobs) aliases.add(name(job.get(20,TimeUnit.SECONDS)));
            assertEquals(6,aliases.size()); assertTrue(aliases.contains(original));
            assertTrue(aliases.contains(original.replace(".mp4","-6.mp4")));
        }
        UUID first = insert("retired.mp4","SHARED","READY");
        jdbc.update("UPDATE media_assets SET deleted_at=CURRENT_TIMESTAMP WHERE id=?", first);
        assertNull(visibility.aliasPath(name(first)));
        mvc.perform(get("/uploads/public/retired.mp4")).andExpect(status().isNotFound());
        mvc.perform(get("/uploads/videos/"+first+".mp4")).andExpect(status().isNotFound());
        assertEquals("retired-2.mp4",name(insert("retired.mp4","SHARED","READY")));
        jdbc.update("DELETE FROM media_assets WHERE id=?", first);
        assertEquals("retired-3.mp4",name(insert("retired.mp4","SHARED","READY")));
    }

    @Test void privatePendingUnsafeAndUnknownFilesStayClosed() throws Exception {
        UUID avatar = insert("private.mp4","AVATAR","READY");
        UUID pending = insert("pending.mp4","SHARED","PROCESSING");
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM media_public_aliases WHERE asset_id IN (?,?)",Integer.class,avatar,pending));
        for (String n : List.of("CON.mp4","favicon.png","../secret.mp4","missing.mp4"))
            assertNull(visibility.aliasPath(n));
        for (String n : List.of("CON.mp4","favicon.png","../secret.mp4",UUID.randomUUID()+".mp4")) {
            UUID id = insert(n,"SHARED","READY");
            assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM media_public_aliases WHERE asset_id=?",Integer.class,id));
        }
        UUID id = insert("symlink.mp4","SHARED","READY");
        Path path = ROOT.resolve("videos/"+id+".mp4"); Files.delete(path);
        Files.createSymbolicLink(path,ROOT.resolve("videos/"+avatar+".mp4"));
        assertNull(visibility.aliasPath(name(id)));
        mvc.perform(get("/uploads/public/missing.mp4")).andExpect(status().isNotFound());
        assertEquals("safe -1.mp4", name(insert("safe (1).mov","SHARED","READY")));
    }

    @Test void reuseKeepsAliasAndImageVariantsKeepTheirPaths() throws Exception {
        UUID id = insert("first.mov","SHARED","READY");
        String alias = name(id);
        jdbc.update("UPDATE media_assets SET processing_status='READY' WHERE id=?",id);
        assertEquals(alias,name(id));
        String display = "images/"+UUID.randomUUID()+"-display.webp";
        Files.createDirectories(ROOT.resolve("images")); Files.write(ROOT.resolve(display),new byte[]{1});
        jdbc.update("UPDATE media_assets SET display_path=?,media_type='IMAGE',mime_type='image/webp' WHERE id=?",display,id);
        assertEquals("/first.webp",assets.publicUrl(id,null));
        assertEquals("videos/"+id+".mp4",visibility.aliasPath(alias));
        assertEquals(display,visibility.aliasPath("first.webp"));
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM media_public_aliases WHERE asset_id=?",Integer.class,id));
    }

    @Test void migrationBackfillsOnlyTrustworthyNamesWithoutChangingPhysicalPaths() throws Exception {
        try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection(); var sql = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                sql.execute("CREATE SCHEMA alias_backfill_test");
                sql.execute("SET LOCAL search_path=alias_backfill_test,public");
                sql.execute("CREATE TABLE media_assets (LIKE public.media_assets INCLUDING DEFAULTS INCLUDING CONSTRAINTS)");
                sql.execute("ALTER TABLE media_assets ADD PRIMARY KEY(id)");
                sql.execute("""
                        INSERT INTO media_assets(storage_path,display_path,original_filename,media_type,mime_type)
                        VALUES ('videos/old.mp4','videos/old.mp4','fenzhan.mov','VIDEO','video/mp4'),
                        ('images/unknown.png','images/unknown.png','aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.png','IMAGE','image/png')
                        """);
                try (var migration = getClass().getResourceAsStream("/db/migration/V72__public_media_aliases.sql")) {
                    sql.execute(new String(Objects.requireNonNull(migration).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
                }
                try (var result = sql.executeQuery("SELECT filename,storage_path FROM media_public_aliases")) {
                    assertTrue(result.next()); assertEquals("fenzhan.mp4",result.getString(1));
                    assertEquals("videos/old.mp4",result.getString(2)); assertFalse(result.next());
                }
            } finally { connection.rollback(); }
        }
    }
}
