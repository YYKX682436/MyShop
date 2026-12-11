package com.myshop.service.impl;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.FlywayException;
import org.springframework.dao.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.List;
import java.util.UUID;
import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIf(value = "postgresAvailable", disabledReason = "PostgreSQL test database or Docker required")
@ExtendWith(SpringExtension.class)
class MigrationChainIntegrationTest {

    static final IntegrationPostgres POSTGRES = new IntegrationPostgres();

    static boolean postgresAvailable() { return POSTGRES.available(); }

    @AfterAll
    static void stopPostgres() { POSTGRES.close(); }

    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate = new JdbcTemplate(dataSource());
        flyway().clean();
    }

    @Test
    void v79PreservesExistingMerchantKeysAndAllowsGrantBeforeIssuingAKey() {
        migrateWithMediaCutover(flyway("78"));
        UUID existing = UUID.randomUUID();
        UUID newlyGranted = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users (id,username,email,password_hash,role,user_no,user_level_id)
                SELECT ?,?,?,'test','USER',?,id FROM user_levels WHERE is_default
                """, existing, "existing-supply", "existing-supply@example.test", 10000444L);
        jdbcTemplate.update("""
                INSERT INTO open_api_credentials (user_id,app_id,enabled,encrypted_secret,secret_suffix,ip_whitelist)
                VALUES (?,'10000444',true,'fixture-encrypted-secret','abcd','192.0.2.20')
                """, existing);

        flyway("79").migrate();
        var prior = jdbcTemplate.queryForMap("SELECT * FROM open_api_credentials WHERE user_id=?", existing);
        assertEquals(true, prior.get("enabled"));
        assertEquals("fixture-encrypted-secret", prior.get("encrypted_secret"));
        assertEquals("abcd", prior.get("secret_suffix"));
        assertEquals("192.0.2.20", prior.get("ip_whitelist"));

        jdbcTemplate.update("""
                INSERT INTO users (id,username,email,password_hash,role,user_no,user_level_id)
                SELECT ?,?,?,'test','USER',?,id FROM user_levels WHERE is_default
                """, newlyGranted, "new-supply", "new-supply@example.test", 10000445L);
        jdbcTemplate.update("""
                INSERT INTO open_api_credentials (user_id,app_id,enabled) VALUES (?,'10000445',true)
                """, newlyGranted);
        var current = jdbcTemplate.queryForMap("SELECT * FROM open_api_credentials WHERE user_id=?", newlyGranted);
        assertEquals(true, current.get("enabled"));
        assertNull(current.get("encrypted_secret"));
        assertNull(current.get("secret_suffix"));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE open_api_credentials SET secret_suffix='abcd' WHERE user_id=?", newlyGranted));
    }

    @Test
    void v80AllocatesStableAliasesAfterExistingProductNumbers() {
        migrateWithMediaCutover(flyway("79"));
        UUID category = UUID.randomUUID();
        UUID product = UUID.randomUUID();
        UUID laterProduct = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO product_categories(id,name) VALUES (?,'split catalogue')", category);
        jdbcTemplate.update("""
                INSERT INTO products(id,title,category_id,product_no,retail_price,cost_price,spec_enabled)
                VALUES (?,'first product',?,1000,10,1,true), (?,'second product',?,2000,10,1,true)
                """, product, category, laterProduct, category);
        jdbcTemplate.update("""
                INSERT INTO product_specs(product_id,name,retail_price,cost_price,sort_order)
                VALUES (?,'second option',10,1,2), (?,'first option',10,1,1), (?,'later product option',10,1,1)
                """, product, product, laterProduct);

        flyway().migrate();
        assertEquals(List.of(1000L, 2000L), jdbcTemplate.queryForList(
                "SELECT product_no FROM products WHERE id IN (?,?) ORDER BY product_no", Long.class, product, laterProduct));
        assertEquals(List.of("first option", "second option", "later product option"), jdbcTemplate.queryForList(
                "SELECT spec_name FROM open_api_catalog_variants ORDER BY product_no", String.class));
        var aliases = jdbcTemplate.queryForList(
                "SELECT product_no FROM open_api_catalog_variants ORDER BY product_no", Long.class);
        assertEquals(List.of(2001L, 2002L, 2003L), aliases);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE product_specs SET open_api_goods_no=1 WHERE open_api_goods_no=?", aliases.getFirst()));
        long createdProductNo = jdbcTemplate.queryForObject("""
                INSERT INTO products(title,category_id,retail_price,cost_price)
                VALUES ('new product',?,10,1) RETURNING product_no
                """, Long.class, category);
        long createdSpecNo = jdbcTemplate.queryForObject("""
                INSERT INTO product_specs(product_id,name,retail_price,cost_price)
                VALUES (?,'new option',10,1) RETURNING open_api_goods_no
                """, Long.class, product);
        assertEquals(2004L, createdProductNo);
        assertEquals(2005L, createdSpecNo);
        assertEquals("NO", nullableValue("open_api_credentials", "split_specs"));
        assertEquals("false", defaultValue("open_api_credentials", "split_specs"));
    }

    @Test
    void v63BackfillsLegacyPublicFilesAndCurrentReferencesBeforeV64Cutover() throws Exception {
        flyway("62").migrate();
        var root = java.nio.file.Files.createTempDirectory("myshop-media-backfill-");
        try {
            var storage = new com.myshop.service.UploadStorage(root.toString()); storage.initialize();
            String image = UUID.randomUUID() + ".png", deleted = UUID.randomUUID() + ".png";
            String deletedUpper = deleted.toUpperCase(java.util.Locale.ROOT);
            String avatar = "avatars/avatar-" + UUID.randomUUID() + ".png";
            java.nio.file.Files.write(root.resolve(image), new byte[]{1, 2, 3});
            java.nio.file.Files.write(root.resolve(deletedUpper), new byte[]{4, 5, 6});
            java.nio.file.Files.createDirectories(root.resolve("avatars"));
            java.nio.file.Files.write(root.resolve(avatar), new byte[]{7, 8, 9});
            UUID category = UUID.randomUUID(), product = UUID.randomUUID(), user = UUID.randomUUID(), announcement = UUID.randomUUID();
            String liveUrl = "/api/uploads/" + image, oldUrl = "https://mc.mc520.top:443/api/uploads/" + deletedUpper;
            jdbcTemplate.update("INSERT INTO product_categories(id,name) VALUES (?,'backfill category')", category);
            jdbcTemplate.update("INSERT INTO products(id,title,category_id,cover_url,detail_md,retail_price,cost_price,stock_mode,delivery_type) VALUES (?,'fixture',?,?,?,1,0.5,'UNLIMITED','MANUAL')",
                    product, category, liveUrl, "第一行\n![旧图片](" + oldUrl + ")\n![有效图片](" + liveUrl + ")\n"
                            + "[![嵌套有效图片](" + liveUrl + ")](" + oldUrl + ")");
            jdbcTemplate.update("""
                    INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id,avatar_url,is_deleted)
                    VALUES (?,'backfill-owner','backfill-owner@example.com','test','USER',12345678,
                            (SELECT id FROM user_levels WHERE is_default=true AND enabled=true LIMIT 1),?,1)
                    """, user, "/api/uploads/" + avatar);
            jdbcTemplate.update("INSERT INTO site_announcements(id,title,body,status) VALUES (?,'通知',?,'DRAFT')", announcement, "正文\n![图](" + liveUrl + ")");
            jdbcTemplate.update("UPDATE site_configs SET config_value=? WHERE config_key='favicon_url'", liveUrl);
            jdbcTemplate.update("INSERT INTO media_deleted_files(filename) VALUES (?)", deleted);
            flyway("63").migrate();
            assertThrows(FlywayException.class, () -> flyway().migrate());
            assertEquals("63", flyway().info().current().getVersion().getVersion());
            var paths = new com.myshop.service.ManagedMediaReferences(jdbcTemplate, "/api/uploads", "https://mc.mc520.top");
            var indexer = new com.myshop.service.MediaLegacyIndexer(jdbcTemplate, storage, paths);
            indexer.indexBeforeCutover(); indexer.indexBeforeCutover();
            assertEquals(3, jdbcTemplate.queryForObject("SELECT count(*) FROM media_assets WHERE storage_path IN (?,?,?)", Integer.class, image, deleted, avatar));
            assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM media_assets WHERE storage_path=?", Integer.class, deletedUpper));
            assertEquals(3, jdbcTemplate.queryForObject("SELECT count(*) FROM media_references r JOIN media_assets a ON a.id=r.asset_id WHERE a.storage_path=?", Integer.class, image));
            assertEquals(user, jdbcTemplate.queryForObject("SELECT owner_user_id FROM media_assets WHERE storage_path=?", UUID.class, avatar));
            assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM media_references WHERE owner_type='AVATAR' AND owner_id=? AND field='avatar_url'", Integer.class, user));
            assertNotNull(jdbcTemplate.queryForObject("SELECT deleted_at FROM media_assets WHERE storage_path=?", java.sql.Timestamp.class, deleted));
            flyway().migrate(); indexer.clearOldDeletedReferences();
            assertEquals("第一行\n（资源已删除）\n![有效图片](" + liveUrl + ")\n![嵌套有效图片](" + liveUrl + ")（资源已删除）",
                    jdbcTemplate.queryForObject("SELECT detail_md FROM products WHERE id=?", String.class, product));
            assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM media_references r JOIN media_assets a ON a.id=r.asset_id WHERE a.storage_path=? AND r.owner_type='PRODUCT' AND r.owner_id=? AND r.field='detail_md'", Integer.class, image, product));
            assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='myshop_media_guard' AND NOT tgisinternal", Integer.class));
            assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='trg_orders_order_no_immutable' AND NOT tgisinternal", Integer.class));
            assertFalse(new com.myshop.service.PublicMediaVisibility(storage, jdbcTemplate).visible(deletedUpper));
            var registry = new com.myshop.service.MediaAssetRegistry(jdbcTemplate, storage, paths);
            var tx = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource()));
            assertThrows(com.myshop.exception.BusinessException.class, () -> tx.executeWithoutResult(status -> registry.lockProduct(oldUrl, "")));
            assertEquals(3, java.nio.file.Files.size(root.resolve(image)));
            assertEquals(3, java.nio.file.Files.size(root.resolve(deletedUpper)));
        } finally {
            try (var files = java.nio.file.Files.walk(root)) {
                for (var path : files.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void v62RetiresOnlyLegacyBrandSettingsAndAddsIndependentSubsiteIcons() {
        flyway("61").migrate();
        UUID owner = UUID.randomUUID(), site = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users(id,username,password_hash,role) VALUES (?, 'v62-owner', 'test', 'ADMIN')", owner);
        jdbcTemplate.update("INSERT INTO subsites(id,owner_id,prefix,name,logo_url,customer_service,announcement) VALUES (?,?, 'v62-site','分站','/old.png','old-contact','公告保留')", site, owner);
        jdbcTemplate.update("INSERT INTO site_configs(config_key,config_value) VALUES ('favicon_url','/main-icon.png') ON CONFLICT(config_key) DO UPDATE SET config_value='/main-icon.png'");
        UUID order = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO orders(id,total_amount,actual_amount,status,order_type,payment_method,payment_channel_code) VALUES (?,10,10,'PAID','NORMAL','ONLINE','fixture')", order);
        for (String key : List.of("site_slogan", "site_description", "logo_url", "footer_text", "contact_email", "contact_items", "customer_service")) {
            jdbcTemplate.update("INSERT INTO site_configs(config_key,config_value) VALUES (?, 'retired') ON CONFLICT(config_key) DO UPDATE SET config_value='retired'", key);
        }
        long ordersBefore = jdbcTemplate.queryForObject("SELECT count(*) FROM orders", Long.class);
        migrateLatest();
        assertTrue(columnExists("subsites", "favicon_url"));
        assertFalse(columnExists("subsites", "logo_url"));
        assertFalse(columnExists("subsites", "customer_service"));
        assertNull(jdbcTemplate.queryForObject("SELECT favicon_url FROM subsites WHERE id=?", String.class, site));
        assertFalse(columnExists("subsites", "announcement"));
        assertEquals("公告保留", jdbcTemplate.queryForObject("SELECT body FROM site_announcements WHERE source_key=?", String.class, "legacy:subsite:" + site));
        assertEquals("/main-icon.png", configValue("favicon_url"));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM orders WHERE id=?", Integer.class, order));
        assertEquals(ordersBefore, jdbcTemplate.queryForObject("SELECT count(*) FROM orders", Long.class));
        for (String key : List.of("site_slogan", "site_description", "logo_url", "footer_text", "contact_email", "contact_items", "customer_service")) assertEquals(0, configCount(key));
    }

    @Test
    void v59PreservesDistinctLegacyAnnouncementsWithoutPublishingDisabledContent() {
        flyway("58").migrate();
        String deletedFile="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa.png";
        jdbcTemplate.update("UPDATE site_configs SET config_value=? WHERE config_key='announcement'", "顶部正文 /api/uploads/"+deletedFile);
        jdbcTemplate.update("UPDATE site_configs SET config_value='true' WHERE config_key='announcement_enabled'");
        jdbcTemplate.update("UPDATE site_configs SET config_value='弹窗草稿' WHERE config_key='popup_content'");
        jdbcTemplate.update("UPDATE site_configs SET config_value='false' WHERE config_key='popup_enabled'");
        UUID owner = UUID.randomUUID(), site = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id,balance) VALUES (?, 'announcement-owner','announcement-owner@example.com','test-hash','USER',123457,?,0)", owner, defaultUserLevelId());
        jdbcTemplate.update("INSERT INTO subsites(id,owner_id,prefix,name,announcement,logo_url) VALUES (?,?,'announcement-test','测试分站','分站正文',?)", site, owner, "/api/uploads/"+deletedFile);
        jdbcTemplate.update("INSERT INTO media_deleted_files(filename) VALUES (?)",deletedFile);

        flyway("59").migrate();
        flyway("59").migrate();
        assertEquals(3, jdbcTemplate.queryForObject("SELECT count(*) FROM site_announcements", Integer.class));
        assertEquals("PUBLISHED", jdbcTemplate.queryForObject("SELECT status FROM site_announcements WHERE source_key='legacy:main:banner'", String.class));
        assertEquals("顶部正文 /api/uploads/"+deletedFile, jdbcTemplate.queryForObject("SELECT body FROM site_announcements WHERE source_key='legacy:main:banner'", String.class));
        assertEquals("DRAFT", jdbcTemplate.queryForObject("SELECT status FROM site_announcements WHERE source_key='legacy:main:popup'", String.class));
        assertEquals("弹窗草稿", jdbcTemplate.queryForObject("SELECT body FROM site_announcements WHERE source_key='legacy:main:popup'", String.class));
        assertEquals("分站正文", jdbcTemplate.queryForObject("SELECT body FROM site_announcements WHERE site_id=?", String.class, site));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM site_announcements WHERE published_at IS NOT NULL", Integer.class));
        assertEquals(false, jdbcTemplate.queryForObject("SELECT enabled FROM site_announcement_channels WHERE site_id IS NULL AND channel='POPUP'", Boolean.class));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM site_announcement_channels WHERE site_id=? AND channel='POPUP'", Integer.class, site));
        assertEquals(3, jdbcTemplate.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='myshop_media_guard' AND NOT tgisinternal AND tgrelid IN ('site_announcements'::regclass,'site_announcement_channels'::regclass,'site_announcement_reads'::regclass)", Integer.class));
        UUID mainAnnouncement = jdbcTemplate.queryForObject("SELECT id FROM site_announcements WHERE source_key='legacy:main:banner'", UUID.class);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("INSERT INTO site_announcement_channels(site_id,channel,announcement_id,enabled) VALUES (?,'POPUP',?,true)", site, mainAnnouncement));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("INSERT INTO site_announcement_reads(announcement_id,read_version) VALUES (?,1)", mainAnnouncement));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("INSERT INTO site_announcements(title,body,status) VALUES ('新公告',?,'DRAFT')", "/api/uploads/"+deletedFile));
    }

    @Test
    void v59MergesIdenticalLegacyBodiesAndKeepsEachChannelSetting() {
        flyway("58").migrate();
        jdbcTemplate.update("UPDATE site_configs SET config_value='同一正文' WHERE config_key IN ('announcement','popup_content')");
        jdbcTemplate.update("UPDATE site_configs SET config_value='false' WHERE config_key='announcement_enabled'");
        jdbcTemplate.update("UPDATE site_configs SET config_value='true' WHERE config_key='popup_enabled'");
        flyway("59").migrate();

        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM site_announcements", Integer.class));
        assertEquals("PUBLISHED", jdbcTemplate.queryForObject("SELECT status FROM site_announcements", String.class));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(DISTINCT announcement_id) FROM site_announcement_channels", Integer.class));
        assertEquals(false, jdbcTemplate.queryForObject("SELECT enabled FROM site_announcement_channels WHERE channel='BANNER'", Boolean.class));
        assertEquals(true, jdbcTemplate.queryForObject("SELECT enabled FROM site_announcement_channels WHERE channel='POPUP'", Boolean.class));

        migrateLatest();
        assertFalse(tableExists("site_announcement_channels"));
        assertEquals("同一正文", jdbcTemplate.queryForObject("SELECT body FROM site_announcements", String.class));
    }

    @Test
    void v60IndexesExistingHistoryAndOnlyEmitsCommittedNewActivity() {
        flyway("59").migrate();
        UUID user=UUID.randomUUID(), order=UUID.randomUUID(), sale=UUID.randomUUID(), oldMessage=UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id,balance) VALUES (?, 'support-owner','support-owner@example.com','test','USER',123461,?,0)", user, defaultUserLevelId());
        jdbcTemplate.update("INSERT INTO orders(id,user_id,total_amount,actual_amount,status,order_type) VALUES (?,?,10,10,'AFTER_SALE','NORMAL')", order, user);
        jdbcTemplate.update("INSERT INTO after_sale_requests(id,order_id,user_id,status,source_order_status,reason,waiting_for,last_activity_at,submitted_at) VALUES (?,?,?,'PENDING','PAID','历史申请内容','ADMIN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", sale, order, user);
        String oldFile="bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb.png";
        jdbcTemplate.update("INSERT INTO after_sale_messages(id,request_id,sender_type,sender_user_id,content,created_at) VALUES (?,?,'CUSTOMER',?,?,CURRENT_TIMESTAMP)", oldMessage, sale, user,"历史回复 /api/uploads/"+oldFile);
        jdbcTemplate.update("INSERT INTO media_deleted_files(filename) VALUES (?)",oldFile);
        flyway("60").migrate();
        assertEquals("历史回复 /api/uploads/"+oldFile,jdbcTemplate.queryForObject("SELECT content FROM after_sale_messages WHERE id=?",String.class,oldMessage));
        UUID conversation=jdbcTemplate.queryForObject("SELECT id FROM support_conversations WHERE order_id=?", UUID.class, order);
        assertEquals(2, jdbcTemplate.queryForObject("SELECT count(*) FROM support_activity WHERE conversation_id=? AND legacy", Integer.class, conversation));
        UUID next=UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO after_sale_messages(id,request_id,sender_type,sender_user_id,content,created_at) VALUES (?,?,'CUSTOMER',?,'新的回复',CURRENT_TIMESTAMP)", next, sale, user);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM support_activity WHERE source_type='AFTER_SALE_MESSAGE' AND source_id=? AND notify_admin AND NOT notify_customer AND NOT legacy", Integer.class, next));
        assertEquals(5, jdbcTemplate.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='myshop_media_guard' AND NOT tgisinternal AND tgrelid IN ('support_conversations'::regclass,'support_messages'::regclass,'support_attachments'::regclass,'support_activity'::regclass,'support_read_states'::regclass)", Integer.class));

        UUID direct=UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO orders(id,user_id,total_amount,actual_amount,status,order_type) VALUES (?,?,7,7,'PAID','NORMAL')", direct, user);
        var tx = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbcTemplate.getDataSource()));
        tx.executeWithoutResult(status -> {
            jdbcTemplate.update("UPDATE orders SET status='REFUNDED',refunded_at=CURRENT_TIMESTAMP WHERE id=?", direct);
            status.setRollbackOnly();
        });
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM support_activity WHERE source_type='ORDER_REFUND' AND source_id=?", Integer.class, direct));
        jdbcTemplate.update("UPDATE orders SET status='REFUNDED',refunded_at=CURRENT_TIMESTAMP WHERE id=?", direct);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM support_activity WHERE source_type='ORDER_REFUND' AND source_id=? AND notify_customer AND NOT legacy", Integer.class, direct));
        jdbcTemplate.update("UPDATE orders SET status='REFUNDED' WHERE id=?", direct);
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM support_activity WHERE source_type='ORDER_REFUND' AND source_id=?", Integer.class, direct));
    }

    @Test
    void v51PaymentAttemptsRetainTheirCarriersAndV52ProtectsUnresolvedIntents() {
        flyway("51").migrate();
        UUID orderId = UUID.randomUUID(), oldId = UUID.randomUUID();
        String carrier = "{\"type\":\"qr_code\",\"value\":\"old-test-link\"}";
        jdbcTemplate.update("""
                INSERT INTO payment_attempts(id,order_id,channel_id,channel_code_snapshot,provider_type,
                    payment_type,provider_config_snapshot,merchant_trade_no,amount,status,next_action)
                VALUES (?,?,?,'test-channel','epay','alipay','{}','old-test-merchant',10,'PENDING',?)
                """, oldId, orderId, UUID.randomUUID(), carrier);
        migrateLatest();
        assertEquals("READY", jdbcTemplate.queryForObject("select creation_status from payment_attempts where id=?", String.class, oldId));
        assertEquals(carrier, jdbcTemplate.queryForObject("select next_action from payment_attempts where id=?", String.class, oldId));
        assertEquals("YES", nullableValue("payment_attempts", "next_action"));
        assertTrue(indexExists("uq_payment_attempt_unresolved_creation"));
        jdbcTemplate.update("""
                INSERT INTO payment_attempts(id,order_id,channel_id,channel_code_snapshot,provider_type,
                    payment_type,provider_config_snapshot,merchant_trade_no,amount,status,next_action,creation_status)
                VALUES (?,?,?,'test-channel','epay','alipay','{}','test-intent-1',10,'PENDING',null,'INTENT')
                """, UUID.randomUUID(), orderId, UUID.randomUUID());
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO payment_attempts(id,order_id,channel_id,channel_code_snapshot,provider_type,
                    payment_type,provider_config_snapshot,merchant_trade_no,amount,status,next_action,creation_status)
                VALUES (?,?,?,'test-channel','epay','alipay','{}','test-intent-2',10,'PENDING',null,'UNKNOWN')
                """, UUID.randomUUID(), orderId, UUID.randomUUID()));
    }

    @Test
    void upgradeFromV52PreservesCustomersOrdersCardKeysAndBalances() {
        flyway("52").migrate();
        UUID user=UUID.randomUUID(), product=UUID.randomUUID(), order=UUID.randomUUID(), card=UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id,balance) VALUES (?, 'upgrade-user','upgrade@example.com','test-hash','USER',123456,?,123.45)",user,defaultUserLevelId());
        insertCurrentProduct(product,"upgrade-product");
        jdbcTemplate.update("INSERT INTO orders(id,user_id,total_amount,actual_amount,status,order_type,payment_method,payment_channel_code,paid_at) VALUES (?,?,10,10,'PAID','NORMAL','ONLINE','upgrade',CURRENT_TIMESTAMP)",order,user);
        jdbcTemplate.update("INSERT INTO card_keys(id,product_id,content_parts,content_fingerprint,status) VALUES (?,?,'[\"kept-key\"]'::jsonb,'migration-kept-key','AVAILABLE')",card,product);
        jdbcTemplate.update("INSERT INTO user_secret_prices(user_id,product_id,price) VALUES (?,?,9.00)",user,product);
        migrateLatest();
        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertEquals(0,new BigDecimal("123.45").compareTo(jdbcTemplate.queryForObject("select balance from users where id=?",BigDecimal.class,user)));
        assertEquals("PAID",jdbcTemplate.queryForObject("select status from orders where id=?",String.class,order));
        assertEquals("kept-key",jdbcTemplate.queryForObject("select content_parts->>0 from card_keys where id=?",String.class,card));
        assertEquals(0,new BigDecimal("9.00").compareTo(jdbcTemplate.queryForObject("select price from user_secret_prices where user_id=? and product_id=?",BigDecimal.class,user,product)));
        assertNull(jdbcTemplate.queryForObject("select subsite_id from users where id=?",UUID.class,user));
        assertNull(jdbcTemplate.queryForObject("select subsite_profit_state from orders where id=?",String.class,order));
        assertTrue(indexExists("idx_orders_subsite_profit_pending"));
        assertTrue(indexExists("uq_balance_transactions_subsite_profit"));
    }

    @Test
    void v68DisablesGlobalDeliveryTriggerAndPreservesLegacyAutomaticEvent() throws Exception {
        flyway("63").migrate();
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("myshop-v68-media-cutover-");
        try {
            var storage = new com.myshop.service.UploadStorage(root.toString());
            storage.initialize();
            var references = new com.myshop.service.ManagedMediaReferences(
                    jdbcTemplate, "/api/uploads", "http://localhost:3000");
            new com.myshop.service.MediaLegacyIndexer(jdbcTemplate, storage, references).indexBeforeCutover();
            flyway("67").migrate();

            UUID buyer = UUID.randomUUID();
            UUID order = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id,balance)
                    VALUES (?, ?, ?, 'migration-test', 'USER', 12347891, ?, 0)
                    """, buyer, "v68-buyer-" + buyer, buyer + "@example.com", defaultUserLevelId());
            jdbcTemplate.update("""
                    INSERT INTO orders(id,user_id,total_amount,actual_amount,status,order_type)
                    VALUES (?, ?, 5, 5, 'PAID', 'NORMAL')
                    """, order, buyer);
            jdbcTemplate.update("UPDATE orders SET status='DELIVERED', delivered_at=CURRENT_TIMESTAMP WHERE id=?", order);
            UUID legacyEvent = jdbcTemplate.queryForObject("""
                    SELECT id FROM support_system_events
                    WHERE source_type='ORDER' AND source_id=? AND event_type='ORDER_DELIVERED'
                    """, UUID.class, order);
            assertEquals(1, jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM support_activity
                    WHERE source_type='SYSTEM_RESULT' AND source_id=?
                    """, Integer.class, legacyEvent));

            Flyway latest = flyway();
            latest.migrate();

            assertEquals("80", latest.info().current().getVersion().getVersion());
            assertTrue(columnExists("support_system_events", "manual_delivery"));
            assertEquals(legacyEvent, jdbcTemplate.queryForObject("""
                    SELECT id FROM support_system_events
                    WHERE source_type='ORDER' AND source_id=? AND event_type='ORDER_DELIVERED'
                    """, UUID.class, order));
            assertFalse(jdbcTemplate.queryForObject("""
                    SELECT manual_delivery FROM support_system_events WHERE id=?
                    """, Boolean.class, legacyEvent));
            assertEquals(1, jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM support_activity
                    WHERE source_type='SYSTEM_RESULT' AND source_id=?
                    """, Integer.class, legacyEvent));
            assertEquals(0, jdbcTemplate.queryForObject("""
                    SELECT count(*) FROM pg_trigger t
                    JOIN pg_class c ON c.oid=t.tgrelid
                    JOIN pg_namespace n ON n.oid=c.relnamespace
                    WHERE n.nspname='public' AND c.relname='orders'
                      AND t.tgname='support_order_delivery_event' AND NOT t.tgisinternal
                    """, Integer.class));
            assertFalse(functionExists("support_order_delivery_event"));
        } finally {
            try (var paths = java.nio.file.Files.walk(root)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    java.nio.file.Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    void freshDatabaseBuildsCompleteCurrentBaselineWithoutHistoricalColumns() {
        Flyway flyway = flyway();
        migrateLatest();

        assertEquals("80", flyway.info().current().getVersion().getVersion());
        assertEquals(80, flyway.info().all().length);
        for (String table : List.of(
                "users", "user_levels", "product_categories", "products", "product_specs",
                "product_level_price_overrides", "subsites", "subsite_settings", "subsite_allowed_levels",
                "subsite_opening_records", "subsite_product_prices", "subsite_level_markups", "subsite_hidden_products",
                "card_import_batches", "orders", "order_items", "card_keys", "auth_sessions",
                "payment_channels", "site_configs", "user_number_sequences", "balance_transactions", "operation_logs",
                "visit_stats", "webhook_events", "manual_stocks", "payment_attempts",
                "card_key_reclaims", "after_sale_requests", "after_sale_attachments", "after_sale_messages",
                "sales_channel_accounts", "sales_channel_listings", "sales_channel_listing_generations",
                "sales_channel_listing_generation_specs",
                "sales_channel_operations")) {
            assertTrue(tableExists(table), "missing table: " + table);
        }
        for (String column : List.of("token_hash", "user_id", "user_role", "auth_version", "created_at",
                "last_seen_at", "renewed_at", "expires_at", "revoked_at", "revoked_reason")) {
            assertTrue(columnExists("auth_sessions", column), "missing authentication session column: " + column);
        }
        assertEquals("30", jdbcTemplate.queryForObject(
                "SELECT config_value FROM site_configs WHERE config_key='login_duration_days'", String.class));
        assertEquals("false", jdbcTemplate.queryForObject(
                "SELECT config_value FROM site_configs WHERE config_key='low_stock_attention_enabled'", String.class));
        assertTrue(indexExists("idx_webhook_events_payment_attention"));
        assertTrue(indexExists("idx_manual_stocks_product_attention"));
        for (String column : List.of("id", "provider", "provider_account_id", "display_name", "status",
                "is_enabled", "capabilities", "last_verified_at", "last_login_at", "created_at", "updated_at")) {
            assertTrue(columnExists("sales_channel_accounts", column), "missing account column: " + column);
        }
        for (String column : List.of("id", "sales_channel_account_id", "product_id",
                "desired_state", "status", "desired_revision", "applied_revision", "provider_config",
                "management_mode",
                "applied_fingerprint", "desired_fingerprint", "is_enabled", "last_synced_at",
                "last_error_code", "last_error_message", "convergence_adopted_external_item_id",
                "convergence_adopted_at",
                "created_at", "updated_at")) {
            assertTrue(columnExists("sales_channel_listings", column), "missing listing column: " + column);
        }
        for (String column : List.of("id", "sales_channel_listing_id", "sales_channel_account_id",
                "generation_no", "external_item_id", "generation_state", "replaces_generation_id", "origin", "activated_at", "retired_at",
                "created_at", "updated_at")) {
            assertTrue(columnExists("sales_channel_listing_generations", column),
                    "missing listing generation column: " + column);
        }
        for (String column : List.of("id", "sales_channel_listing_generation_id", "product_spec_id", "external_sku_id",
                "provider_mapping", "created_at", "updated_at")) {
            assertTrue(columnExists("sales_channel_listing_generation_specs", column),
                    "missing listing generation spec column: " + column);
        }
        for (String column : List.of("id", "sales_channel_listing_id", "operation_type", "status",
                "desired_revision", "target_generation_id", "result_generation_id", "idempotency_key", "payload", "result", "attempt_count",
                "next_attempt_at", "started_at", "finished_at", "last_error_code", "last_error_message",
                "created_at", "updated_at")) {
            assertTrue(columnExists("sales_channel_operations", column), "missing operation column: " + column);
        }
        assertEquals("jsonb", dataType("sales_channel_accounts", "capabilities"));
        assertEquals("jsonb", dataType("sales_channel_listings", "provider_config"));
        assertEquals("NO", nullableValue("sales_channel_listings", "is_enabled"));
        assertEquals("NO", nullableValue("sales_channel_listings", "management_mode"));
        assertEquals("NO", nullableValue("sales_channel_listings", "convergence_cutover_state"));
        assertTrue(defaultValue("sales_channel_listings", "convergence_cutover_state").contains("UNCERTIFIED"));
        assertEquals("YES", nullableValue("sales_channel_listings", "desired_fingerprint"));
        assertTrue(defaultValue("sales_channel_listings", "is_enabled").contains("false"));
        assertTrue(defaultValue("sales_channel_listings", "management_mode").contains("MANAGED"));
        assertEquals("jsonb", dataType("sales_channel_listing_generation_specs", "provider_mapping"));
        assertEquals("jsonb", dataType("sales_channel_operations", "payload"));
        assertEquals("jsonb", dataType("sales_channel_operations", "result"));
        assertEquals("NO", nullableValue("sales_channel_accounts", "capabilities"));
        assertEquals("NO", nullableValue("sales_channel_listings", "provider_config"));
        assertEquals("NO", nullableValue("sales_channel_listing_generation_specs", "provider_mapping"));
        assertEquals("NO", nullableValue("sales_channel_operations", "payload"));
        assertTrue(defaultValue("sales_channel_accounts", "capabilities").contains("{}"));
        assertTrue(defaultValue("sales_channel_listings", "provider_config").contains("{}"));
        assertTrue(defaultValue("sales_channel_listing_generation_specs", "provider_mapping").contains("{}"));
        assertTrue(defaultValue("sales_channel_operations", "payload").contains("{}"));
        for (String constraint : List.of("uq_sales_channel_accounts_provider_account",
                "uq_sales_channel_listings_account_product", "uq_sales_channel_listings_id_account",
                "uq_sales_channel_listing_generations_account_item", "uq_sales_channel_listing_generations_listing_no",
                "uq_sales_channel_operations_idempotency_key")) {
            assertTrue(indexExists(constraint), "missing unique index: " + constraint);
        }
        for (String foreignKey : List.of("fk_sales_channel_listings_account", "fk_sales_channel_listings_product",
                "fk_sales_channel_listing_generations_listing_account",
                "fk_sales_channel_listing_generation_specs_generation",
                "fk_sales_channel_listing_generation_specs_product_spec",
                "fk_sales_channel_operations_listing", "fk_sales_channel_operations_target_generation")) {
            assertTrue(foreignKeyExists(foreignKey), "missing foreign key: " + foreignKey);
            assertTrue(foreignKeyUsesNoAction(foreignKey), "sales channel history must not cascade-delete: " + foreignKey);
        }
        for (String index : List.of("idx_sales_channel_listings_product", "idx_sales_channel_listings_account_status",
                "idx_sales_channel_listing_generations_listing", "idx_sales_channel_listing_generations_account_item",
                "idx_sales_channel_listing_generation_specs_product_spec",
                "idx_sales_channel_operations_worker", "idx_sales_channel_operations_listing_revision",
                "uq_sales_channel_operations_running_listing")) {
            assertTrue(indexExists(index), "missing sales channel index: " + index);
        }
        assertTrue(checkConstraintExists("sales_channel_accounts_provider_check"));
        assertTrue(checkConstraintExists("sales_channel_accounts_status_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_desired_state_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_status_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_revisions_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_management_mode_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_cutover_state_check"));
        assertTrue(checkConstraintExists("sales_channel_listings_cutover_evidence_check"));
        String managementModeConstraint = jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class, "sales_channel_listings_management_mode_check");
        assertTrue(managementModeConstraint.contains("TAKEOVER_PENDING"));
        assertTrue(checkConstraintExists("sales_channel_operations_type_check"));
        assertTrue(checkConstraintExists("sales_channel_operations_status_check"));
        assertTrue(checkConstraintExists("sales_channel_operations_generation_semantics_check"));
        assertTrue(checkConstraintExists("sales_channel_operations_result_semantics_check"));
        assertTrue(checkConstraintExists("sales_channel_listing_generations_state_check"));
        String operationGenerationConstraint = jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class, "sales_channel_operations_generation_semantics_check");
        assertTrue(operationGenerationConstraint.contains("ENSURE_LISTING"));
        assertTrue(indexExists("uq_sales_channel_listing_generations_current_state"));
        assertTrue(indexExists("uq_sales_channel_listing_generations_candidate_state"));
        assertTrue(indexExists("uq_sales_channel_listing_generations_successor_source"));
        assertTrue(indexExists("idx_sales_channel_cutover_cert_listing_created"));
        assertTrue(tableExists("sales_channel_cutover_certifications"));
        assertTrue(columnExists("sales_channel_cutover_certifications", "agent_state_digest"));
        assertTrue(columnExists("sales_channel_cutover_certifications", "bootstrap_operation_id"));
        assertTrue(foreignKeyExists("fk_sales_channel_cutover_cert_listing"));
        assertTrue(foreignKeyUsesNoAction("fk_sales_channel_cutover_cert_listing"));
        assertTrue(foreignKeyExists("fk_sales_channel_cutover_cert_bootstrap_operation"));
        assertTrue(foreignKeyUsesNoAction("fk_sales_channel_cutover_cert_bootstrap_operation"));
        assertTrue(foreignKeyExists("fk_sales_channel_listings_cutover_certification"));
        assertTrue(foreignKeyUsesNoAction("fk_sales_channel_listings_cutover_certification"));
        assertFalse(columnExists("sales_channel_listings", "external_item_id"));
        assertFalse(tableExists("sales_channel_listing_specs"));
        assertFalse(columnExists("sales_channel_listing_generations", "is_current"));
        assertFalse(columnExists("sales_channel_operations", "sales_channel_listing_generation_id"));
        assertFalse(indexExists("uq_sales_channel_listing_generations_current"));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND column_name LIKE 'xianyu_%'
                """, Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name LIKE 'sales_channel_%'
                  AND column_name ~* '(cookie|token|password)'
                """, Integer.class));
        assertFalse(tableExists("cart_items"));
        assertFalse(tableExists("wholesale_rules"));
        assertFalse(columnExists("orders", "email"));
        assertFalse(indexExists("idx_orders_email_status"));
        String retiredLookupHash = String.join("_", "lookup", "token", "hash");
        String retiredGuestCredential = String.join("_", "guest", "lookup", "token");
        assertTrue(columnExists("orders", "order_no"));
        assertEquals("bigint", dataType("orders", "order_no"));
        assertEquals("NO", nullableValue("orders", "order_no"));
        assertTrue(tableExists("order_no_registry"));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = 'orders' AND column_name = 'order_no' AND column_default IS NOT NULL", Integer.class));
        assertFalse(columnExists("orders", retiredLookupHash));
        assertFalse(columnExists("orders", retiredGuestCredential));
        assertTrue(checkConstraintExists("orders_order_no_positive"));
        assertTrue(checkConstraintExists("balance_transactions_refund_contract_check"));
        for (String column : List.of(
                "card_key_id", "order_id", "order_item_id", "product_id", "spec_id",
                "operator_id", "original_sold_at", "reclaimed_at", "created_at")) {
            assertTrue(columnExists("card_key_reclaims", column),
                    "missing card key reclaim column: " + column);
        }
        assertTrue(indexExists("uq_card_key_reclaims_order_card_key"));
        assertTrue(indexExists("idx_card_key_reclaims_order"));
        assertTrue(indexExists("orders_order_no_key"));
        assertFalse(sequenceExists("order_no_sequence"));
        assertTrue(functionExists("generate_order_business_number"));
        assertTrue(functionExists("prevent_order_no_update"));
        assertTrue(functionExists("prevent_sales_channel_listing_revision_regression"));
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname = ?
                """, Integer.class, "trg_sales_channel_listings_revision_monotonic"));
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname = ?
                """, Integer.class, "trg_orders_order_no_immutable"));
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname = ?
                """, Integer.class, "trg_orders_order_no_generate"));
        assertTrue(indexExists("idx_card_keys_order"));
        assertTrue(columnExists("orders", "order_type"));
        assertEquals("NO", nullableValue("orders", "order_type"));
        assertTrue(defaultValue("orders", "order_type").contains("NORMAL"));
        assertTrue(checkConstraintExists("orders_order_type_check"));
        assertTrue(indexExists("idx_orders_type_created"));
        assertTrue(columnExists("orders", "payment_channel_code"));
        assertTrue(columnExists("orders", "refunded_at"));
        assertTrue(checkConstraintExists("orders_status_check"));
        assertTrue(checkConstraintExists("orders_payment_method_channel_check"));
        assertTrue(indexExists("idx_orders_payment_method_channel_status"));
        assertTrue(indexExists("uq_balance_transactions_order_payment"));
        assertTrue(indexExists("uq_balance_transactions_order_refund"));

        for (String column : List.of(
                "order_id", "user_id", "status", "source_order_status", "reason",
                "rejection_reason", "waiting_for", "last_activity_at", "handled_by", "submitted_at",
                "handled_at", "created_at", "updated_at")) {
            assertTrue(columnExists("after_sale_requests", column),
                    "missing after-sale request column: " + column);
        }
        assertTrue(foreignKeyExists("after_sale_requests_order_id_fkey"));
        assertTrue(foreignKeyExists("after_sale_requests_user_id_fkey"));
        assertTrue(foreignKeyExists("after_sale_requests_handled_by_fkey"));
        assertTrue(checkConstraintExists("after_sale_requests_status_check"));
        assertTrue(checkConstraintExists("after_sale_requests_source_status_check"));
        assertTrue(checkConstraintExists("after_sale_requests_reason_check"));
        assertTrue(checkConstraintExists("after_sale_requests_rejection_reason_check"));
        assertTrue(checkConstraintExists("after_sale_requests_waiting_for_check"));
        assertTrue(checkConstraintExists("after_sale_requests_handled_check"));
        assertTrue(indexExists("idx_after_sale_requests_user_submitted"));
        assertTrue(indexExists("idx_after_sale_requests_order_submitted"));
        assertTrue(indexExists("idx_after_sale_requests_status_submitted"));
        assertTrue(indexExists("uq_after_sale_requests_pending_order"));
        assertTrue(indexExists("idx_after_sale_requests_pending_attention"));
        String pendingIndexDefinition = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?",
                String.class, "uq_after_sale_requests_pending_order");
        assertTrue(pendingIndexDefinition.contains("UNIQUE"));
        assertTrue(pendingIndexDefinition.contains("WHERE"));
        assertTrue(pendingIndexDefinition.contains("PENDING"));

        for (String column : List.of(
                "request_id", "storage_key", "original_filename", "content_type",
                "file_size", "created_at", "updated_at", "message_id")) {
            assertTrue(columnExists("after_sale_attachments", column),
                    "missing after-sale attachment column: " + column);
        }
        assertTrue(foreignKeyExists("after_sale_attachments_request_id_fkey"));
        assertTrue(foreignKeyExists("after_sale_attachments_message_request_fkey"));
        assertTrue(checkConstraintExists("after_sale_attachments_file_size_check"));
        assertTrue(indexExists("idx_after_sale_attachments_request_created"));
        assertTrue(indexExists("idx_after_sale_attachments_message_created"));
        for (String column : List.of(
                "id", "request_id", "sender_type", "sender_user_id", "content", "created_at")) {
            assertTrue(columnExists("after_sale_messages", column),
                    "missing after-sale message column: " + column);
        }
        assertTrue(foreignKeyExists("after_sale_messages_request_id_fkey"));
        assertTrue(foreignKeyExists("after_sale_messages_sender_user_id_fkey"));
        assertTrue(checkConstraintExists("after_sale_messages_sender_type_check"));
        assertTrue(checkConstraintExists("after_sale_messages_content_check"));
        assertTrue(indexExists("idx_after_sale_messages_request_created"));
        assertTrue(columnExists("products", "product_no"));
        assertEquals("bigint", dataType("products", "product_no"));
        assertEquals("NO", nullableValue("products", "product_no"));
        assertTrue(columnExists("products", "sort_weight"));
        assertFalse(columnExists("products", "sort_order"));
        assertTrue(columnExists("order_items", "product_no"));
        assertEquals("bigint", dataType("order_items", "product_no"));
        assertEquals("NO", nullableValue("order_items", "product_no"));
        assertTrue(indexExists("products_product_no_key"));
        assertTrue(sequenceExists("product_no_sequence"));
        assertFalse(columnExists("products", "product_code"));
        assertFalse(columnExists("order_items", "product_code"));
        assertFalse(sequenceExists("product_code_sequence"));
        assertFalse(tableExists("currencies"));
        assertFalse(tableExists("points_logs"));

        assertTrue(columnExists("users", "balance"));
        assertEquals("NO", nullableValue("users", "balance"));
        assertEquals("numeric", dataType("users", "balance"));
        assertEquals("12", numericPrecision("users", "balance"));
        assertEquals("2", numericScale("users", "balance"));
        assertNotNull(defaultValue("users", "balance"));
        assertTrue(defaultValue("users", "balance").contains("0.00"));
        assertTrue(checkConstraintExists("users_balance_non_negative"));
        assertTrue(columnExists("users", "user_no"));
        assertEquals("bigint", dataType("users", "user_no"));
        assertTrue(indexExists("uq_users_user_no_user"));
        assertTrue(indexExists("uq_users_email_normalized"));
        assertTrue(indexExists("uq_users_username_ci"));
        assertTrue(indexExists("uq_users_phone"));
        assertTrue(checkConstraintExists("users_phone_format_check"));
        assertTrue(columnExists("users", "phone"));
        assertEquals("YES", nullableValue("users", "phone"));
        assertEquals("YES", nullableValue("users", "email"));
        assertTrue(indexExists("uq_users_single_super_admin"));
        assertTrue(columnExists("users", "user_level_id"));
        assertTrue(columnExists("users", "auth_version"));
        assertEquals("NO", nullableValue("users", "auth_version"));
        assertEquals("0", defaultValue("users", "auth_version"));
        assertTrue(columnExists("users", "avatar_url"));
        assertEquals("YES", nullableValue("users", "avatar_url"));
        assertEquals(500, jdbcTemplate.queryForObject("""
                SELECT character_maximum_length
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'users' AND column_name = 'avatar_url'
                """, Integer.class));
        assertTrue(columnExists("users", "last_login_ip"));
        assertEquals("YES", nullableValue("users", "last_login_ip"));
        assertTrue(columnExists("users", "last_login_at"));
        assertEquals("YES", nullableValue("users", "last_login_at"));
        assertTrue(checkConstraintExists("users_user_level_role_check"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM user_levels WHERE is_default = true", Integer.class));
        assertEquals("普通会员", jdbcTemplate.queryForObject(
                "SELECT name FROM user_levels WHERE is_default = true", String.class));
        assertEquals("RETAIL", jdbcTemplate.queryForObject(
                "SELECT pricing_type FROM user_levels WHERE is_default = true", String.class));
        assertEquals(true, jdbcTemplate.queryForObject(
                "SELECT enabled FROM user_levels WHERE is_default = true", Boolean.class));
        assertEquals("7", numericPrecision("user_levels", "markup_rate"));
        assertEquals("4", numericScale("user_levels", "markup_rate"));
        assertTrue(indexExists("uq_user_levels_single_default"));
        assertEquals("character varying", dataType("users", "phone"));
        assertEquals(11, jdbcTemplate.queryForObject("""
                SELECT character_maximum_length
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'users' AND column_name = 'phone'
                """, Integer.class));
        assertEquals(10000L, jdbcTemplate.queryForObject(
                "SELECT next_user_no FROM user_number_sequences WHERE id = 1", Long.class));
        for (String column : List.of(
                "user_id", "type", "amount", "delta", "balance_before", "balance_after",
                "reason", "operator_id", "order_id", "created_at")) {
            assertTrue(columnExists("balance_transactions", column),
                    "missing balance transaction column: " + column);
        }
        assertTrue(indexExists("idx_balance_transactions_user_created"));
        assertEquals("YES", nullableValue("balance_transactions", "reason"));

        UUID defaultLevelId = defaultUserLevelId();
        UUID defaultBalanceUserId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no, user_level_id)
                VALUES (?, ?, ?, 'test-hash', 'USER', ?, ?)
                """, defaultBalanceUserId, "balance-default-user", "balance-default@example.com", 10000L,
                defaultLevelId);
        jdbcTemplate.update("UPDATE users SET phone = '13800138000' WHERE id = ?", defaultBalanceUserId);
        BigDecimal defaultBalance = jdbcTemplate.queryForObject(
                "SELECT balance FROM users WHERE id = ?", BigDecimal.class, defaultBalanceUserId);
        assertNotNull(defaultBalance);
        assertEquals(0, defaultBalance.compareTo(BigDecimal.ZERO));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no, user_level_id, balance)
                VALUES (?, ?, ?, 'test-hash', 'USER', ?, ?, ?)
                """, UUID.randomUUID(), "negative-balance-user", "negative-balance@example.com", 10001L,
                defaultLevelId, new BigDecimal("-0.01")));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no, user_level_id, phone)
                VALUES (?, ?, ?, 'test-hash', 'USER', ?, ?, ?)
                """, UUID.randomUUID(), "duplicate-phone-user", "duplicate-phone@example.com", 10001L,
                defaultLevelId, "13800138000"));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role, user_no)
                VALUES (?, 'invalid-user-without-level', 'test-hash', 'USER', 10002)
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role, user_level_id)
                VALUES (?, 'invalid-admin-with-level', 'test-hash', 'ADMIN', ?)
                """, UUID.randomUUID(), defaultLevelId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role, user_level_id)
                VALUES (?, 'invalid-super-admin-with-level', 'test-hash', 'SUPER_ADMIN', ?)
                """, UUID.randomUUID(), defaultLevelId));
        UUID superAdminId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role)
                VALUES (?, 'migration-super-admin', 'test-hash', 'SUPER_ADMIN')
                """, superAdminId);
        assertEquals("SUPER_ADMIN", jdbcTemplate.queryForObject(
                "SELECT role FROM users WHERE id = ?", String.class, superAdminId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role, user_no)
                VALUES (?, 'invalid-super-admin', 'test-hash', 'SUPER_ADMIN', 10002)
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role)
                VALUES (?, 'invalid-user-without-number', 'test-hash', 'USER')
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO users(id, username, password_hash, role)
                VALUES (?, 'second-super-admin', 'test-hash', 'SUPER_ADMIN')
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, enabled, is_default, upgrade_rank, upgrade_price)
                VALUES ('另一个默认等级', 'RETAIL', NULL, true, true, 100, 0)
                """));

        assertFalse(columnExists("users", "points"));
        assertFalse(columnExists("orders", "points_deducted"));
        assertFalse(columnExists("orders", "points_discount"));
        assertFalse(columnExists("products", "currency"));
        assertEquals(0, configCount("points_enabled"));
        assertEquals(0, configCount("points_rate"));

        assertTrue(columnExists("products", "delivery_type"));
        assertTrue(columnExists("products", "customer_input_fields"));
        assertTrue(columnExists("products", "stock_mode"));
        assertTrue(columnExists("products", "retail_price"));
        assertTrue(columnExists("products", "cost_price"));
        assertFalse(columnExists("products", "base_price"));
        assertFalse(columnExists("products", "wholesale_enabled"));
        assertEquals("10", numericPrecision("products", "retail_price"));
        assertEquals("2", numericScale("products", "retail_price"));
        assertEquals("10", numericPrecision("products", "cost_price"));
        assertEquals("2", numericScale("products", "cost_price"));
        assertTrue(columnExists("product_specs", "retail_price"));
        assertTrue(columnExists("product_specs", "cost_price"));
        assertFalse(columnExists("product_specs", "price"));
        assertTrue(columnExists("orders", "user_level_id_snapshot"));
        assertTrue(columnExists("orders", "user_level_name_snapshot"));
        assertEquals("YES", nullableValue("orders", "user_level_id_snapshot"));
        assertEquals("YES", nullableValue("orders", "user_level_name_snapshot"));
        assertFalse(columnExists("orders", "user_level_id"));
        assertFalse(columnExists("orders", "user_level_name"));
        assertFalse(columnExists("orders", "user_level_pricing_type"));
        assertFalse(columnExists("orders", "user_level_markup_rate"));
        assertTrue(columnExists("order_items", "cost_price_snapshot"));
        assertTrue(columnExists("order_items", "retail_price_snapshot"));
        assertTrue(columnExists("order_items", "pricing_source"));
        assertFalse(columnExists("order_items", "cost_price"));
        assertFalse(columnExists("order_items", "retail_price"));
        assertEquals("NO", nullableValue("order_items", "cost_price_snapshot"));
        assertEquals("NO", nullableValue("order_items", "retail_price_snapshot"));
        assertEquals("NO", nullableValue("order_items", "pricing_source"));
        assertTrue(indexExists("uq_product_level_price_overrides_no_spec"));
        assertTrue(indexExists("uq_product_level_price_overrides_with_spec"));
        assertTrue(checkConstraintExists("user_levels_pricing_markup_check"));
        assertTrue(checkConstraintExists("user_levels_default_enabled_check"));
        assertTrue(checkConstraintExists("order_items_pricing_source_check"));
        assertTrue(columnExists("order_items", "customer_inputs"));
        assertTrue(columnExists("order_items", "delivery_notified_at"));
        assertTrue(columnExists("order_items", "customer_delivery_content"));
        assertEquals("YES", nullableValue("order_items", "customer_delivery_content"));
        assertTrue(columnExists("order_items", "product_cover_url"));
        assertEquals("text", dataType("order_items", "product_cover_url"));
        assertEquals("YES", nullableValue("order_items", "product_cover_url"));
        assertTrue(functionExists("prevent_order_item_product_cover_update"));
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname = ?
                """, Integer.class, "trg_order_items_product_cover_url_immutable"));
        assertTrue(columnExists("card_keys", "content_parts"));
        assertTrue(columnExists("card_keys", "content_fingerprint"));

        assertFalse(columnExists("products", "customer_input_type"));
        assertFalse(columnExists("order_items", "customer_input_type"));
        assertFalse(columnExists("order_items", "customer_input_value"));
        assertFalse(columnExists("card_keys", "content"));

        for (String[] column : List.of(
                new String[]{"products", "delivery_type"},
                new String[]{"products", "customer_input_fields"},
                new String[]{"products", "stock_mode"},
                new String[]{"order_items", "delivery_type"},
                new String[]{"order_items", "customer_inputs"},
                new String[]{"order_items", "stock_mode"},
                new String[]{"order_items", "fulfillment_status"})) {
            assertEquals("NO", nullableValue(column[0], column[1]),
                    column[0] + "." + column[1] + " must be required");
        }
        assertNotNull(defaultValue("products", "delivery_type"));
        assertNotNull(defaultValue("products", "customer_input_fields"));
        assertNotNull(defaultValue("products", "stock_mode"));
        assertNotNull(defaultValue("order_items", "customer_inputs"));

        assertTrue(indexExists("idx_card_keys_pool_fingerprint"));
        assertTrue(indexExists("idx_card_keys_available_pool"));
        assertFalse(indexExists("uq_card_key_pool_content"));
        assertEquals(0, configCount("contact_items"));
        assertTrue(columnExists("payment_channels", "payment_hint"));
        assertTrue(columnExists("payment_channels", "badge_text"));
        assertTrue(columnExists("payment_attempts", "provider_config_snapshot"));
        assertTrue(columnExists("payment_attempts", "next_action"));
        assertTrue(indexExists("uq_payment_attempts_merchant_trade_no"));
        assertTrue(indexExists("idx_payment_attempts_order_status_expires"));
        assertTrue(indexExists("idx_payment_attempts_provider_trade_no"));
        assertTrue(columnExists("webhook_events", "payment_attempt_id"));
        assertFalse(columnExists("orders", "payment_" + "url"));
        assertFalse(columnExists("orders", "qrcode" + "_url"));
        assertFalse(columnExists("orders", "epay" + "_trade_no"));
        for (String retiredKey : List.of("github_url", "contact_telegram", "contact_telegram_group")) {
            assertEquals(0, configCount(retiredKey), "retired config key must not be seeded: " + retiredKey);
        }
    }

    @Test
    void v38UpgradeFailsClosedAndCertificationHistoryCannotBeChangedOrDeleted() {
        flyway("38").migrate();
        UUID accountId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        insertCurrentProduct(productId, "v38-cutover-product");
        jdbcTemplate.update("""
                INSERT INTO sales_channel_accounts(id, provider, provider_account_id, status)
                VALUES (?, 'XIANYU', 'v38-cutover-account', 'CONNECTED')
                """, accountId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_listings(id, sales_channel_account_id, product_id,
                    management_mode, is_enabled, desired_state, desired_revision, applied_revision)
                VALUES (?, ?, ?, 'MANAGED', true, 'ONLINE', 5, 5)
                """, listingId, accountId, productId);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertEquals("NO", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'sales_channel_cutover_certifications'
                    AND column_name = 'bootstrap_operation_id'
                """, String.class));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO sales_channel_cutover_certifications(
                    id, sales_channel_listing_id, desired_revision, desired_state,
                    desired_fingerprint, agent_state_digest, requires_adoption,
                    bootstrap_operation_id, evidence, created_at)
                VALUES (?, ?, 5, 'ONLINE', ?, ?, false, NULL, '{}'::jsonb, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), listingId, "a".repeat(64), "b".repeat(64)));
        assertEquals("UNCERTIFIED", jdbcTemplate.queryForObject(
                "SELECT convergence_cutover_state FROM sales_channel_listings WHERE id = ?",
                String.class, listingId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT convergence_certification_id FROM sales_channel_listings WHERE id = ?",
                UUID.class, listingId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT convergence_activated_at FROM sales_channel_listings WHERE id = ?",
                LocalDateTime.class, listingId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                UPDATE sales_channel_listings SET convergence_cutover_state = 'ACTIVE' WHERE id = ?
                """, listingId));

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        for (UUID id : List.of(first, second)) {
            UUID bootstrapOperationId = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO sales_channel_operations(
                        id, sales_channel_listing_id, operation_type, status, desired_revision,
                        idempotency_key, payload, attempt_count)
                    VALUES (?, ?, 'ENSURE_LISTING', 'PENDING', 5, ?, '{}'::jsonb, 0)
                    """, bootstrapOperationId, listingId, "bootstrap-" + bootstrapOperationId);
            jdbcTemplate.update("""
                    INSERT INTO sales_channel_cutover_certifications(
                        id, sales_channel_listing_id, desired_revision, desired_state,
                        desired_fingerprint, current_external_item_id, agent_state_digest,
                        requires_adoption, bootstrap_operation_id, evidence, created_at)
                    VALUES (?, ?, 5, 'ONLINE', ?, 'item-1', ?, false, ?, '{}'::jsonb, CURRENT_TIMESTAMP)
                    """, id, listingId, "a".repeat(64), "b".repeat(64), bootstrapOperationId);
        }
        jdbcTemplate.update("""
                UPDATE sales_channel_listings SET convergence_cutover_state = 'CERTIFIED',
                    convergence_certification_id = ? WHERE id = ?
                """, first, listingId);
        jdbcTemplate.update("""
                UPDATE sales_channel_listings SET convergence_certification_id = ? WHERE id = ?
                """, second, listingId);
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sales_channel_cutover_certifications WHERE sales_channel_listing_id = ?",
                Integer.class, listingId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                UPDATE sales_channel_cutover_certifications SET desired_revision = 6 WHERE id = ?
                """, first));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "DELETE FROM sales_channel_cutover_certifications WHERE id = ?", first));
    }

    @Test
    void v34BackfillsExistingListingsAsManaged() {
        flyway("33").migrate();

        UUID categoryId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO product_categories(id, name) VALUES (?, 'v34-category')", categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id)
                VALUES (?, 'v34-existing-product', 10.00, 5.00, ?)
                """, productId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_accounts(id, provider, provider_account_id, status)
                VALUES (?, 'XIANYU', 'v34-account', 'CONNECTED')
                """, accountId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_listings(id, sales_channel_account_id, product_id)
                VALUES (?, ?, ?)
                """, listingId, accountId, productId);

        migrateLatest();

        assertEquals("MANAGED", jdbcTemplate.queryForObject(
                "SELECT management_mode FROM sales_channel_listings WHERE id = ?", String.class, listingId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sales_channel_listings WHERE management_mode = 'MANAGED'", Integer.class));
    }

    @Test
    void v36MigratesLegacyProviderIdentitySpecsOrdersAndExistingItemOperationsExactly() {
        flyway("35").migrate();

        UUID categoryId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID productSpecId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        UUID legacySpecId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID publishOperationId = UUID.randomUUID();
        UUID channelOrderId = UUID.randomUUID();
        String itemId = "1084013851108";

        jdbcTemplate.update("INSERT INTO product_categories(id, name) VALUES (?, 'v36-category')", categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, product_no, retail_price, cost_price, category_id, spec_enabled)
                VALUES (?, 'v36-product', nextval('product_no_sequence'), 10.00, NULL, ?, true)
                """, productId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO product_specs(id, product_id, name, retail_price, cost_price)
                VALUES (?, ?, '月卡', 10.00, 5.00)
                """, productSpecId, productId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_accounts(id, provider, provider_account_id, status)
                VALUES (?, 'XIANYU', 'v36-account', 'CONNECTED')
                """, accountId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_listings(
                    id, sales_channel_account_id, product_id, external_item_id,
                    desired_state, status, desired_revision, applied_revision,
                    provider_config, management_mode, is_enabled, auto_fulfillment_enabled)
                VALUES (?, ?, ?, ?, 'OFFLINE', 'OFFLINE', 8, 8, '{}'::jsonb,
                        'MANAGED', false, false)
                """, listingId, accountId, productId, itemId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_listing_specs(
                    id, sales_channel_listing_id, product_spec_id, external_sku_id, provider_mapping)
                VALUES (?, ?, ?, '6304286850203', '{"provider_spec_name":"规格","provider_spec_value":"月卡"}'::jsonb)
                """, legacySpecId, listingId, productSpecId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_operations(
                    id, sales_channel_listing_id, operation_type, status, desired_revision,
                    idempotency_key, payload, result)
                VALUES (?, ?, 'SYNC', 'SUCCEEDED', 8, 'v36-sync-operation', '{}'::jsonb, '{}'::jsonb)
                """, operationId, listingId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_operations(
                    id, sales_channel_listing_id, operation_type, status, desired_revision,
                    idempotency_key, payload, result)
                VALUES (?, ?, 'PUBLISH', 'SUCCEEDED', 8, 'v36-publish-operation', '{}'::jsonb,
                        jsonb_build_object('item_id', ?))
                """, publishOperationId, listingId, itemId);
        jdbcTemplate.update("""
                INSERT INTO sales_channel_orders(
                    id, provider, sales_channel_account_id, sales_channel_listing_id,
                    external_order_no, external_item_id, quantity, amount, currency,
                    external_status, source_updated_at, source_fingerprint)
                VALUES (?, 'XIANYU', ?, ?, 'v36-order', ?, 1, 10.00, 'CNY',
                        'pending_ship', CURRENT_TIMESTAMP, repeat('a', 64))
                """, channelOrderId, accountId, listingId, itemId);

        migrateLatest();

        UUID generationId = jdbcTemplate.queryForObject("""
                SELECT id FROM sales_channel_listing_generations
                WHERE sales_channel_listing_id = ? AND generation_no = 1
                """, UUID.class, listingId);
        assertNotNull(generationId);
        assertEquals(itemId, jdbcTemplate.queryForObject(
                "SELECT external_item_id FROM sales_channel_listing_generations WHERE id = ?",
                String.class, generationId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sales_channel_listing_generations WHERE sales_channel_account_id = ? AND external_item_id = ?",
                Integer.class, accountId, itemId));
        assertEquals("6304286850203", jdbcTemplate.queryForObject(
                "SELECT external_sku_id FROM sales_channel_listing_generation_specs WHERE sales_channel_listing_generation_id = ?",
                String.class, generationId));
        assertEquals(generationId, jdbcTemplate.queryForObject(
                "SELECT sales_channel_listing_generation_id FROM sales_channel_orders WHERE id = ?",
                UUID.class, channelOrderId));
        assertEquals(generationId, jdbcTemplate.queryForObject(
                "SELECT target_generation_id FROM sales_channel_operations WHERE id = ?",
                UUID.class, operationId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT target_generation_id FROM sales_channel_operations WHERE id = ?",
                UUID.class, publishOperationId));
        assertEquals(generationId, jdbcTemplate.queryForObject(
                "SELECT result_generation_id FROM sales_channel_operations WHERE id = ?",
                UUID.class, publishOperationId));

        UUID generation2 = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO sales_channel_listing_generations(
                    id, sales_channel_listing_id, sales_channel_account_id, generation_no,
                    external_item_id, generation_state, origin, activated_at, retired_at)
                VALUES (?, ?, ?, 2, 'replacement-item', 'RETIRED', 'PUBLISH', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, generation2, listingId, accountId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO sales_channel_listing_generations(
                    id, sales_channel_listing_id, sales_channel_account_id, generation_no,
                    external_item_id, generation_state, origin, activated_at)
                VALUES (?, ?, ?, 3, 'third-item', 'CURRENT', 'PUBLISH', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), listingId, accountId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO sales_channel_listing_generations(
                    id, sales_channel_listing_id, sales_channel_account_id, generation_no,
                    external_item_id, generation_state, origin, activated_at, retired_at)
                VALUES (?, ?, ?, 3, ?, 'RETIRED', 'PUBLISH', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), listingId, accountId, itemId));
    }

    @Test
    void v29RenamesHistoricalRepliesBackfillsWaitingStateAndAddsConversationSchema() {
        flyway("28").migrate();
        UUID levelId = defaultUserLevelId();
        UUID userId = UUID.randomUUID();
        UUID pendingOrderId = UUID.randomUUID();
        UUID rejectedOrderId = UUID.randomUUID();
        UUID pendingRequestId = UUID.randomUUID();
        UUID rejectedRequestId = UUID.randomUUID();
        LocalDateTime submittedAt = LocalDateTime.of(2026, 9, 1, 10, 0);
        LocalDateTime handledAt = submittedAt.plusHours(3);

        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no, user_level_id)
                VALUES (?, 'v29-migration-user', 'v29-migration@example.com', 'test-hash', 'USER', 19001, ?)
                """, userId, levelId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, user_id, total_amount, actual_amount, status, order_type)
                VALUES (?, ?, 10.00, 10.00, 'AFTER_SALE', 'NORMAL'),
                       (?, ?, 10.00, 10.00, 'PAID', 'NORMAL')
                """, pendingOrderId, userId, rejectedOrderId, userId);
        jdbcTemplate.update("""
                INSERT INTO after_sale_requests(
                    id, order_id, user_id, status, source_order_status, reason,
                    admin_reply, handled_by, submitted_at, handled_at)
                VALUES (?, ?, ?, 'PENDING', 'PAID', '历史申请说明', NULL, NULL, ?, NULL),
                       (?, ?, ?, 'REJECTED', 'DELIVERED', '历史驳回说明', '历史管理员说明', ?, ?, ?)
                """, pendingRequestId, pendingOrderId, userId, submittedAt,
                rejectedRequestId, rejectedOrderId, userId, userId, submittedAt, handledAt);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertFalse(columnExists("after_sale_requests", "admin_reply"));
        assertEquals("历史管理员说明", jdbcTemplate.queryForObject(
                "SELECT rejection_reason FROM after_sale_requests WHERE id = ?", String.class,
                rejectedRequestId));
        assertEquals("ADMIN", jdbcTemplate.queryForObject(
                "SELECT waiting_for FROM after_sale_requests WHERE id = ?", String.class,
                pendingRequestId));
        assertEquals(submittedAt, jdbcTemplate.queryForObject(
                "SELECT last_activity_at FROM after_sale_requests WHERE id = ?", LocalDateTime.class,
                pendingRequestId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT waiting_for FROM after_sale_requests WHERE id = ?", String.class,
                rejectedRequestId));
        assertEquals(handledAt, jdbcTemplate.queryForObject(
                "SELECT last_activity_at FROM after_sale_requests WHERE id = ?", LocalDateTime.class,
                rejectedRequestId));

        UUID messageId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO after_sale_messages(id, request_id, sender_type, sender_user_id, content)
                VALUES (?, ?, 'CUSTOMER', ?, '补充说明')
                """, messageId, pendingRequestId, userId);
        UUID attachmentId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO after_sale_attachments(
                    id, request_id, message_id, storage_key, original_filename, content_type, file_size)
                VALUES (?, ?, ?, 'after-sales/v29/proof.png', 'proof.png', 'image/png', 12)
                """, attachmentId, pendingRequestId, messageId);
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM after_sale_attachments WHERE message_id = ?", Integer.class, messageId));
    }

    @Test
    void v27BackfillsAvailableProductCoversAndKeepsMissingLegacyCoversNullable() {
        flyway("26").migrate();
        UUID categoryId = UUID.randomUUID();
        UUID coveredProductId = UUID.randomUUID();
        UUID blankProductId = UUID.randomUUID();
        UUID missingProductId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name)
                VALUES (?, 'v27-category')
                """, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, cover_url, retail_price, cost_price, category_id)
                VALUES (?, 'v27-covered', 'https://cdn.example/v27-cover.png', 10.00, 5.00, ?)
                """, coveredProductId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, cover_url, retail_price, cost_price, category_id)
                VALUES (?, 'v27-blank', '   ', 10.00, 5.00, ?)
                """, blankProductId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type)
                VALUES (?, 30.00, 30.00, 'PAID', 'NORMAL')
                """, orderId);
        jdbcTemplate.update("""
                INSERT INTO order_items(id, order_id, product_id, product_no, product_title, quantity,
                                        unit_price, cost_price_snapshot, retail_price_snapshot, pricing_source, subtotal)
                VALUES (?, ?, ?, (SELECT product_no FROM products WHERE id = ?), 'v27-covered', 1,
                        10.00, 5.00, 10.00, 'RETAIL', 10.00),
                       (?, ?, ?, (SELECT product_no FROM products WHERE id = ?), 'v27-blank', 1,
                        10.00, 5.00, 10.00, 'RETAIL', 10.00),
                       (?, ?, ?, 999999, 'v27-missing', 1,
                        10.00, 5.00, 10.00, 'RETAIL', 10.00)
                """, UUID.randomUUID(), orderId, coveredProductId, coveredProductId,
                UUID.randomUUID(), orderId, blankProductId, blankProductId,
                UUID.randomUUID(), orderId, missingProductId);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertEquals("https://cdn.example/v27-cover.png", jdbcTemplate.queryForObject(
                "SELECT product_cover_url FROM order_items WHERE product_id = ?", String.class, coveredProductId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT product_cover_url FROM order_items WHERE product_id = ?", String.class, blankProductId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT product_cover_url FROM order_items WHERE product_id = ?", String.class, missingProductId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                UPDATE order_items
                SET product_cover_url = 'https://cdn.example/changed.png'
                WHERE product_id = ?
                """, coveredProductId));
    }

    @Test
    void v23AddsCategoryHierarchyAndPreservesExistingProductRelations() {
        flyway("22").migrate();
        UUID rootId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name, sort_order, is_deleted)
                VALUES (?, 'Legacy root', 7, 0)
                """, rootId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, customer_input_fields)
                VALUES (?, 'Legacy product', 10.00, 5.00, ?, '[]'::jsonb)
                """, productId, rootId);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertTrue(columnExists("product_categories", "parent_id"));
        assertEquals("YES", nullableValue("product_categories", "parent_id"));
        assertTrue(indexExists("idx_product_categories_parent_deleted_sort"));
        assertTrue(indexExists("uq_product_categories_root_name_active"));
        assertTrue(indexExists("uq_product_categories_child_name_active"));
        assertTrue(foreignKeyExists("product_categories_parent_fk"));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT parent_id FROM product_categories WHERE id = ?", UUID.class, rootId));
        assertEquals(rootId, jdbcTemplate.queryForObject(
                "SELECT category_id FROM products WHERE id = ?", UUID.class, productId));

        UUID childId = UUID.randomUUID();
        UUID otherRootId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name, parent_id)
                VALUES (?, 'Child', ?), (?, 'Other root', NULL)
                """, childId, rootId, otherRootId);
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name, parent_id, is_deleted)
                VALUES (?, 'Retired root', NULL, 1)
                """, UUID.randomUUID());
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name, parent_id)
                VALUES (?, 'Retired root', NULL)
                """, UUID.randomUUID());

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "INSERT INTO product_categories(id, name, parent_id) VALUES (?, 'Legacy root', NULL)",
                UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "INSERT INTO product_categories(id, name, parent_id) VALUES (?, 'Child', ?)",
                UUID.randomUUID(), rootId));
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name, parent_id)
                VALUES (?, 'Child', ?)
                """, UUID.randomUUID(), otherRootId);
    }

    @Test
    void v16NormalizesLegacyPaymentTypeAndRemovesAdministratorManagedUrls() {
        flyway("14").migrate();
        UUID channelId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO payment_channels(id, channel_code, channel_name, provider_type,
                                              payment_type, config_data)
                VALUES (?, 'wechat', '微信', 'epay', 'wechat',
                        '{"pid":"743794","key":"legacy-secret","api_url":"https://pay.example.com","notify_url":"https://old.example/notify","return_url":"https://old.example/return"}')
                """, channelId);

        migrateLatest();

        assertEquals("wxpay", jdbcTemplate.queryForObject(
                "SELECT payment_type FROM payment_channels WHERE id = ?", String.class, channelId));
        String configData = jdbcTemplate.queryForObject(
                "SELECT config_data FROM payment_channels WHERE id = ?", String.class, channelId);
        assertNotNull(configData);
        assertFalse(configData.contains("notify_url"));
        assertFalse(configData.contains("return_url"));
        assertTrue(columnExists("payment_channels", "payment_hint"));
        assertTrue(columnExists("payment_channels", "badge_text"));
    }

    @Test
    void epayConfigMigrationRetainsOnlyCanonicalFieldsAndPreservesCredentials() {
        flyway("16").migrate();
        UUID pageChannelId = UUID.randomUUID();
        UUID apiChannelId = UUID.randomUUID();
        UUID defaultChannelId = UUID.randomUUID();
        UUID emptyChannelId = UUID.randomUUID();
        UUID otherProviderId = UUID.randomUUID();
        String legacyCreateModeKey = String.join("_", "submit", "fallback", "enabled");

        jdbcTemplate.update("""
                INSERT INTO payment_channels(id, channel_code, channel_name, provider_type,
                                              payment_type, config_data)
                VALUES (?, 'epay-page', 'Epay page', 'epay', 'wxpay',
                        jsonb_build_object('pid', 'page-pid', 'KEY', 'page-key',
                                           'api_url', 'https://page.example', ?::text, true,
                                           'carrier_mode', 'open_in_client')::text),
                       (?, 'epay-api', 'Epay api', 'epay', 'alipay',
                        jsonb_build_object('pid', 'api-pid', 'key', 'api-key',
                                           'api_url', 'https://api.example', ?::text, false,
                                           'carrier_mode', 'redirect')::text),
                       (?, 'epay-default', 'Epay default', 'epay', 'wxpay',
                        '{"pid":"default-pid","key":"default-key","api_url":"https://default.example"}'),
                       (?, 'epay-empty', 'Epay empty', 'epay', 'alipay', NULL),
                       (?, 'other-provider', 'Other provider', 'other', 'alipay',
                        jsonb_build_object(?::text, true, 'merchant', 'unchanged')::text)
                """, pageChannelId, legacyCreateModeKey, apiChannelId, legacyCreateModeKey,
                defaultChannelId, emptyChannelId, otherProviderId, legacyCreateModeKey);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        for (UUID channelId : List.of(pageChannelId, apiChannelId, defaultChannelId)) {
            assertEquals(3, paymentChannelConfigKeyCount(channelId));
            assertNull(paymentChannelConfigValue(channelId, legacyCreateModeKey));
            assertNull(paymentChannelConfigValue(channelId, "create_mode"));
            assertNull(paymentChannelConfigValue(channelId, "carrier_mode"));
        }
        assertEquals(0, paymentChannelConfigKeyCount(emptyChannelId));
        assertNull(paymentChannelConfigValue(emptyChannelId, legacyCreateModeKey));
        assertNull(paymentChannelConfigValue(emptyChannelId, "create_mode"));
        assertNull(paymentChannelConfigValue(emptyChannelId, "carrier_mode"));
        assertEquals("page-pid", paymentChannelConfigValue(pageChannelId, "pid"));
        assertEquals("page-key", paymentChannelConfigValue(pageChannelId, "key"));
        assertEquals("https://page.example", paymentChannelConfigValue(pageChannelId, "api_url"));
        assertEquals("true", paymentChannelConfigValue(otherProviderId, legacyCreateModeKey));
        assertNull(paymentChannelConfigValue(otherProviderId, "create_mode"));
    }

    @Test
    void v19BackfillsOnlineChannelsClearsPickupFieldsAndEnforcesPaymentContract() {
        flyway("18").migrate();
        UUID onlineOrderId = UUID.randomUUID();
        UUID pickupOrderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'legacy-alipay')
                """, onlineOrderId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, 0.00, 0.00, 'PAID', 'ADMIN_PICKUP', 'ADMIN_PICKUP')
                """, pickupOrderId);

        migrateLatest();

        assertEquals("ONLINE", jdbcTemplate.queryForObject(
                "SELECT payment_method FROM orders WHERE id = ?", String.class, onlineOrderId));
        assertEquals("legacy-alipay", jdbcTemplate.queryForObject(
                "SELECT payment_channel_code FROM orders WHERE id = ?", String.class, onlineOrderId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT payment_method FROM orders WHERE id = ?", String.class, pickupOrderId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT payment_channel_code FROM orders WHERE id = ?", String.class, pickupOrderId));

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type,
                                   payment_method, payment_channel_code)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'ONLINE', NULL)
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type,
                                   payment_method, payment_channel_code)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'BALANCE', 'alipay')
                """, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type,
                                   payment_method, payment_channel_code)
                VALUES (?, 0.00, 0.00, 'PAID', 'ADMIN_PICKUP', 'ONLINE', 'alipay')
                """, UUID.randomUUID()));

        UUID userId = UUID.randomUUID();
        UUID ledgerOrderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'ORDER_PAYMENT', 1.00, -1.00, 2.00, 1.00, 'test', ?, ?)
                """, userId, userId, ledgerOrderId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'ORDER_PAYMENT', 1.00, -1.00, 1.00, 0.00, 'test', ?, ?)
                """, userId, userId, ledgerOrderId));

        UUID refundOrderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, '退款测试', ?, ?)
                """, userId, userId, refundOrderId);
        UUID refundWithoutReasonOrderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, NULL, ?, ?)
                """, userId, userId, refundWithoutReasonOrderId);
        UUID singleCharacterReasonOrderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, '好', ?, ?)
                """, userId, userId, singleCharacterReasonOrderId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 1.00, 2.00, '重复退款', ?, ?)
                """, userId, userId, refundOrderId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, -1.00, 1.00, 0.00, '退款测试', ?, ?)
                """, userId, userId, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 2.00, 1.00, 0.00, 1.00, '退款测试', ?, ?)
                """, userId, userId, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 2.00, '退款测试', ?, ?)
                """, userId, userId, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, '  ', ?, ?)
                """, userId, userId, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, ?, ?, ?)
                """, userId, "a".repeat(501), userId, UUID.randomUUID()));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO balance_transactions(user_id, type, amount, delta,
                    balance_before, balance_after, reason, operator_id, order_id)
                VALUES (?, 'REFUND', 1.00, 1.00, 0.00, 1.00, '退款测试', ?, NULL)
                """, userId, userId));

        UUID reclaimOrderId = UUID.randomUUID();
        UUID reclaimCardKeyId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO card_key_reclaims(id, card_key_id, order_id, product_id,
                                              operator_id, reclaimed_at)
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), reclaimCardKeyId, reclaimOrderId,
                UUID.randomUUID(), userId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO card_key_reclaims(id, card_key_id, order_id, product_id,
                                              operator_id, reclaimed_at)
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), reclaimCardKeyId, reclaimOrderId,
                UUID.randomUUID(), userId));
    }

    @Test
    void canonicalEpayConfigMigrationIsIdempotentForAlreadyCanonicalRows() {
        flyway("17").migrate();
        UUID channelId = UUID.randomUUID();
        String canonical = "{\"key\":\"canonical-key\",\"pid\":\"canonical-pid\","
                + "\"api_url\":\"https://canonical.example\"}";
        jdbcTemplate.update("""
                INSERT INTO payment_channels(id, channel_code, channel_name, provider_type,
                                              payment_type, config_data)
                VALUES (?, 'epay-canonical', 'Epay canonical', 'epay', 'wxpay', ?)
                """, channelId, canonical);

        migrateLatest();
        String afterFirstMigration = jdbcTemplate.queryForObject(
                "SELECT config_data FROM payment_channels WHERE id = ?", String.class, channelId);
        migrateLatest();
        String afterSecondMigration = jdbcTemplate.queryForObject(
                "SELECT config_data FROM payment_channels WHERE id = ?", String.class, channelId);

        assertEquals(canonical, afterFirstMigration);
        assertEquals(afterFirstMigration, afterSecondMigration);
        assertEquals(3, paymentChannelConfigKeyCount(channelId));
    }

    @Test
    void v10ToV11RenamesProductWeightBackfillsNumbersAndProtectsSnapshots() {
        flyway("9").migrate();
        UUID categoryId = UUID.randomUUID();
        UUID firstProductId = UUID.randomUUID();
        UUID secondProductId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();
        LocalDateTime firstCreatedAt = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime secondCreatedAt = firstCreatedAt.plusMinutes(1);

        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name)
                VALUES (?, 'v10-category')
                """, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, created_at, updated_at, title, retail_price, cost_price, category_id, sort_order)
                VALUES (?, ?, ?, 'v10-first', 10.00, 5.00, ?, 7)
                """, firstProductId, firstCreatedAt, firstCreatedAt, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, created_at, updated_at, title, retail_price, cost_price, category_id, sort_order)
                VALUES (?, ?, ?, 'v10-second', 12.00, 6.00, ?, -2)
                """, secondProductId, secondCreatedAt, secondCreatedAt, categoryId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, orderId);
        jdbcTemplate.update("""
                INSERT INTO order_items(id, order_id, product_id, product_title, quantity, unit_price,
                                        cost_price_snapshot, retail_price_snapshot, pricing_source, subtotal)
                VALUES (?, ?, ?, 'v10-first', 1, 10.00, 5.00, 10.00, 'RETAIL', 10.00)
                """, orderItemId, orderId, firstProductId);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertFalse(columnExists("products", "sort_order"));
        assertEquals("NO", nullableValue("products", "sort_weight"));
        assertEquals("NO", nullableValue("products", "product_no"));
        assertEquals("bigint", dataType("products", "product_no"));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, firstProductId));
        assertEquals(2L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, secondProductId));
        assertEquals(7, jdbcTemplate.queryForObject(
                "SELECT sort_weight FROM products WHERE id = ?", Integer.class, firstProductId));
        assertEquals(-2, jdbcTemplate.queryForObject(
                "SELECT sort_weight FROM products WHERE id = ?", Integer.class, secondProductId));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM order_items WHERE id = ?", Long.class, orderItemId));

        UUID sequenceProductId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id)
                VALUES (?, 'v10-sequence-product', 10.00, 5.00, ?)
                """, sequenceProductId, categoryId);
        assertEquals(3L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, sequenceProductId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, product_no)
                VALUES (?, 'v11-duplicate-number', 10.00, 5.00, ?, 1)
                """, UUID.randomUUID(), categoryId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE products SET product_no = 9999 WHERE id = ?", firstProductId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE order_items SET product_no = 9999 WHERE id = ?", orderItemId));
        assertFalse(columnExists("products", "product_code"));
        assertFalse(columnExists("order_items", "product_code"));
        assertFalse(sequenceExists("product_code_sequence"));
    }

    @Test
    void v11ConvertsPaddedV10CodesAndKeepsProductAndOrderSnapshotNumbersAligned() {
        flyway("10").migrate();
        UUID categoryId = UUID.randomUUID();
        UUID firstProductId = UUID.randomUUID();
        UUID product138Id = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name)
                VALUES (?, 'v11-category')
                """, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, product_code)
                VALUES (?, 'v11-first', 10.00, 5.00, ?, 'P000001')
                """, firstProductId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, product_code)
                VALUES (?, 'v11-138', 10.00, 5.00, ?, 'P000138')
                """, product138Id, categoryId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, orderId);
        jdbcTemplate.update("""
                INSERT INTO order_items(id, order_id, product_id, product_code, product_title, quantity,
                                        unit_price, cost_price_snapshot, retail_price_snapshot, pricing_source, subtotal)
                VALUES (?, ?, ?, (SELECT product_code FROM products WHERE id = ?), 'v11-138', 1,
                        10.00, 5.00, 10.00, 'RETAIL', 10.00)
                """, itemId, orderId, product138Id, product138Id);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, firstProductId));
        assertEquals(138L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, product138Id));
        assertEquals(138L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM order_items WHERE id = ?", Long.class, itemId));
        assertEquals("bigint", dataType("products", "product_no"));
        assertEquals("bigint", dataType("order_items", "product_no"));
        assertTrue(checkConstraintExists("products_product_no_positive"));
        assertTrue(checkConstraintExists("order_items_product_no_positive"));
        assertTrue(indexExists("products_product_no_key"));
        assertEquals(139L, jdbcTemplate.queryForObject(
                "SELECT nextval('product_no_sequence')", Long.class));
        assertFalse(columnExists("products", "product_code"));
        assertFalse(columnExists("order_items", "product_code"));
        assertFalse(sequenceExists("product_code_sequence"));
        assertFalse(functionExists("prevent_product_code_update"));
        assertTrue(functionExists("prevent_product_no_update"));

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, product_no)
                VALUES (?, 'v11-duplicate', 10.00, 5.00, ?, 1)
                """, UUID.randomUUID(), categoryId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, product_no)
                VALUES (?, 'v11-invalid', 10.00, 5.00, ?, 0)
                """, UUID.randomUUID(), categoryId));
    }

    @Test
    void finalMigrationRestoresOrderNumbersAndKeepsGuestLookupCredentialsRetired() {
        flyway("11").migrate();
        UUID firstOrderId = UUID.randomUUID();
        UUID secondOrderId = UUID.randomUUID();
        LocalDateTime firstCreatedAt = LocalDateTime.of(2026, 2, 1, 0, 0);
        LocalDateTime secondCreatedAt = firstCreatedAt.plusMinutes(1);

        jdbcTemplate.update("""
                INSERT INTO orders(id, created_at, updated_at, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, ?, ?, 10.00, 10.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, secondOrderId, secondCreatedAt, secondCreatedAt);
        jdbcTemplate.update("""
                INSERT INTO orders(id, created_at, updated_at, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, ?, ?, 20.00, 20.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, firstOrderId, firstCreatedAt, firstCreatedAt);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertFalse(columnExists("orders", "email"));
        assertFalse(indexExists("idx_orders_email_status"));
        String retiredLookupHash = String.join("_", "lookup", "token", "hash");
        String retiredGuestCredential = String.join("_", "guest", "lookup", "token");
        assertTrue(columnExists("orders", "order_no"));
        assertEquals(1000000001L, jdbcTemplate.queryForObject(
                "SELECT order_no FROM orders WHERE id = ?", Long.class, firstOrderId));
        assertEquals(1000000002L, jdbcTemplate.queryForObject(
                "SELECT order_no FROM orders WHERE id = ?", Long.class, secondOrderId));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM order_no_registry", Integer.class));
        assertFalse(columnExists("orders", retiredLookupHash));
        assertFalse(columnExists("orders", retiredGuestCredential));
        assertTrue(checkConstraintExists("orders_order_no_positive"));
        assertTrue(indexExists("orders_order_no_key"));
        assertTrue(indexExists("idx_card_keys_order"));
        assertFalse(sequenceExists("order_no_sequence"));
        assertTrue(functionExists("prevent_order_no_update"));
        assertEquals(1, jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_trigger
                WHERE tgname = ?
                """, Integer.class, "trg_orders_order_no_immutable"));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE orders SET order_no = 9999999999 WHERE id = ?", firstOrderId));
        assertEquals(1000000001L, jdbcTemplate.queryForObject(
                "SELECT order_no FROM orders WHERE id = ?", Long.class, firstOrderId));
        assertNotNull(firstOrderId);
        assertNotNull(secondOrderId);
    }

    @Test
    void orderNumberBackfillUsesOrderIdAsTheDeterministicCreatedAtTieBreaker() {
        flyway("11").migrate();
        UUID lowerId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID higherId = UUID.fromString("00000000-0000-0000-0000-000000000002");
        LocalDateTime createdAt = LocalDateTime.of(2026, 2, 1, 0, 0);

        // Insert in the opposite order so the id tie-breaker, rather than
        // insertion order, is what determines the business number.
        jdbcTemplate.update("""
                INSERT INTO orders(id, created_at, updated_at, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, ?, ?, 10.00, 10.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, higherId, createdAt, createdAt);
        jdbcTemplate.update("""
                INSERT INTO orders(id, created_at, updated_at, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, ?, ?, 20.00, 20.00, 'PENDING', 'NORMAL', 'legacy-channel')
                """, lowerId, createdAt, createdAt);

        migrateLatest();

        assertEquals(1000000001L, jdbcTemplate.queryForObject(
                "SELECT order_no FROM orders WHERE id = ?", Long.class, lowerId));
        assertEquals(1000000002L, jdbcTemplate.queryForObject(
                "SELECT order_no FROM orders WHERE id = ?", Long.class, higherId));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM order_no_registry", Integer.class));
    }

    @Test
    void v3DoesNotConvertLegacyPointsIntoBalance() {
        flyway("2").migrate();
        UUID legacyUserId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, points)
                VALUES (?, ?, ?, 'test-hash', 'USER', 73)
                """, legacyUserId, "legacy-points-user", "legacy-points@example.com");

        migrateLatest();

        BigDecimal balance = jdbcTemplate.queryForObject(
                "SELECT balance FROM users WHERE id = ?", BigDecimal.class, legacyUserId);
        assertNotNull(balance);
        assertEquals(0, balance.compareTo(BigDecimal.ZERO));
        assertEquals(10000L, jdbcTemplate.queryForObject(
                "SELECT user_no FROM users WHERE id = ?", Long.class, legacyUserId));
        assertEquals(10001L, jdbcTemplate.queryForObject(
                "SELECT next_user_no FROM user_number_sequences WHERE id = 1", Long.class));
    }

    @Test
    void v5FailsFastBeforeCreatingUsernameIndexWhenExistingNamesConflictIgnoringCase() {
        flyway("4").migrate();
        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no)
                VALUES (?, 'Tom123', 'tom-one@example.com', 'test-hash', 'USER', 10000)
                """, UUID.randomUUID());
        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no)
                VALUES (?, 'tom123', 'tom-two@example.com', 'test-hash', 'USER', 10001)
                """, UUID.randomUUID());

        assertThrows(FlywayException.class, () -> migrateLatest());
        assertFalse(indexExists("uq_users_username_ci"));
        assertFalse(columnExists("users", "phone"));
        assertEquals("Tom123", jdbcTemplate.queryForObject(
                "SELECT username FROM users WHERE email = 'tom-one@example.com'", String.class));
        assertEquals("tom123", jdbcTemplate.queryForObject(
                "SELECT username FROM users WHERE email = 'tom-two@example.com'", String.class));
    }

    @Test
    void forwardContactMigrationRemovesRetiredRows() {
        flyway("1").migrate();
        for (String retiredKey : List.of("github_url", "contact_telegram", "contact_telegram_group")) {
            jdbcTemplate.update("""
                    INSERT INTO site_configs(config_key, config_value, config_group)
                    VALUES (?, 'legacy-value', 'basic')
                    """, retiredKey);
        }

        migrateLatest();

        for (String retiredKey : List.of("github_url", "contact_telegram", "contact_telegram_group")) {
            assertEquals(0, configCount(retiredKey), "retired config row must be removed: " + retiredKey);
        }
        assertEquals(0, configCount("contact_items"));
    }

    @Test
    void v6RemovesCartSchemaAndOrderTypeBeforeV7RecreatesIt() {
        flyway("5").migrate();
        UUID orderId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL')
                """, orderId);
        jdbcTemplate.update("""
                INSERT INTO cart_items(id, session_token, product_id, quantity)
                VALUES (?, 'legacy-session', ?, 2)
                """, UUID.randomUUID(), UUID.randomUUID());

        flyway("6").migrate();

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM orders WHERE id = ?", Integer.class, orderId));
        assertFalse(tableExists("cart_items"));
        assertFalse(columnExists("orders", "order_type"));

        flyway("7").migrate();

        assertTrue(columnExists("orders", "order_type"));
        assertEquals("NORMAL", jdbcTemplate.queryForObject(
                "SELECT order_type FROM orders WHERE id = ?", String.class, orderId));
    }

    @Test
    void v7RecreatesOrderTypeWithNormalDefaultForHistoricalRows() {
        flyway("5").migrate();
        UUID normalId = UUID.randomUUID();
        UUID directId = UUID.randomUUID();
        UUID cartId = UUID.randomUUID();
        UUID pickupId = UUID.randomUUID();
        for (String[] order : List.of(
                new String[]{normalId.toString(), "NORMAL"},
                new String[]{directId.toString(), "DIRECT"},
                new String[]{cartId.toString(), "CART"},
                new String[]{pickupId.toString(), "ADMIN_PICKUP"})) {
            jdbcTemplate.update("""
                    INSERT INTO orders(id, total_amount, actual_amount, status, order_type)
                    VALUES (?::uuid, 10.00, 10.00, 'PENDING', ?)
                    """, order[0], order[1]);
        }

        flyway("6").migrate();
        assertFalse(columnExists("orders", "order_type"));

        flyway("7").migrate();

        assertTrue(columnExists("orders", "order_type"));
        assertEquals("NORMAL", jdbcTemplate.queryForObject(
                "SELECT order_type FROM orders WHERE id = ?", String.class, directId));
        assertEquals("NORMAL", jdbcTemplate.queryForObject(
                "SELECT order_type FROM orders WHERE id = ?", String.class, cartId));
        assertEquals("NORMAL", jdbcTemplate.queryForObject(
                "SELECT order_type FROM orders WHERE id = ?", String.class, pickupId));
        assertEquals("character varying", dataType("orders", "order_type"));
        assertEquals(32, jdbcTemplate.queryForObject("""
                SELECT character_maximum_length
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'orders' AND column_name = 'order_type'
                """, Integer.class));
    }

    @Test
    void v8RemovesRetiredPendingOrderLimitConfigsFromAnExistingV7Database() {
        flyway("7").migrate();
        for (String retiredKey : List.of("max_pending_orders_per_ip", "max_pending_orders_per_user")) {
            jdbcTemplate.update("""
                    INSERT INTO site_configs(config_key, config_value, config_group)
                    VALUES (?, '5', 'risk')
                    """, retiredKey);
        }
        jdbcTemplate.update("""
                INSERT INTO site_configs(config_key, config_value, config_group)
                VALUES ('rate_limit_per_second', '25', 'risk')
                """);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        for (String retiredKey : List.of("max_pending_orders_per_ip", "max_pending_orders_per_user")) {
            assertEquals(0, configCount(retiredKey),
                    "retired pending-order config must be removed: " + retiredKey);
        }
        assertEquals("25", configValue("rate_limit_per_second"));
    }


    @Test
    void v61RemovesAccountLockStateAndRetiredConfigWithoutChangingUserData() {
        flyway("60").migrate();
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, balance, user_level_id, user_no,
                                  failed_login_attempts, lock_until)
                VALUES (?, 'lock-cleanup-user', 'lock-cleanup@example.com',
                        'preserved-password-hash', 'USER', 12.34, ?, 123456, 4, '2026-11-22 22:58:00')
                """, userId, defaultUserLevelId());
        jdbcTemplate.update("""
                INSERT INTO site_configs(config_key, config_value, config_group)
                VALUES ('login_attempt_limit', '5', 'risk')
                """);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        assertFalse(columnExists("users", "failed_login_attempts"));
        assertFalse(columnExists("users", "lock_until"));
        assertEquals(0, configCount("login_attempt_limit"));
        assertEquals("preserved-password-hash", jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE id = ?", String.class, userId));
        assertEquals("USER", jdbcTemplate.queryForObject(
                "SELECT role FROM users WHERE id = ?", String.class, userId));
        assertEquals(new java.math.BigDecimal("12.34"), jdbcTemplate.queryForObject(
                "SELECT balance FROM users WHERE id = ?", java.math.BigDecimal.class, userId));
    }

    @Test
    void v10ToV11BackfillsLegacyV8PricesOrderSnapshotsAndProductNumbers() {
        flyway("8").migrate();
        UUID userId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID specId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO users(id, username, email, password_hash, role, user_no)
                VALUES (?, 'legacy-v8-user', 'legacy-v8@example.com', 'test-hash', 'USER', 10000)
                """, userId);
        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name)
                VALUES (?, 'legacy-v8-category')
                """, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, base_price, category_id, customer_input_fields)
                VALUES (?, 'legacy-v8-product', 12.34, ?, '[]'::jsonb)
                """, productId, categoryId);
        jdbcTemplate.update("""
                INSERT INTO product_specs(id, product_id, name, price)
                VALUES (?, ?, 'legacy-v8-spec', 15.67)
                """, specId, productId);
        jdbcTemplate.update("""
                INSERT INTO orders(id, user_id, total_amount, actual_amount, status, order_type, payment_method)
                VALUES (?, ?, 15.67, 15.67, 'PENDING', 'NORMAL', 'legacy-channel')
                """, orderId, userId);
        jdbcTemplate.update("""
                INSERT INTO order_items(id, order_id, product_id, product_title, spec_id, spec_name,
                                        quantity, unit_price, subtotal, customer_inputs)
                VALUES (?, ?, ?, 'legacy-v8-product', ?, 'legacy-v8-spec', 1, 15.67, 15.67, '[]'::jsonb)
                """, itemId, orderId, productId, specId);

        migrateLatest();

        assertEquals("80", flyway().info().current().getVersion().getVersion());
        UUID levelId = defaultUserLevelId();
        assertEquals(levelId, jdbcTemplate.queryForObject(
                "SELECT user_level_id FROM users WHERE id = ?", UUID.class, userId));
        assertEquals(new BigDecimal("12.34"), jdbcTemplate.queryForObject(
                "SELECT retail_price FROM products WHERE id = ?", BigDecimal.class, productId));
        assertEquals(new BigDecimal("12.34"), jdbcTemplate.queryForObject(
                "SELECT cost_price FROM products WHERE id = ?", BigDecimal.class, productId));
        assertEquals(new BigDecimal("15.67"), jdbcTemplate.queryForObject(
                "SELECT retail_price FROM product_specs WHERE id = ?", BigDecimal.class, specId));
        assertEquals(new BigDecimal("15.67"), jdbcTemplate.queryForObject(
                "SELECT cost_price FROM product_specs WHERE id = ?", BigDecimal.class, specId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT user_level_id_snapshot FROM orders WHERE id = ?", UUID.class, orderId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT user_level_name_snapshot FROM orders WHERE id = ?", String.class, orderId));
        assertEquals(new BigDecimal("15.67"), jdbcTemplate.queryForObject(
                "SELECT cost_price_snapshot FROM order_items WHERE id = ?", BigDecimal.class, itemId));
        assertEquals(new BigDecimal("15.67"), jdbcTemplate.queryForObject(
                "SELECT retail_price_snapshot FROM order_items WHERE id = ?", BigDecimal.class, itemId));
        assertEquals("RETAIL", jdbcTemplate.queryForObject(
                "SELECT pricing_source FROM order_items WHERE id = ?", String.class, itemId));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM products WHERE id = ?", Long.class, productId));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT product_no FROM order_items WHERE id = ?", Long.class, itemId));
        assertFalse(columnExists("products", "product_code"));
        assertFalse(columnExists("order_items", "product_code"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT sort_weight FROM products WHERE id = ?", Integer.class, productId));
        assertFalse(tableExists("wholesale_rules"));
        assertFalse(columnExists("products", "base_price"));
        assertFalse(columnExists("products", "wholesale_enabled"));
        assertFalse(columnExists("product_specs", "price"));
        assertFalse(columnExists("order_items", "cost_price"));
        assertFalse(columnExists("order_items", "retail_price"));
    }

    @Test
    void v9EnforcesDefaultLevelRoleAndOverrideConstraints() {
        migrateLatest();
        UUID levelId = defaultUserLevelId();
        UUID productId = UUID.randomUUID();
        UUID specProductId = UUID.randomUUID();
        UUID otherProductId = UUID.randomUUID();
        UUID productSpecId = UUID.randomUUID();
        UUID otherProductSpecId = UUID.randomUUID();
        insertCurrentProduct(productId, "override-product");
        insertCurrentSpecProduct(specProductId, "spec-override-product");
        insertCurrentProduct(otherProductId, "other-override-product");
        insertCurrentSpec(productSpecId, specProductId, "override-spec");
        insertCurrentSpec(otherProductSpecId, otherProductId, "other-spec");

        jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, user_level_id, price)
                VALUES (?, ?, 8.00)
                """, productId, levelId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, user_level_id, price)
                VALUES (?, ?, 11.00)
                """, productId, levelId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, user_level_id, price)
                VALUES (?, ?, 7.00)
                """, productId, levelId));

        jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, spec_id, user_level_id, price)
                VALUES (?, ?, ?, 9.00)
                """, specProductId, productSpecId, levelId);
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, spec_id, user_level_id, price)
                VALUES (?, ?, ?, 8.50)
                """, specProductId, productSpecId, levelId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, spec_id, user_level_id, price)
                VALUES (?, ?, ?, 8.50)
                """, specProductId, otherProductSpecId, levelId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, user_level_id, price)
                VALUES (?, ?, 8.50)
                """, specProductId, levelId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO product_level_price_overrides(product_id, spec_id, user_level_id, price)
                VALUES (?, ?, ?, 8.50)
                """, productId, productSpecId, levelId));
    }

    @Test
    void v9EnforcesLevelAndProductMoneyInvariants() {
        migrateLatest();

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, upgrade_rank)
                VALUES ('普通会员', 'RETAIL', NULL, 100)
                """));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, upgrade_rank)
                VALUES ('invalid-markup-null', 'COST_MARKUP', NULL, 101)
                """));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, upgrade_rank)
                VALUES ('invalid-markup-negative', 'COST_MARKUP', -0.0001, 102)
                """));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, upgrade_rank)
                VALUES ('invalid-retail-markup', 'RETAIL', 1.0000, 103)
                """));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update("""
                INSERT INTO user_levels(name, pricing_type, markup_rate, enabled, is_default, upgrade_rank, upgrade_price)
                VALUES ('invalid-disabled-default', 'RETAIL', NULL, false, true, 104, 0)
                """));

        UUID productId = UUID.randomUUID();
        UUID specProductId = UUID.randomUUID();
        UUID specId = UUID.randomUUID();
        insertCurrentProduct(productId, "money-product");
        insertCurrentSpecProduct(specProductId, "money-spec-product");
        insertCurrentSpec(specId, specProductId, "money-spec");

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE products SET cost_price = NULL WHERE id = ?", productId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE products SET cost_price = -0.01 WHERE id = ?", productId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE products SET retail_price = 0 WHERE id = ?", productId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT cost_price FROM products WHERE id = ?", BigDecimal.class, specProductId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE product_specs SET cost_price = -0.01 WHERE id = ?", specId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE product_specs SET retail_price = 0 WHERE id = ?", specId));
    }

    @Test
    void currentJsonColumnsStoreEmptySingleAndMultipleValuesWithoutCompactingOrder() {
        migrateLatest();
        UUID categoryId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO product_categories(id, name)
                VALUES (?, 'baseline-category')
                """, categoryId);
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id, customer_input_fields)
                VALUES (?, 'baseline-product', 10.00, 10.00, ?, ?::jsonb)
                """, productId, categoryId,
                "[{\"id\":\"account\",\"label\":\"账号\"},{\"id\":\"zone\",\"label\":\"区服\"}]");
        jdbcTemplate.update("""
                INSERT INTO orders(id, total_amount, actual_amount, status, order_type, payment_method, payment_channel_code)
                VALUES (?, 10.00, 10.00, 'PENDING', 'NORMAL', 'ONLINE', 'migration-channel')
                """, orderId);
        jdbcTemplate.update("""
                INSERT INTO order_items(id, order_id, product_id, product_no, product_title, quantity, unit_price,
                                        cost_price_snapshot, retail_price_snapshot, pricing_source, subtotal, customer_inputs)
                VALUES (?, ?, ?, (SELECT product_no FROM products WHERE id = ?), 'baseline-product', 1, 10.00,
                        10.00, 10.00, 'RETAIL', 10.00, ?::jsonb)
                """, orderItemId, orderId, productId, productId, "[]");
        jdbcTemplate.update("""
                INSERT INTO card_keys(id, product_id, content_parts, content_fingerprint, status)
                VALUES (?, ?, ?::jsonb, 'single-fingerprint', 'AVAILABLE')
                """, UUID.randomUUID(), productId, "[\"single\"]");
        jdbcTemplate.update("""
                INSERT INTO card_keys(id, product_id, content_parts, content_fingerprint, status)
                VALUES (?, ?, ?::jsonb, 'multi-fingerprint', 'AVAILABLE')
                """, UUID.randomUUID(), productId, "[\"username\",\"password\"]");

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT jsonb_array_length(customer_inputs) FROM order_items WHERE id = ?",
                Integer.class, orderItemId));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT jsonb_array_length(customer_input_fields) FROM products WHERE id = ?",
                Integer.class, productId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT jsonb_array_length(content_parts) FROM card_keys WHERE content_fingerprint = 'single-fingerprint'",
                Integer.class));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT jsonb_array_length(content_parts) FROM card_keys WHERE content_fingerprint = 'multi-fingerprint'",
                Integer.class));
        assertEquals("username", jdbcTemplate.queryForObject(
                "SELECT content_parts->>0 FROM card_keys WHERE content_fingerprint = 'multi-fingerprint'",
                String.class));
        assertEquals("password", jdbcTemplate.queryForObject(
                "SELECT content_parts->>1 FROM card_keys WHERE content_fingerprint = 'multi-fingerprint'",
                String.class));
    }

    @Test
    void productCardFormatMigrationPreservesHistoryAndFlagsConflictingWidths() {
        flyway("42").migrate();
        UUID consistent = UUID.randomUUID();
        UUID batchOnly = UUID.randomUUID();
        UUID mixed = UUID.randomUUID();
        UUID empty = UUID.randomUUID();
        UUID soldCard = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        for (UUID product : List.of(consistent, batchOnly, mixed, empty)) insertCurrentProduct(product, "format-test");

        jdbcTemplate.update("""
                INSERT INTO card_keys(id, product_id, order_id, content_parts, content_fingerprint, status)
                VALUES (?, ?, ?, '["sold-field-1", "sold-field-2"]'::jsonb, 'sold-format', 'SOLD'),
                       (?, ?, NULL, '["invalid-field-1", "invalid-field-2"]'::jsonb, 'invalid-format', 'INVALID'),
                       (?, ?, NULL, '["mixed-single"]'::jsonb, 'mixed-format', 'INVALID')
                """, soldCard, consistent, orderId, UUID.randomUUID(), consistent, UUID.randomUUID(), mixed);
        jdbcTemplate.update("""
                INSERT INTO card_import_batches(product_id, imported_by, total_count, success_count, column_count)
                VALUES (?, ?, 1, 1, 2), (?, ?, 1, 1, 3), (?, ?, 1, 1, 2), (?, ?, 1, 0, 4)
                """, consistent, UUID.randomUUID(), batchOnly, UUID.randomUUID(),
                mixed, UUID.randomUUID(), empty, UUID.randomUUID());
        String before = jdbcTemplate.queryForObject("SELECT content_parts::text FROM card_keys WHERE id = ?", String.class, soldCard);

        migrateLatest();

        assertEquals(2, jdbcTemplate.queryForObject("SELECT card_content_column_count FROM products WHERE id = ?", Integer.class, consistent));
        assertEquals(3, jdbcTemplate.queryForObject("SELECT card_content_column_count FROM products WHERE id = ?", Integer.class, batchOnly));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT card_content_column_count FROM products WHERE id = ?", Integer.class, mixed));
        assertNull(jdbcTemplate.queryForObject("SELECT card_content_column_count FROM products WHERE id = ?", Integer.class, empty));
        assertEquals(before, jdbcTemplate.queryForObject("SELECT content_parts::text FROM card_keys WHERE id = ?", String.class, soldCard));
        assertEquals(orderId, jdbcTemplate.queryForObject("SELECT order_id FROM card_keys WHERE id = ?", UUID.class, soldCard));
        assertEquals("sold-field-1", jdbcTemplate.queryForObject("SELECT content_parts->>0 FROM card_keys WHERE id = ?", String.class, soldCard));
        assertEquals("sold-field-2", jdbcTemplate.queryForObject("SELECT content_parts->>1 FROM card_keys WHERE id = ?", String.class, soldCard));
        assertEquals(3, jdbcTemplate.queryForObject("SELECT count(*) FROM card_keys", Integer.class));
    }

    private UUID defaultUserLevelId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM user_levels WHERE is_default = true", UUID.class);
    }

    private void insertCurrentProduct(UUID productId, String title) {
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, category_id)
                VALUES (?, ?, 10.00, 10.00, ?)
                """, productId, title, UUID.randomUUID());
    }

    private void insertCurrentSpecProduct(UUID productId, String title) {
        jdbcTemplate.update("""
                INSERT INTO products(id, title, retail_price, cost_price, spec_enabled, category_id)
                VALUES (?, ?, 10.00, NULL, true, ?)
                """, productId, title, UUID.randomUUID());
    }

    private void insertCurrentSpec(UUID specId, UUID productId, String name) {
        jdbcTemplate.update("""
                INSERT INTO product_specs(id, product_id, name, retail_price, cost_price)
                VALUES (?, ?, ?, 10.00, 10.00)
                """, specId, productId, name);
    }

    /** Exercise the same guarded, staged cutover as production startup. */
    private void migrateLatest() {
        migrateWithMediaCutover(flyway());
    }

    private void migrateWithMediaCutover(Flyway current) {
        var applied = current.info().current();
        if (applied != null && applied.getVersion().compareTo(MigrationVersion.fromVersion("64")) >= 0) {
            current.migrate();
            return;
        }
        flyway("63").migrate();
        java.nio.file.Path root = null;
        try {
            root = java.nio.file.Files.createTempDirectory("myshop-migration-media-");
            var storage = new com.myshop.service.UploadStorage(root.toString());
            storage.initialize();
            var paths = new com.myshop.service.ManagedMediaReferences(jdbcTemplate, "/api/uploads", "http://localhost:3000");
            var indexer = new com.myshop.service.MediaLegacyIndexer(jdbcTemplate, storage, paths);
            indexer.indexBeforeCutover();
            current.migrate();
            indexer.clearOldDeletedReferences();
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        } finally {
            if (root != null) try (var files = java.nio.file.Files.walk(root)) {
                for (var path : files.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.deleteIfExists(path);
            } catch (java.io.IOException exception) { throw new IllegalStateException(exception); }
        }
    }

    private Flyway flyway() {
        return flyway(null);
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure()
                .dataSource(dataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false);
        if (target != null) configuration.target(MigrationVersion.fromVersion(target));
        return configuration.load();
    }

    private DriverManagerDataSource dataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private boolean tableExists(String table) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name = ?
                """, Integer.class, table);
        return count != null && count == 1;
    }

    private boolean sequenceExists(String sequence) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.sequences
                WHERE sequence_schema = 'public' AND sequence_name = ?
                """, Integer.class, sequence);
        return count != null && count == 1;
    }

    private boolean functionExists(String functionName) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_proc p
                JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'public' AND p.proname = ?
                """, Integer.class, functionName);
        return count != null && count == 1;
    }

    private boolean columnExists(String table, String column) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, Integer.class, table, column);
        return count != null && count == 1;
    }

    private String nullableValue(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String defaultValue(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String dataType(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String numericPrecision(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT numeric_precision::text FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private String numericScale(String table, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT numeric_scale::text FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, String.class, table, column);
    }

    private boolean checkConstraintExists(String constraint) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_constraint c
                WHERE c.conname = ? AND c.contype = 'c'
                """, Integer.class, constraint);
        return count != null && count == 1;
    }

    private boolean foreignKeyExists(String constraint) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_constraint c
                WHERE c.conname = ? AND c.contype = 'f'
                """, Integer.class, constraint);
        return count != null && count == 1;
    }

    private boolean foreignKeyUsesNoAction(String constraint) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_constraint c
                WHERE c.conname = ? AND c.contype = 'f' AND c.confdeltype = 'a'
                """, Integer.class, constraint);
        return count != null && count == 1;
    }

    private boolean indexExists(String index) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = 'public' AND indexname = ?
                """, Integer.class, index);
        return count != null && count == 1;
    }

    private String configValue(String key) {
        return jdbcTemplate.queryForObject(
                "SELECT config_value FROM site_configs WHERE config_key = ?", String.class, key);
    }

    private String paymentChannelConfigValue(UUID channelId, String key) {
        return jdbcTemplate.queryForObject("""
                SELECT jsonb_extract_path_text(config_data::jsonb, ?)
                FROM payment_channels
                WHERE id = ?
                """, String.class, key, channelId);
    }

    private int paymentChannelConfigKeyCount(UUID channelId) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*)
                FROM jsonb_object_keys((SELECT config_data::jsonb
                                        FROM payment_channels
                                        WHERE id = ?))
                """, Integer.class, channelId);
        return count == null ? 0 : count;
    }

    private int configCount(String key) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM site_configs WHERE config_key = ?", Integer.class, key);
        return count == null ? 0 : count;
    }
}
