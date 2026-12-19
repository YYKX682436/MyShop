package com.myshop.openapi;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.myshop.context.RequestContext;
import com.myshop.service.AfterSaleService;
import com.myshop.service.FulfillmentService;
import com.myshop.service.impl.IntegrationPostgres;
import com.myshop.supplier.*;
import com.myshop.supplier.kayixin.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.StreamSupport;

@EnabledIf("available")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "app.public-site-url=http://localhost",
            "SUPPLIER_MASTER_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "open-api.callback-initial-ms=3600000",
            "OPEN_API_MASTER_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class MerchantApiPostgresTest {
    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path privateFiles;
    static final IntegrationPostgres DB = new IntegrationPostgres();

    static boolean available() {
        return DB.available();
    }

    @DynamicPropertySource
    static void pg(DynamicPropertyRegistry r) {
        r.add("private-upload.path", () -> privateFiles.toString());
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.flyway.enabled", () -> true);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @AfterAll
    static void close() {
        DB.close();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired com.myshop.service.AuthSessionService sessions;
    @Autowired com.myshop.repository.UserRepository users;
    @Autowired Environment environment;
    @Autowired MerchantCredentials credentials;
    @Autowired MerchantCallbackQueue queue;
    @Autowired KayixinProvider client;
    @Autowired KayixinCallbackCodec codec;
    @Autowired AfterSaleService afterSales;
    @Autowired FulfillmentService fulfillment;
    @MockitoSpyBean CallbackDestination destinations;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    SupplierPurchaseWorker upstreamWorker;

    @Autowired SupplierPurchaseTransactions purchases;
    @Autowired SupplierSecretCipher supplierCipher;
    final ObjectMapper json = new ObjectMapper();
    UUID user;
    SupplierModels.Connection connection;
    String origin;
    final String callback = "https://merchant.example/notify";
    HttpServer receiver;

    record Received(com.sun.net.httpserver.Headers headers, byte[] body) {}

    final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    volatile boolean acknowledge = true;

    @BeforeEach
    void setup() throws Exception {
        // All HTTP fixtures share a loopback client, including the concurrent requests.
        jdbc.update("""
                INSERT INTO site_configs(config_key,config_value) VALUES ('rate_limit_per_second','1000')
                ON CONFLICT(config_key) DO UPDATE SET config_value=excluded.config_value
                """);
        origin = "http://localhost:" + environment.getRequiredProperty("local.server.port");
        user = member();
        connection = enable(user);
        receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        URI target = URI.create("http://localhost:" + receiver.getAddress().getPort() + "/notify");
        // Substitute just the resolved destination in this fixture. Signing, HTTP transport and ack
        // are real.
        doReturn(
                        new CallbackDestination.Target(
                                target, new InetAddress[] {InetAddress.getLoopbackAddress()}))
                .when(destinations)
                .resolve(callback);
        receiver.createContext(
                "/notify",
                exchange -> {
                    try (exchange) {
                        received.add(
                                new Received(
                                        exchange.getRequestHeaders(),
                                        exchange.getRequestBody().readAllBytes()));
                        byte[] reply = (acknowledge ? "ok" : "no").getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, reply.length);
                        exchange.getResponseBody().write(reply);
                    }
                });
        receiver.start();
    }

    @AfterEach
    void stop() {
        if (receiver != null) receiver.stop(0);
    }

    UUID member() {
        String name = "open-" + UUID.randomUUID();
        return jdbc.queryForObject(
                """
                INSERT INTO users(username,email,password_hash,role,user_no,user_level_id,balance)
                SELECT ?,?,'test','USER',(select coalesce(max(user_no),9999)+1 from users),id,100
                FROM user_levels WHERE is_default RETURNING id
                """,
                UUID.class,
                name,
                name + "@example.test");
    }

    SupplierModels.Connection enable(UUID id) {
        credentials.update(id, new MerchantCredentials.Update(true, ""));
        String key = credentials.rotate(id, false);
        return new SupplierModels.Connection(origin, credentials.settings(id).appId(), key);
    }

    @Test
    void authenticationAndScopedCredentials() throws Exception {
        assertEquals(32, connection.secret().length());
        assertEquals(connection.secret().substring(28), credentials.settings(user).secretSuffix());
        assertFalse(
                jdbc.queryForObject(
                                "select encrypted_secret from open_api_credentials where user_id=?",
                                String.class,
                                user)
                        .contains(connection.secret()));
        assertEquals(0, client.account(connection).balance().compareTo(new BigDecimal("100")));
        com.myshop.context.SiteRequestContext.set(new com.myshop.entity.Subsite());
        try {
            assertThrows(
                    com.myshop.exception.BusinessException.class,
                    () ->
                            credentials.authenticate(
                                    connection.appId(),
                                    String.valueOf(System.currentTimeMillis() / 1000),
                                    "127.0.0.1",
                                    key -> new byte[0]));
        } finally {
            com.myshop.context.SiteRequestContext.clear();
        }
        for (String path : List.of("user/transfer", "cdkey/create")) {
            JsonNode unsupported = signed(path, "{}");
            assertNotEquals(1000, unsupported.get("code").intValue());
            assertEquals("暂不支持该接口", unsupported.get("msg").asText());
        }
        assertNotNull(
                jdbc.queryForObject(
                        "select last_used_at from open_api_credentials where user_id=?",
                        java.sql.Timestamp.class,
                        user));
        assertThrows(
                SupplierException.class,
                () ->
                        client.account(
                                new SupplierModels.Connection(origin, connection.appId(), "bad")));
        String old = String.valueOf(System.currentTimeMillis() / 1000 - 301);
        var req =
                HttpRequest.newBuilder(URI.create(origin + "/api/v3/user/getAccount"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .header("X-App-Id", connection.appId())
                        .header("X-Version", "3.0")
                        .header("X-Timestamp", old)
                        .header(
                                "X-Signature",
                                KayixinProvider.signature(
                                        connection.appId(),
                                        connection.secret(),
                                        "3.0",
                                        old,
                                        new byte[0]))
                        .build();
        assertNotEquals(
                1000,
                json.readTree(
                                HttpClient.newHttpClient()
                                        .send(req, HttpResponse.BodyHandlers.ofByteArray())
                                        .body())
                        .get("code")
                        .asInt());
        credentials.update(user, new MerchantCredentials.Update(true, "8.8.8.8"));
        assertThrows(SupplierException.class, () -> client.account(connection));
        credentials.update(user, new MerchantCredentials.Update(false, ""));
        assertThrows(SupplierException.class, () -> client.account(connection));
        credentials.update(user, new MerchantCredentials.Update(true, "127.0.0.1\n::1"));
        assertNotNull(client.account(connection));
        credentials.rotate(user, true);
        assertThrows(SupplierException.class, () -> client.account(connection));
    }

    @Test
    void catalogConcurrentBalanceCheckoutAndEncryptedCallback() throws Exception {
        UUID root =
                jdbc.queryForObject(
                        "insert into product_categories(name) values (?) returning id",
                        UUID.class,
                        "root-" + UUID.randomUUID());
        var child =
                jdbc.queryForMap(
                        "insert into product_categories(name,parent_id) values ('open-child',?)"
                                + " returning id,category_no",
                        root);
        long dir = (long) child.get("category_no");
        assertTrue(dir > 0);
        assertThrows(
                org.springframework.dao.DataAccessException.class,
                () ->
                        jdbc.update(
                                "update product_categories set category_no=category_no+10 where"
                                        + " id=?",
                                root));
        assertTrue(
                client.categories(connection).stream()
                        .flatMap(c -> c.children().stream())
                        .anyMatch(c -> c.id().equals("" + dir)));
        var product =
                jdbc.queryForMap(
                        """
                        INSERT INTO products(product_no,title,category_id,retail_price,cost_price,spec_enabled,cover_url)
                        VALUES(nextval('product_no_sequence'),'API 卡',?,10,2,true,'/api/uploads/test.webp') RETURNING id,product_no
                        """,
                        child.get("id"));
        String no = product.get("product_no").toString();
        UUID spec =
                jdbc.queryForObject(
                        "insert into product_specs(product_id,name,retail_price,cost_price) values"
                                + " (?,'年卡',10,2) returning id",
                        UUID.class,
                        product.get("id"));
        jdbc.update(
                """
                INSERT INTO product_level_price_overrides(product_id,spec_id,user_level_id,price)
                SELECT ?,?,id,9 FROM user_levels WHERE is_default
                """,
                product.get("id"),
                spec);
        assertEquals(
                0,
                client.detail(connection, no)
                        .skus()
                        .getFirst()
                        .cost()
                        .compareTo(new BigDecimal("9")));
        jdbc.update(
                "insert into user_secret_prices(user_id,product_id,spec_id,price) values (?,?,?,7)",
                user,
                product.get("id"),
                spec);
        for (int i = 0; i < 2; i++)
            jdbc.update(
                    """
                    INSERT INTO card_keys(product_id,spec_id,content_parts,content_fingerprint,status)
                    VALUES (?,?,jsonb_build_array('卡号'::text,cast(? as text)),?,'AVAILABLE')
                    """,
                    product.get("id"),
                    spec,
                    "pwd" + i,
                    UUID.randomUUID().toString());
        var page = client.list(connection, no, "" + dir, 1);
        assertEquals(1, page.reportedCount());
        assertEquals(0, page.items().getFirst().cost().compareTo(new BigDecimal("7")));
        JsonNode filtered =
                signed(
                        "goods/getList",
                        json.writeValueAsString(
                                Map.of(
                                        "page",
                                        1,
                                        "skuType",
                                        "1",
                                        "goodsType",
                                        "1",
                                        "showDirId",
                                        "1",
                                        "keyWord",
                                        no)));
        var listing = filtered.get("data").get("items").get(0);
        assertTrue(listing.get("dirIds").toString().contains(Long.toString(dir)));
        assertEquals("http://localhost/api/uploads/test.webp", listing.get("imgUrl").asText());
        assertEquals(
                0,
                signed(
                                "goods/getList",
                                json.writeValueAsString(Map.of("goodsType", "3", "keyWord", no)))
                        .get("data")
                        .get("allCount")
                        .intValue());
        var sku = client.detail(connection, no).skus().getFirst();
        assertEquals(2, sku.stock());
        assertEquals(spec.toString(), sku.id());
        String outer = "open-" + UUID.randomUUID();
        var request =
                new SupplierModels.PurchaseRequest(
                        no, 2, callback, outer, new BigDecimal("14"), sku.id(), List.of());
        assertThrows(
                SupplierException.class,
                () ->
                        client.createPurchase(
                                connection,
                                new SupplierModels.PurchaseRequest(
                                        no,
                                        2,
                                        callback,
                                        outer,
                                        new BigDecimal("7"),
                                        sku.id(),
                                        List.of())));
        assertEquals(0, client.account(connection).balance().compareTo(new BigDecimal("100")));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<SupplierModels.CreatedPurchase>>();
            for (int i = 0; i < 5; i++)
                futures.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return client.createPurchase(connection, request);
                                }));
            gate.countDown();
            var first = futures.getFirst().get(15, TimeUnit.SECONDS);
            assertEquals(2, first.cards().size());
            for (var f : futures) assertEquals(first, f.get(15, TimeUnit.SECONDS));
        }
        var detail = client.purchaseDetail(connection, outer);
        assertEquals(3, detail.status());
        assertEquals(2, detail.cards().size());
        assertEquals(0, client.account(connection).balance().compareTo(new BigDecimal("86")));
        assertEquals(
                1,
                jdbc.queryForObject(
                        "select count(*) from balance_transactions where user_id=?",
                        Integer.class,
                        user));
        assertEquals(
                detail.orderNumber(),
                signed(
                                "order/getDetail",
                                json.writeValueAsString(
                                        Map.of("orderNumber", detail.orderNumber())))
                        .get("data")
                        .get("orderNumber")
                        .textValue());
        assertThrows(
                SupplierException.class,
                () ->
                        client.createPurchase(
                                connection,
                                new SupplierModels.PurchaseRequest(
                                        no,
                                        1,
                                        callback,
                                        outer,
                                        new BigDecimal("14"),
                                        sku.id(),
                                        List.of())));
        var other = enable(member());
        assertThrows(SupplierException.class, () -> client.purchaseDetail(other, outer));
        assertThrows(
                SupplierException.class,
                () -> client.cardDetail(other, detail.cards().getFirst().id()));
        assertEquals(
                0, client.cardDetail(connection, detail.cards().getFirst().id()).cancelRequest());
        assertThrows(SupplierException.class, () -> client.requestRefund(connection, outer));
        assertThrows(
                SupplierException.class,
                () -> client.voidCard(connection, detail.cards().getFirst().id()));
        acknowledge = false;
        assertTrue(queue.deliverNext());
        takeVerified();
        assertFalse(queue.deliverNext());
        jdbc.update("update open_api_callback_events set due_at=now() where state='PENDING'");
        acknowledge = true;
        assertTrue(queue.deliverNext());
        JsonNode event = takeVerified();
        assertEquals(3, event.get("status").asInt());
        assertEquals(
                detail.cards(),
                codec.decryptCards(event.get("cards").textValue(), connection.secret()));
        assertFalse(queue.deliverNext());
    }

    @Test
    void merchantCanPublishThreeOrderableSingleSpecAliasesWithoutBreakingCanonicalIds()
            throws Exception {
        String name = "split-" + UUID.randomUUID().toString().replaceAll("[0-9]", "a");
        var category = jdbc.queryForMap(
                "INSERT INTO product_categories(name) VALUES (?) RETURNING id,category_no", name);
        String directory = category.get("category_no").toString();
        var product = jdbc.queryForMap(
                """
                INSERT INTO products(title,category_id,retail_price,cost_price,spec_enabled,cover_url)
                VALUES (?,?,30,2,true,'/api/uploads/test.webp') RETURNING id,product_no
                """, name, category.get("id"));
        UUID productId = (UUID) product.get("id");
        String productNo = product.get("product_no").toString();
        var week = catalogSpec(productId, "周卡", "10.00", 1, true);
        var month = catalogSpec(productId, "月卡", "20.00", 2, true);
        var year = catalogSpec(productId, "年卡", "30.00", 3, true);
        var hidden = catalogSpec(productId, "隐藏卡", "50.00", 0, false);
        jdbc.update(
                "INSERT INTO user_secret_prices(user_id,product_id,spec_id,price) VALUES (?,?,?,17.50)",
                user, productId, month.id());
        jdbc.update(
                """
                INSERT INTO product_level_price_overrides(product_id,spec_id,user_level_id,price)
                SELECT ?,?,id,28 FROM user_levels WHERE is_default
                """, productId, year.id());

        String token = sessions.create(users.findById(user).orElseThrow()).value();
        var http = HttpClient.newHttpClient();
        String settings = "/api/user/open-api?expected_user_id=" + user;
        String preference = "/api/user/open-api/catalog";
        String enabled = json.writeValueAsString(Map.of("expected_user_id", user, "split_specs", true));
        assertFalse(browserData(browserApi(http, settings, token, "GET", null)).get("split_specs").asBoolean());
        var original = client.list(connection, name, directory, 1);
        assertEquals(1, original.reportedCount());
        assertEquals(1, original.reportedPages());
        assertEquals(productNo, original.items().getFirst().id());
        assertEquals(1, original.items().getFirst().skuType());
        var canonicalDetail = client.detail(connection, productNo);
        assertEquals(Set.of(week.id().toString(), month.id().toString(), year.id().toString()),
                new HashSet<>(canonicalDetail.skus().stream().map(SupplierModels.Sku::id).toList()));

        assertEquals(401, browserApi(http, preference, null, "PUT", enabled).statusCode());
        UUID other = member();
        String otherToken = sessions.create(users.findById(other).orElseThrow()).value();
        assertEquals(409, browserApi(http, preference, otherToken, "PUT", enabled).statusCode());
        String unauthorized = json.writeValueAsString(Map.of("expected_user_id", other, "split_specs", true));
        assertEquals(403, browserApi(http, preference, otherToken, "PUT", unauthorized).statusCode());
        var otherConnection = enable(other);

        var saved = browserData(browserApi(http, preference, token, "PUT", enabled));
        assertTrue(saved.path("split_specs").asBoolean());
        assertFalse(saved.has("app_secret"));
        assertTrue(browserData(browserApi(http, settings, token, "GET", null)).path("split_specs").asBoolean());
        var aliases = client.list(connection, productNo, directory, 1);
        assertEquals(3, aliases.reportedCount());
        assertEquals(1, aliases.reportedPages());
        var aliasIds = Set.of(week.alias(), month.alias(), year.alias());
        assertFalse(aliasIds.contains(productNo));
        assertEquals(aliasIds,
                new HashSet<>(aliases.items().stream().map(SupplierModels.Summary::id).toList()));
        var otherListing = client.list(otherConnection, name, directory, 1);
        assertEquals(1, otherListing.reportedCount());
        assertEquals(productNo, otherListing.items().getFirst().id());
        assertEquals(1, otherListing.items().getFirst().skuType());
        assertEquals(canonicalDetail, client.detail(connection, productNo));
        assertEquals(List.of(month.alias()), client.list(connection, "月卡", directory, 1)
                .items().stream().map(SupplierModels.Summary::id).toList());
        assertEquals(List.of(month.alias()), client.list(connection, month.alias(), directory, 1)
                .items().stream().map(SupplierModels.Summary::id).toList());
        assertTrue(client.list(connection, hidden.alias(), directory, 1).items().isEmpty());
        assertThrows(SupplierException.class, () -> client.detail(connection, hidden.alias()));

        assertSingleSpecAlias(aliases, week, "10.00");
        assertSingleSpecAlias(aliases, month, "17.50");
        assertSingleSpecAlias(aliases, year, "28.00");
        var filtered = signed("goods/getList", json.writeValueAsString(
                Map.of("dirId", directory, "goodsType", 1, "skuType", 0, "showDirId", 1))).path("data");
        assertEquals(3, filtered.path("allCount").asInt());
        assertTrue(filtered.path("items").get(0).path("dirIds").toString().contains(directory));
        var filteredOut = signed("goods/getList", json.writeValueAsString(
                Map.of("dirId", directory, "skuType", 1))).path("data");
        assertEquals(0, filteredOut.path("allCount").asInt());

        String outer = "split-order-" + UUID.randomUUID();
        assertThrows(SupplierException.class, () -> client.createPurchase(connection,
                new SupplierModels.PurchaseRequest(month.alias(), 1, "", outer, new BigDecimal("17.50"),
                        week.id().toString(), List.of())));
        var request = new SupplierModels.PurchaseRequest(
                month.alias(), 1, "", outer, new BigDecimal("17.50"), "", List.of());
        var purchase = client.createPurchase(connection, request);
        assertEquals(purchase, client.createPurchase(connection, new SupplierModels.PurchaseRequest(
                productNo, 1, "", outer, new BigDecimal("17.50"), month.id().toString(), List.of())));
        assertEquals(1, purchase.cards().size());
        assertTrue(purchase.cards().getFirst().number().startsWith("月卡-"));
        assertEquals(month.id(), jdbc.queryForObject(
                """
                SELECT i.spec_id FROM order_items i JOIN open_api_orders o ON o.order_id=i.order_id
                WHERE o.user_id=? AND o.outer_number=?
                """, UUID.class, user, outer));
        assertEquals(0, client.purchaseDetail(connection, outer).money().compareTo(new BigDecimal("17.50")));
        assertEquals(0, client.account(connection).balance().compareTo(new BigDecimal("82.50")));
        assertEquals(1, client.detail(connection, month.alias()).skus().getFirst().stock());
        var canonicalPurchase = client.createPurchase(connection, new SupplierModels.PurchaseRequest(
                productNo, 1, "", outer + "-canonical", new BigDecimal("10.00"), week.id().toString(), List.of()));
        assertTrue(canonicalPurchase.cards().getFirst().number().startsWith("周卡-"));

        jdbc.update(
                """
                INSERT INTO products(title,category_id,retail_price,cost_price)
                SELECT ? || '-' || i,?,1,1 FROM generate_series(1,48) AS fixture(i)
                """, name, category.get("id"));
        var first = client.list(connection, name, directory, 1);
        var second = client.list(connection, name, directory, 2);
        assertEquals(51, first.reportedCount());
        assertEquals(2, first.reportedPages());
        assertEquals(50, first.items().size());
        assertEquals(1, second.items().size());
        var distinct = new HashSet<>(first.items().stream().map(SupplierModels.Summary::id).toList());
        assertTrue(distinct.add(second.items().getFirst().id()));
        assertTrue(distinct.containsAll(aliasIds));

        String disabled = json.writeValueAsString(Map.of("expected_user_id", user, "split_specs", false));
        assertFalse(browserData(browserApi(http, preference, token, "PUT", disabled)).path("split_specs").asBoolean());
        var restored = client.list(connection, name, directory, 1);
        assertEquals(49, restored.reportedCount());
        assertTrue(restored.items().stream().anyMatch(item -> item.id().equals(productNo) && item.skuType() == 1));
        assertTrue(restored.items().stream().noneMatch(item -> aliasIds.contains(item.id())));
        assertEquals(0, client.detail(connection, month.alias()).skuType());
        assertEquals(purchase, client.createPurchase(connection, request));
        assertEquals(3, client.detail(connection, productNo).skus().size());
        var aliasAfterDisable = client.createPurchase(connection, new SupplierModels.PurchaseRequest(
                month.alias(), 1, "", outer + "-legacy-alias", new BigDecimal("17.50"), "", List.of()));
        assertTrue(aliasAfterDisable.cards().getFirst().number().startsWith("月卡-"));
        browserData(browserApi(http, preference, token, "PUT", enabled));
        var soldOut = client.list(connection, month.alias(), directory, 1).items().getFirst();
        assertEquals(month.alias(), soldOut.id());
        assertEquals(1, soldOut.status());
        assertEquals(0, client.detail(connection, month.alias()).skus().getFirst().stock());
        assertThrows(SupplierException.class, () -> client.createPurchase(connection,
                new SupplierModels.PurchaseRequest(
                        month.alias(), 1, "", outer + "-no-stock", new BigDecimal("17.50"), "", List.of())));
    }

    private record CatalogSpec(UUID id, String alias, String title, int stock) {}

    private CatalogSpec catalogSpec(UUID productId, String title, String price, int stock, boolean visible) {
        var row = jdbc.queryForMap(
                """
                INSERT INTO product_specs(product_id,name,retail_price,cost_price,is_visible)
                VALUES (?,?,?,2,?) RETURNING id,open_api_goods_no
                """, productId, title, new BigDecimal(price), visible);
        UUID id = (UUID) row.get("id");
        for (int i = 0; i < stock; i++) {
            jdbc.update(
                    """
                    INSERT INTO card_keys(product_id,spec_id,content_parts,content_fingerprint,status)
                    VALUES (?,?,jsonb_build_array(cast(? as text),'test-pin'),?,'AVAILABLE')
                    """, productId, id, title + "-" + i, UUID.randomUUID().toString());
        }
        return new CatalogSpec(id, row.get("open_api_goods_no").toString(), title, stock);
    }

    private void assertSingleSpecAlias(SupplierModels.Page page, CatalogSpec spec, String price) {
        var summary = page.items().stream().filter(item -> item.id().equals(spec.alias())).findFirst().orElseThrow();
        var expected = new BigDecimal(price);
        assertEquals(0, summary.skuType());
        assertEquals(0, summary.cost().compareTo(expected));
        assertTrue(summary.name().contains(spec.title()));
        var detail = client.detail(connection, spec.alias());
        assertEquals(0, detail.skuType());
        assertEquals(1, detail.skus().size());
        var sku = detail.skus().getFirst();
        assertEquals("", sku.id());
        assertEquals(spec.stock(), sku.stock());
        assertEquals(0, sku.cost().compareTo(expected));
        assertEquals("http://localhost/api/uploads/test.webp", detail.snapshot().path("imgUrl").asText());
    }

    @Test
    void legacyGetPublishesCompleteCatalogWithVariantPricingAndKeepsV3Paging() throws Exception {
        String name = "legacy-catalog-" + UUID.randomUUID();
        var root = jdbc.queryForMap(
                "INSERT INTO product_categories(name) VALUES (?) RETURNING id,category_no", name);
        String categoryName = name + "-child";
        var category = jdbc.queryForMap(
                """
                INSERT INTO product_categories(name,parent_id) VALUES (?,?)
                RETURNING id,category_no
                """, categoryName, root.get("id"));
        String categoryNo = category.get("category_no").toString();
        var product = jdbc.queryForMap(
                """
                INSERT INTO products(title,category_id,retail_price,cost_price,spec_enabled,cover_url,customer_input_fields)
                VALUES (?,?,20,2,true,'/api/uploads/test.webp','[{"id":"account","label":"充值账户"}]')
                RETURNING id,product_no
                """, name, category.get("id"));
        UUID productId = (UUID) product.get("id");
        String productNo = product.get("product_no").toString();
        var selected = catalogSpec(productId, "月卡", "20.00", 2, true);
        var hidden = catalogSpec(productId, "隐藏款", "50.00", 0, false);
        jdbc.update(
                """
                INSERT INTO product_specs(product_id,name,retail_price,cost_price)
                SELECT ?, '可见款-' || n, 30, 2 FROM generate_series(1,52) AS fixture(n)
                """, productId);
        jdbc.update(
                "INSERT INTO user_secret_prices(user_id,product_id,spec_id,price) VALUES (?,?,?,17.50)",
                user, productId, selected.id());

        String categoryPath = "/api/client/goods/v2/category";
        String listPath = "/api/client/goods/v2/goods/list";
        String detailPath = "/api/client/goods/v2/goods?goodsSN=" + selected.alias();
        JsonNode categories = legacyResult(legacyGet(categoryPath));
        assertTrue(categories.path("data").isArray());
        assertEquals(categories.path("data").size(), categories.path("total").asInt());
        var child = legacyRow(categories.path("data"), "categoryId", categoryNo);
        assertTrue(child.path("categoryId").isIntegralNumber());
        assertEquals(categoryName, child.path("categoryName").asText());
        assertEquals(root.get("category_no").toString(), child.path("parentCategoryId").asText());
        assertTrue(child.path("categoryThumb").isTextual());

        assertFalse(credentials.selfSettings(user).splitSpecs());
        JsonNode listing = legacyResult(legacyGet(listPath));
        assertEquals(listing.path("data").size(), listing.path("total").asInt());
        var offered = StreamSupport.stream(listing.path("data").spliterator(), false)
                .filter(row -> categoryNo.equals(row.path("categoryId").asText())).toList();
        assertEquals(53, offered.size());
        assertEquals(53, offered.stream().map(row -> row.path("goodsSN").asLong()).distinct().count());
        assertFalse(offered.stream().anyMatch(row -> Set.of(productNo, hidden.alias()).contains(row.path("goodsSN").asText())));
        var row = legacyRow(listing.path("data"), "goodsSN", selected.alias());
        assertTrue(row.path("goodsSN").isIntegralNumber());
        assertEquals(name + " - 月卡", row.path("goodsName").asText());
        assertEquals("http://localhost/api/uploads/test.webp", row.path("goodsThumb").asText());
        assertEquals(categoryName, row.path("categoryName").asText());

        JsonNode detail = legacyResult(legacyGet(detailPath));
        assertEquals(selected.alias(), detail.path("goodsSN").asText());
        assertEquals(selected.alias(), detail.path("goodsId").asText());
        assertEquals(row.path("goodsName"), detail.path("goodsName"));
        assertEquals(2, detail.path("goodsType").asInt());
        assertEquals(2, detail.path("goodsStock").asInt());
        assertEquals(1, detail.path("preUnitNum").asInt());
        assertTrue(detail.path("goodsPrice").isTextual());
        assertEquals(0, new BigDecimal("17.50").compareTo(new BigDecimal(detail.path("goodsPrice").asText())));
        assertTrue(detail.path("ParamsTemplate").isTextual());
        assertTrue(json.readTree(detail.path("ParamsTemplate").asText()).isArray());
        assertEquals(400, legacyGet("/api/client/goods/v2/goods?goodsSN=" + hidden.alias()).path("code").asInt());

        var standard = client.list(connection, name, categoryNo, 1);
        assertEquals(1, standard.reportedCount());
        assertEquals(productNo, standard.items().getFirst().id());
        credentials.updateCatalog(user, true);
        assertEquals(listing, legacyResult(legacyGet(listPath)));
        var first = client.list(connection, name, categoryNo, 1);
        var second = client.list(connection, name, categoryNo, 2);
        assertEquals(53, first.reportedCount());
        assertEquals(2, first.reportedPages());
        assertEquals(50, first.items().size());
        assertEquals(3, second.items().size());
        assertEquals(0, client.detail(connection, selected.alias()).skuType());

        var other = enable(member());
        assertEquals(productNo, client.list(other, name, categoryNo, 1).items().getFirst().id());
    }

    @Test
    void legacyGetAuthenticatesExactEncodedTargetAndSharesMerchantRestrictions() throws Exception {
        String path = "/api/client/account/v2/profile";
        String target = path + "?probe=%61%2B&next=2";
        long now = Clock.systemUTC().instant().getEpochSecond();
        JsonNode profile = legacyResult(legacyGet(target, target, now, connection.secret()));
        assertTrue(profile.path("uid").isIntegralNumber());
        assertEquals(connection.appId(), profile.path("uid").asText());
        assertEquals(users.findById(user).orElseThrow().getUsername(), profile.path("username").asText());
        assertTrue(profile.path("balance").isTextual());
        assertEquals(0, new BigDecimal("100").compareTo(new BigDecimal(profile.path("balance").asText())));
        assertLegacyUnauthorized(legacyGet(target, path + "?next=2&probe=%61%2B", now, connection.secret()));
        assertLegacyUnauthorized(legacyGet(target, path + "?probe=a%2B&next=2", now, connection.secret()));
        assertLegacyUnauthorized(legacyGet(target, target, now - 301, connection.secret()));
        assertLegacyUnauthorized(legacyGet(target, target, now, "wrong-secret"));
        var anonymous = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(origin + path)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, anonymous.statusCode());
        assertLegacyUnauthorized(json.readTree(anonymous.body()));
        assertNotNull(client.account(connection));

        credentials.update(user, new MerchantCredentials.Update(false, ""));
        assertLegacyUnauthorized(legacyGet(path));
        assertThrows(SupplierException.class, () -> client.account(connection));
        credentials.update(user, new MerchantCredentials.Update(true, "8.8.8.8"));
        assertLegacyUnauthorized(legacyGet(path));
        assertThrows(SupplierException.class, () -> client.account(connection));
        credentials.update(user, new MerchantCredentials.Update(true, "127.0.0.1\n::1"));
        legacyResult(legacyGet(path));
        assertNotNull(client.account(connection));
    }

    private static final String LEGACY_ORDER = "/api/client/goods/v2/order";

    private JsonNode legacyPost(String body, long time, String secret) throws Exception {
        var request = legacyRequest(LEGACY_ORDER, LEGACY_ORDER, time, secret)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return json.readTree(response.body());
    }

    @Test
    void legacyStockOrderAndLookupShareOneSale() throws Exception {
        UUID category = jdbc.queryForObject("insert into product_categories(name) values (?) returning id",
                UUID.class, "legacy-" + UUID.randomUUID());
        UUID product = jdbc.queryForObject("""
                insert into products(title,category_id,retail_price,cost_price,spec_enabled)
                values ('抖音',?,20,2,true) returning id
                """, UUID.class, category);
        var year = catalogSpec(product, "年卡", "20", 3, true);
        jdbc.update("insert into user_secret_prices(user_id,product_id,spec_id,price) values (?,?,?,12)",
                user, product, year.id());
        String path = "/api/client/goods/v2/goods?goodsSN=" + year.alias();
        JsonNode before = legacyResult(legacyGet(path));
        assertEquals(3, before.path("goodsStock").asInt());
        assertTrue(before.path("isClose").isBoolean());
        assertFalse(before.path("isClose").asBoolean());
        assertTrue(before.path("paramsTemplate").isArray());

        long time = Clock.systemUTC().instant().getEpochSecond();
        String body = """
                {"goodsSN":"%s","number":"1","buyNotify":-1,"params":[],"outOrderSN":"shop-001"}
                """.formatted(year.alias());
        String key = connection.secret();
        assertLegacyUnauthorized(legacyPost(body, time, "invalid"));
        assertLegacyUnauthorized(legacyPost(body, time - 400, key));
        assertEquals(400, legacyPost("", time, key).path("code").asInt());
        assertEquals(400, legacyPost("{}", time, key).path("code").asInt());
        assertEquals(400, legacyPost(body.replace("shop-001", "price-limit").replace("[]", "[],\"safePrice\":11"),
                time, key).path("code").asInt());
        assertEquals(400, legacyPost(body.replace("\"1\"", "\"0\""),
                time, key).path("code").asInt());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> legacyPost(body, time, key));
            var second = pool.submit(() -> legacyPost(body, time, key));
            var sale = legacyResult(first.get());
            assertEquals(sale, legacyResult(second.get()));
            assertEquals(4, sale.path("orderState").asInt());
            assertTrue(sale.path("cardNumber").asText().matches("年卡-[01] test-pin"));
            assertEquals(sale, legacyResult(legacyPost(body, time + 1, key)));
            String lookup = LEGACY_ORDER + "?orderSN=" + sale.path("orderSN").asText();
            assertEquals(sale, legacyResult(legacyGet(lookup)));
            var original = connection;
            try {
                connection = enable(member());
                assertEquals(400, legacyGet(lookup).path("code").asInt());
            } finally {
                connection = original;
            }
        }
        assertEquals(400, legacyPost(body.replace("shop-001", "shop-002"), time, key).path("code").asInt());
        assertEquals(400, legacyPost(body.replace("\"1\"", "\"2\""), time + 2, key).path("code").asInt());
        assertEquals(2, legacyResult(legacyGet(path)).path("goodsStock").asInt());
        assertEquals(0, new BigDecimal("88").compareTo(client.account(connection).balance()));

        String anonymous = """
                {"goodsSN":%s,"number":1,"params":[{"alias":"","value":null}],"buyNotify":-1}
                """.formatted(year.alias());
        var last = legacyResult(legacyPost(anonymous, time + 3, key));
        assertEquals(last, legacyResult(legacyPost(anonymous, time + 3, key)));
        var next = legacyResult(legacyPost(anonymous, time + 4, key));
        assertNotEquals(last.get("orderSN"), next.get("orderSN"));
        assertNotEquals(last.get("cardNumber"), next.get("cardNumber"));
        assertEquals(next, legacyResult(legacyPost(anonymous, time + 4, key)));
        JsonNode after = legacyResult(legacyGet(path));
        assertEquals(0, after.path("goodsStock").asInt());
        assertTrue(after.path("isClose").asBoolean());
        assertEquals(400, legacyPost(body.replace("shop-001", "shop-003"), time + 5, key).path("code").asInt());
        assertEquals(0, new BigDecimal("64").compareTo(client.account(connection).balance()));
        assertEquals(3, jdbc.queryForObject("select count(*) from orders where user_id=?", Integer.class, user));
    }

    @Test
    void legacySignatureDoesNotGrantAccessToOtherPathsOrMethods() throws Exception {
        String order = "/api/client/goods/v2/order";
        String admin = "/api/client/admin";
        String listing = "/api/client/goods/v2/goods/list";
        long now = Clock.systemUTC().instant().getEpochSecond();
        var http = HttpClient.newHttpClient();
        var requests = List.of(
                legacyRequest(order, order, now, connection.secret()).PUT(HttpRequest.BodyPublishers.noBody()),
                legacyRequest(admin, admin, now, connection.secret()).GET(),
                legacyRequest(listing, listing, now, connection.secret()).POST(HttpRequest.BodyPublishers.noBody()));
        for (var request : requests) {
            var reply = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(401, reply.statusCode());
        }
    }

    private JsonNode legacyGet(String target) throws Exception {
        return legacyGet(target, target, Clock.systemUTC().instant().getEpochSecond(), connection.secret());
    }

    private JsonNode legacyGet(String target, String signedTarget, long timestamp, String secret) throws Exception {
        var request = legacyRequest(target, signedTarget, timestamp, secret).GET().build();
        var reply = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, reply.statusCode());
        return json.readTree(reply.body());
    }

    private HttpRequest.Builder legacyRequest(String target, String signedTarget, long timestamp, String secret)
            throws Exception {
        String signed = connection.appId() + secret + signedTarget + timestamp;
        String token = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                .digest(signed.getBytes(StandardCharsets.UTF_8)));
        return HttpRequest.newBuilder(URI.create(origin + target))
                .header("AppId", connection.appId())
                .header("AppTimestamp", Long.toString(timestamp))
                .header("AppToken", token);
    }

    private JsonNode legacyResult(JsonNode reply) {
        assertEquals(100, reply.path("code").asInt(), () -> reply.path("msg").asText());
        assertEquals("ok", reply.path("msg").asText());
        return reply.path("result");
    }

    private JsonNode legacyRow(JsonNode rows, String field, String value) {
        return StreamSupport.stream(rows.spliterator(), false)
                .filter(row -> value.equals(row.path(field).asText())).findFirst().orElseThrow();
    }

    private void assertLegacyUnauthorized(JsonNode reply) {
        assertEquals(403, reply.path("code").asInt());
        assertEquals("", reply.path("result").path("data").textValue());
    }

    @Test
    void manualDeliveryComplaintEvidenceRepliesAndRefundAreDurable() throws Exception {
        UUID category =
                jdbc.queryForObject(
                        "insert into product_categories(name) values (?) returning id",
                        UUID.class,
                        "manual-" + UUID.randomUUID());
        String no =
                jdbc.queryForObject(
                        """
                        INSERT INTO products(product_no,title,category_id,retail_price,cost_price,stock_mode,delivery_type,customer_input_fields)
                        VALUES(nextval('product_no_sequence'),'人工充值',?,15,2,'UNLIMITED','MANUAL','[{"id":"account","label":"账号"}]')
                        RETURNING product_no
                        """,
                        String.class,
                        category);
        var product = client.detail(connection, no);
        assertEquals(3, product.goodsType());
        assertEquals(999999, product.skus().getFirst().stock());
        assertEquals("账号", client.customerFields(product.snapshot()).getFirst().label());
        String outer = "manual-" + UUID.randomUUID();
        assertThrows(
                SupplierException.class,
                () ->
                        client.createPurchase(
                                connection,
                                new SupplierModels.PurchaseRequest(
                                        no, 1, callback, outer, BigDecimal.ZERO, "", List.of())));
        var created =
                client.createPurchase(
                        connection,
                        new SupplierModels.PurchaseRequest(
                                no,
                                1,
                                callback,
                                outer,
                                BigDecimal.ZERO,
                                "",
                                List.of(new SupplierModels.Attachment("账号", "12345"))));
        assertTrue(created.cards().isEmpty());
        assertEquals(1, client.purchaseDetail(connection, outer).status());
        var item =
                jdbc.queryForMap(
                        """
                        SELECT i.id,i.order_id,i.customer_inputs->0->>'value' AS value FROM order_items i
                        JOIN open_api_orders m ON m.order_id=i.order_id WHERE m.user_id=? AND m.outer_number=?
                        """,
                        user,
                        outer);
        assertEquals("12345", item.get("value"));
        UUID order = (UUID) item.get("order_id");
        fulfillment.completeManualItems(
                order,
                List.of(
                        new FulfillmentService.ManualFulfillmentItem(
                                (UUID) item.get("id"), "充值完成")));
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(
                new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "png",
                image);
        var invalid =
                new SupplierModels.ComplaintRequest(
                        created.orderNumber(), "充值问题", "需要人工处理", callback, List.of("AAAA"));
        assertThrows(SupplierException.class, () -> client.createComplaint(connection, invalid));
        var request =
                new SupplierModels.ComplaintRequest(
                        created.orderNumber(),
                        "充值问题",
                        "需要人工处理",
                        callback,
                        List.of(Base64.getEncoder().encodeToString(image.toByteArray())));
        long reqId = client.createComplaint(connection, request).requestId();
        assertEquals(reqId, client.createComplaint(connection, request).requestId());
        UUID afterSale =
                jdbc.queryForObject(
                        "select after_sale_request_id from open_api_complaints where req_id=?",
                        UUID.class,
                        reqId);
        assertEquals(
                1,
                jdbc.queryForObject(
                        "select count(*) from after_sale_attachments where request_id=?",
                        Integer.class,
                        afterSale));
        assertEquals(9, client.requestRefund(connection, outer).status());
        UUID admin =
                jdbc.queryForObject(
                        """
                        INSERT INTO users(username,email,password_hash,role) VALUES (?,?,'test','ADMIN') RETURNING id
                        """,
                        UUID.class,
                        "admin-" + UUID.randomUUID(),
                        UUID.randomUUID() + "@example.test");
        RequestContext.set(new RequestContext.UserInfo(admin, "admin", "ADMIN"));
        try {
            afterSales.replyFromAdminWithContext(
                    order, afterSale, 1, "已受理", List.of(), UUID.randomUUID());
        } finally {
            RequestContext.clear();
        }
        var followup =
                new SupplierModels.ComplaintRequest(
                        created.orderNumber(), null, "补充证据", null, List.of());
        long followupId = client.createComplaint(connection, followup).requestId();
        assertTrue(followupId > reqId);
        assertEquals(followupId, client.createComplaint(connection, followup).requestId());
        RequestContext.set(new RequestContext.UserInfo(admin, "admin", "ADMIN"));
        try {
            afterSales.approve(order, true, false);
        } finally {
            RequestContext.clear();
        }
        assertEquals(5, client.purchaseDetail(connection, outer).status());
        assertEquals(
                0,
                client.purchaseDetail(connection, outer)
                        .refunded()
                        .compareTo(new BigDecimal("15")));
        assertEquals(0, client.account(connection).balance().compareTo(new BigDecimal("100")));
        List<Integer> orderStates = new ArrayList<>(), complaintStates = new ArrayList<>();
        while (queue.deliverNext()) {
            JsonNode event = takeVerified();
            if (!event.has("reqId")) orderStates.add(event.get("status").intValue());
            else {
                assertEquals(
                        complaintStates.size() < 2 ? reqId : followupId,
                        event.get("reqId").longValue());
                if (event.get("status").asInt() == 2)
                    assertEquals("已受理", event.get("replay").asText());
                complaintStates.add(event.get("status").asInt());
            }
        }
        assertEquals(List.of(3, 9, 5), orderStates);
        assertEquals(List.of(1, 2, 1, 3), complaintStates);
    }

    @Test
    void supplierFulfillmentMaintainsCardOwnership() throws Exception {
        UUID category =
                jdbc.queryForObject(
                        "insert into product_categories(name) values (?) returning id",
                        UUID.class,
                        "supplier-" + UUID.randomUUID());
        var product =
                jdbc.queryForMap(
                        """
                        INSERT INTO products(product_no,title,category_id,retail_price,cost_price,stock_mode)
                        VALUES(nextval('product_no_sequence'),'供应商卡券',?,9,2,'SUPPLIER') RETURNING id,product_no
                        """,
                        category);
        UUID account = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO supplier_accounts(id,name,provider_type,base_url,app_id,encrypted_secret)
                VALUES (?,'test','KAYIXIN','https://supplier.invalid','test',?)
                """,
                account,
                supplierCipher.encrypt("0123456789abcdef0123456789abcdef"));
        jdbc.update(
                """
                INSERT INTO supplier_product_mappings(id,account_id,remote_goods_id,product_id,goods_type,sku_type,cost,
                    stock,goods_status,sku_status,multiple,min_quantity,max_quantity,snapshot,last_synced_at,last_attempt_at)
                VALUES (?,?,'1234',?,1,0,1,20,1,1,2,1,4,'{}',now(),now())
                """,
                UUID.randomUUID(),
                account,
                product.get("id"));
        String no = product.get("product_no").toString(), outer = "supply-" + UUID.randomUUID();
        var detail = client.detail(connection, no);
        assertEquals(20, detail.skus().getFirst().stock());
        assertEquals(1, detail.goodsType());
        assertEquals(2, detail.multiple());
        assertEquals(0, detail.skus().getFirst().cost().compareTo(new BigDecimal("4.50")));
        assertEquals(4, detail.maxQuantity());
        String legacyPath = "/api/client/goods/v2/goods?goodsSN=" + no;
        var legacy = legacyResult(legacyGet(legacyPath));
        assertEquals(0, new BigDecimal("9").compareTo(new BigDecimal(legacy.path("goodsPrice").asText())));
        assertEquals(4, legacy.path("goodsStock").asInt());
        assertEquals(1, legacy.path("preUnitNum").asInt());
        assertEquals(4, legacy.path("maxOrderNum").asInt());
        jdbc.update("UPDATE supplier_product_mappings SET max_quantity=12 WHERE account_id=?", account);
        var uncapped = legacyResult(legacyGet(legacyPath));
        assertEquals(10, uncapped.path("goodsStock").asInt());
        assertEquals(12, uncapped.path("maxOrderNum").asInt());
        jdbc.update("UPDATE supplier_product_mappings SET max_quantity=4 WHERE account_id=?", account);
        var created =
                client.createPurchase(
                        connection,
                        new SupplierModels.PurchaseRequest(
                                no, 1, callback, outer, new BigDecimal("9"), "", List.of()));
        assertTrue(created.cards().isEmpty());
        var purchase =
                jdbc.queryForMap(
                        """
                        select p.id,p.outer_number from supplier_purchases p join open_api_orders o on o.order_id=p.order_id
                        where o.user_id=? and o.outer_number=?
                        """,
                        user,
                        outer);
        UUID id = (UUID) purchase.get("id");
        var upstreamCards =
                List.of(
                        new SupplierModels.Card("remote-1", "A", "secret1", 0, 1),
                        new SupplierModels.Card("remote-2", "B", "secret2", 0, 1));
        purchases.applyDetail(
                id,
                new SupplierModels.PurchaseDetail(
                        "123456",
                        (String) purchase.get("outer_number"),
                        3,
                        1,
                        new BigDecimal("2"),
                        BigDecimal.ZERO,
                        "完成",
                        "",
                        "",
                        "",
                        upstreamCards),
                java.time.LocalDateTime.now());
        var result = client.purchaseDetail(connection, outer);
        assertEquals(3, result.status());
        assertEquals(2, result.cards().size());
        var card = result.cards().getFirst();
        assertFalse(card.id().startsWith("remote-"));
        assertEquals(0, client.cardDetail(connection, card.id()).cancelRequest());
        assertTrue(queue.deliverNext());
        assertEquals(
                result.cards(),
                codec.decryptCards(takeVerified().get("cards").textValue(), connection.secret()));

        jdbc.update(
                """
                UPDATE supplier_product_mappings SET snapshot=cast(? AS jsonb) WHERE product_id=?
                """,
                """
                {"rechargeTemplates":[{"type":0,"title":"文本","required":1},{"type":1,"title":"图片","required":0},
                {"type":13,"title":"数值","required":1},{"type":14,"title":"选择","required":1,"options":[{"name":"甲","value":"a"}]},
                {"type":15,"title":"多行","required":0},{"type":16,"title":"联动","required":1,
                "options":[{"name":"区域","value":"region","children":[{"name":"城市","value":"city"}]}]}]}
                """,
                product.get("id"));
        var exported = client.customerFields(client.detail(connection, no).snapshot());
        assertEquals(
                List.of("TEXT", "IMAGE", "NUMBER", "SELECT", "MULTILINE", "CASCADE"),
                exported.stream().map(f -> f.type().name()).toList());
        assertEquals("city", exported.getLast().options().getFirst().children().getFirst().value());
    }

    @Test
    void unpaidInputsDoNotDebitAndRejectedComplaintTerminatesRetries() throws Exception {
        UUID category =
                jdbc.queryForObject(
                        "insert into product_categories(name) values (?) returning id",
                        UUID.class,
                        "reject-" + UUID.randomUUID());
        String no =
                jdbc.queryForObject(
                        """
                        INSERT INTO products(product_no,title,category_id,retail_price,cost_price,stock_mode,delivery_type)
                        VALUES(nextval('product_no_sequence'),'人工',?,60,2,'UNLIMITED','MANUAL') RETURNING product_no
                        """,
                        String.class,
                        category);
        String outer = "reject-" + UUID.randomUUID();
        assertThrows(
                SupplierException.class,
                () ->
                        client.createPurchase(
                                connection,
                                new SupplierModels.PurchaseRequest(
                                        no,
                                        1,
                                        "http://169.254.169.254/callback",
                                        outer,
                                        BigDecimal.ZERO,
                                        "",
                                        List.of())));
        assertThrows(
                SupplierException.class,
                () ->
                        client.createPurchase(
                                connection,
                                new SupplierModels.PurchaseRequest(
                                        no, 2, "", outer, BigDecimal.ZERO, "", List.of())));
        assertEquals(
                0,
                jdbc.queryForObject(
                        "SELECT count(*) FROM orders WHERE user_id=?", Integer.class, user));
        var created =
                client.createPurchase(
                        connection,
                        new SupplierModels.PurchaseRequest(
                                no, 1, "", outer, BigDecimal.ZERO, "", List.of()));
        client.createComplaint(
                connection,
                new SupplierModels.ComplaintRequest(
                        created.orderNumber(), "申请处理", "请核实订单", callback, List.of()));
        assertEquals(8, client.purchaseDetail(connection, outer).status());
        UUID order =
                jdbc.queryForObject(
                        "select order_id from open_api_orders where user_id=? and outer_number=?",
                        UUID.class,
                        user,
                        outer);
        UUID admin =
                jdbc.queryForObject(
                        "insert into users(username,email,password_hash,role) values"
                                + " (?,?,'test','ADMIN') returning id",
                        UUID.class,
                        "admin-" + UUID.randomUUID(),
                        UUID.randomUUID() + "@example.test");
        RequestContext.set(new RequestContext.UserInfo(admin, "admin", "ADMIN"));
        try {
            afterSales.reject(order, "已核实");
        } finally {
            RequestContext.clear();
        }
        assertThrows(
                SupplierException.class,
                () ->
                        client.createComplaint(
                                connection,
                                new SupplierModels.ComplaintRequest(
                                        created.orderNumber(),
                                        "再次申诉",
                                        "另一条申诉",
                                        callback,
                                        List.of())));
        assertEquals(1, client.purchaseDetail(connection, outer).status());
        assertTrue(queue.deliverNext());
        assertEquals(1, takeVerified().get("status").asInt());
        acknowledge = false;
        for (int i = 0; i < 8; i++) {
            jdbc.update(
                    "update open_api_callback_events set due_at=now() where order_id=? and"
                            + " state='PENDING'",
                    order);
            assertTrue(queue.deliverNext());
            var notice = takeVerified();
            assertEquals(4, notice.get("status").asInt());
            assertEquals("已核实", notice.get("replay").asText());
        }
        assertFalse(queue.deliverNext());
        assertEquals(
                8,
                jdbc.queryForObject(
                        "select attempts from open_api_callback_events where order_id=? and"
                                + " state='FAILED'",
                        Integer.class,
                        order));
    }

    @Test
    void administratorCanGrantAndRevokeButOnlyTheMerchantCanIssueASecret() throws Exception {
        UUID admin =
                jdbc.queryForObject(
                        "insert into users(username,email,password_hash,role) values"
                                + " (?,?,'test','ADMIN') returning id",
                        UUID.class,
                        "admin-" + UUID.randomUUID(),
                        UUID.randomUUID() + "@example.test");
        UUID buyer = member();
        String adminPath = "/api/admin/users/" + buyer + "/open-api";
        String ownPath = "/api/user/open-api?expected_user_id=" + buyer;
        String secretPath = "/api/user/open-api/secret";
        var http = HttpClient.newHttpClient();
        String buyerToken = sessions.create(users.findById(buyer).orElseThrow()).value();
        String adminToken = sessions.create(users.findById(admin).orElseThrow()).value();
        String otherToken = sessions.create(users.findById(user).orElseThrow()).value();
        String generate = json.writeValueAsString(Map.of("reset", false, "expected_user_id", buyer));
        String reset = json.writeValueAsString(Map.of("reset", true, "expected_user_id", buyer));

        assertEquals(401, browserApi(http, ownPath, null, "GET", null).statusCode());
        assertEquals(403, browserApi(http, adminPath, buyerToken, "PUT", "{\"enabled\":true}").statusCode());
        assertFalse(browserData(browserApi(http, ownPath, buyerToken, "GET", null)).path("enabled").asBoolean());
        assertEquals(403, browserApi(http, secretPath, buyerToken, "POST", generate).statusCode());
        String adminGenerate = json.writeValueAsString(Map.of("reset", false, "expected_user_id", admin));
        assertEquals(403, browserApi(http, secretPath, adminToken, "POST", adminGenerate).statusCode());

        JsonNode granted = browserData(browserApi(http, adminPath, adminToken, "PUT", "{\"enabled\":true}"));
        assertTrue(granted.path("enabled").asBoolean());
        assertFalse(granted.hasNonNull("secret_suffix"));
        assertFalse(granted.has("app_secret"));
        assertEquals(404, browserApi(http, adminPath + "/secret", adminToken, "POST", generate).statusCode());
        String appId = granted.path("app_id").asText();
        assertThrows(SupplierException.class, () -> client.account(
                new SupplierModels.Connection(origin, appId, connection.secret())));
        assertEquals(400, browserApi(http, "/api/user/open-api", buyerToken, "GET", null).statusCode());
        assertEquals(400, browserApi(http, secretPath, buyerToken, "POST", "{\"reset\":false}").statusCode());
        assertEquals(409, browserApi(http, ownPath, otherToken, "GET", null).statusCode());
        String wrongViewer = json.writeValueAsString(Map.of("reset", false, "expected_user_id", user));
        assertEquals(409, browserApi(http, secretPath, buyerToken, "POST", wrongViewer).statusCode());
        assertFalse(browserData(browserApi(http, ownPath, buyerToken, "GET", null)).hasNonNull("secret_suffix"));
        assertEquals(409, browserApi(http, secretPath, buyerToken, "POST", reset).statusCode());
        assertEquals(
                403,
                http.send(
                        HttpRequest.newBuilder(URI.create(origin + secretPath))
                                .header("Cookie", "myshop_access_token=" + buyerToken + "; myshop_csrf=test-csrf")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(generate))
                                .build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());

        // A second click from another tab must never silently reset the newly generated key.
        var one = http.sendAsync(browserRequest(secretPath, buyerToken, "POST", generate), HttpResponse.BodyHandlers.ofString());
        var two = http.sendAsync(browserRequest(secretPath, buyerToken, "POST", generate), HttpResponse.BodyHandlers.ofString());
        var responses = List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
        assertEquals(List.of(200, 409), responses.stream().map(r -> r.statusCode()).sorted().toList());
        var generated = responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
        assertTrue(generated.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String oldKey = browserData(generated).path("app_secret").asText();
        assertTrue(oldKey.matches("[0-9a-f]{32}"));
        var oldConnection = new SupplierModels.Connection(origin, appId, oldKey);
        assertNotNull(client.account(oldConnection));
        assertEquals(appId, browserData(browserApi(http, ownPath + "&user_id=" + user, buyerToken, "GET", null))
                .path("app_id").asText());
        var own = browserApi(http, ownPath, buyerToken, "GET", null);
        assertTrue(own.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertFalse(own.body().contains(oldKey));
        assertEquals(oldKey.substring(28), browserData(own).path("secret_suffix").asText());
        assertFalse(browserData(own).has("app_secret"));
        assertFalse(browserApi(http, adminPath, adminToken, "GET", null).body().contains(oldKey));

        // Configure a whitelist via the existing compatibility field, then mutate only the switch.
        String whitelist = credentials.update(buyer, new MerchantCredentials.Update(true, "127.0.0.1\n::1"))
                .ipWhitelist();
        var rotated = browserApi(http, secretPath, buyerToken, "POST", reset);
        assertTrue(rotated.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String key = browserData(rotated).path("app_secret").asText();
        assertTrue(key.matches("[0-9a-f]{32}"));
        assertNotEquals(oldKey, key);
        assertThrows(SupplierException.class, () -> client.account(oldConnection));
        var newConnection = new SupplierModels.Connection(origin, appId, key);
        assertNotNull(client.account(newConnection));
        browserData(browserApi(http, adminPath, adminToken, "PUT", "{\"enabled\":false}"));
        assertEquals(403, browserApi(http, secretPath, buyerToken, "POST", reset).statusCode());
        assertFalse(browserData(browserApi(http, ownPath, buyerToken, "GET", null)).path("enabled").asBoolean());
        assertThrows(SupplierException.class, () -> client.account(newConnection));
        var enabledAgain = browserData(browserApi(http, adminPath, adminToken, "PUT", "{\"enabled\":true}"));
        assertEquals(whitelist, enabledAgain.path("ip_whitelist").asText());
        assertEquals(key.substring(28), enabledAgain.path("secret_suffix").asText());
        assertNotNull(client.account(newConnection));
    }

    @Test
    void subsiteRequestContextCannotIssueOrSeeCredentials() {
        com.myshop.context.SiteRequestContext.set(new com.myshop.entity.Subsite());
        try {
            var settings = credentials.selfSettings(user);
            assertFalse(settings.enabled());
            assertFalse(settings.splitSpecs());
            assertNull(settings.appId());
            assertNull(settings.secretSuffix());
            var denied = assertThrows(com.myshop.exception.BusinessException.class,
                    () -> credentials.rotate(user, true));
            assertEquals(403, denied.getHttpStatus().value());
            var catalogDenied = assertThrows(com.myshop.exception.BusinessException.class,
                    () -> credentials.updateCatalog(user, true));
            assertEquals(403, catalogDenied.getHttpStatus().value());
        } finally {
            com.myshop.context.SiteRequestContext.clear();
        }
    }

    private HttpRequest browserRequest(String path, String token, String method, String body) {
        var builder = HttpRequest.newBuilder(URI.create(origin + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Cookie", "myshop_access_token=" + token + "; myshop_csrf=test-csrf")
                    .header("X-CSRF-Token", "test-csrf");
        }
        if (body != null) builder.header("Content-Type", "application/json");
        return builder.build();
    }

    private HttpResponse<String> browserApi(HttpClient http, String path, String token, String method, String body)
            throws Exception {
        return http.send(browserRequest(path, token, method, body), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode browserData(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode());
        var envelope = json.readTree(response.body());
        assertEquals(0, envelope.path("code").intValue());
        return envelope.path("data");
    }

    private JsonNode signed(String path, String jsonBody) throws Exception {
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        String time = String.valueOf(System.currentTimeMillis() / 1000);
        var req =
                HttpRequest.newBuilder(URI.create(origin + "/api/v3/" + path))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .header("Content-Type", "application/json")
                        .header("X-App-Id", connection.appId())
                        .header("X-Version", "3.0")
                        .header("X-Timestamp", time)
                        .header(
                                "X-Signature",
                                KayixinProvider.signature(
                                        connection.appId(),
                                        connection.secret(),
                                        "3.0",
                                        time,
                                        bytes))
                        .build();
        return json.readTree(
                HttpClient.newHttpClient()
                        .send(req, HttpResponse.BodyHandlers.ofByteArray())
                        .body());
    }

    private JsonNode takeVerified() throws Exception {
        Received r = received.poll(3, TimeUnit.SECONDS);
        assertNotNull(r);
        codec.verify(
                connection,
                r.headers().getFirst("X-App-Id"),
                r.headers().getFirst("X-Version"),
                r.headers().getFirst("X-Timestamp"),
                r.headers().getFirst("X-Signature"),
                r.body(),
                Clock.systemUTC());
        return json.readTree(r.body());
    }
}
