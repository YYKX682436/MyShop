package com.myshop.service.impl;

import com.myshop.constant.ErrorCode;
import com.myshop.context.RequestContext;
import com.myshop.exception.BusinessException;
import com.myshop.repository.UserRepository;
import com.myshop.service.AdminAttentionService;
import com.myshop.service.AuthSessionService;
import com.myshop.service.SiteConfigService;
import com.myshop.service.SupportTimelineService;
import com.myshop.service.WithdrawalService;
import com.myshop.service.WithdrawalService.Status;
import com.myshop.service.WithdrawalService.View;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@EnabledIf(value = "postgresAvailable", disabledReason = "Disposable PostgreSQL required")
class WithdrawalPostgresIntegrationTest {
    private static final IntegrationPostgres POSTGRES = new IntegrationPostgres();
    private static final Path ROOT = temporaryDirectory();
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aW3sAAAAASUVORK5CYII=");

    @Autowired WithdrawalService withdrawals;
    @Autowired SupportTimelineService timeline;
    @Autowired AdminAttentionService attention;
    @Autowired SiteConfigService config;
    @Autowired UserRepository users;
    @Autowired AuthSessionService sessions;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired WebApplicationContext webContext;
    @Autowired FilterChainProxy security;
    @Autowired ObjectMapper json;

    static boolean postgresAvailable() { return POSTGRES.available(); }

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("upload.path", () -> ROOT.resolve("public").toString());
        registry.add("private-upload.path", () -> ROOT.resolve("private").toString());
        registry.add("jwt.secret", () -> "withdrawal-integration-secret-with-at-least-sixty-four-characters-2026");
        registry.add("mail.enabled", () -> false);
        registry.add("supplier.sync-initial-delay-ms", () -> "3600000");
    }

    @AfterAll static void cleanup() throws IOException {
        POSTGRES.close();
        try (var files = Files.walk(ROOT)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }

    @AfterEach void clearIdentity() { RequestContext.clear(); }

    @Test void httpRequestsDebitOnceAndProtectQrAcrossRoles() throws Exception {
        UUID buyer = user("USER", "60.00");
        UUID stranger = user("USER", "0.00");
        UUID admin = user("ADMIN", "0.00");
        UUID superAdmin = user("SUPER_ADMIN", "0.00");
        Cookie buyerCookie = credential(buyer);
        MockMvc mvc = mvc();

        mvc.perform(get("/api/user/account/overview").contextPath("/api").cookie(buyerCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.withdrawal_enabled").value(true))
                .andExpect(jsonPath("$.data.withdrawal_min_amount").value(1.0))
                .andExpect(jsonPath("$.data.withdrawal_max_amount").value(5000.0));

        var submitted = mvc.perform(multipart("/api/user/account/withdrawals").file(qr())
                        .param("amount", "13.25").param("payee_name", "收款测试")
                        .contextPath("/api").cookie(buyerCookie, csrf()).header("X-CSRF-Token", "withdraw-test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.qr_storage_key").doesNotExist())
                .andReturn();
        var payload = json.readTree(submitted.getResponse().getContentAsByteArray()).path("data");
        UUID id = UUID.fromString(payload.path("id").asText());
        UUID ledgerId = UUID.fromString(payload.path("withdraw_transaction_id").asText());
        assertLedger(ledgerId, buyer, "WITHDRAWAL", "13.25", "-13.25", "60.00", "46.75");
        assertEquals(new BigDecimal("46.75"), balance(buyer));

        String userPath = "/api/user/account/withdrawals/{id}/qr";
        String adminPath = "/api/admin/withdrawals/{id}/qr";
        mvc.perform(get(userPath, id).contextPath("/api")).andExpect(status().isUnauthorized());
        mvc.perform(get(userPath, id).contextPath("/api").cookie(credential(stranger))).andExpect(status().isNotFound());
        mvc.perform(get(adminPath, id).contextPath("/api").cookie(buyerCookie)).andExpect(status().isForbidden());
        mvc.perform(get(userPath, id).contextPath("/api").cookie(credential(admin))).andExpect(status().isNotFound());
        for (var mapping : List.of(Map.entry(userPath, buyerCookie),
                Map.entry(adminPath, credential(admin)), Map.entry(adminPath, credential(superAdmin)))) {
            mvc.perform(get(mapping.getKey(), id).contextPath("/api").cookie(mapping.getValue()))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("image/png"))
                    .andExpect(content().bytes(PNG))
                    .andExpect(header().string("Cache-Control", containsString("private")))
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        }
        String storageKey = storageKey(id);
        assertTrue(Files.isRegularFile(ROOT.resolve("private").resolve(storageKey)));
        assertFalse(Files.exists(ROOT.resolve("public").resolve(storageKey)));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM media_assets WHERE storage_path=?", Integer.class, storageKey));
        mvc.perform(get("/api/uploads/" + storageKey).contextPath("/api")).andExpect(status().isNotFound());

        mvc.perform(post("/api/user/account/withdrawals/{id}/cancel", id).contextPath("/api")
                        .cookie(credential(stranger), csrf()).header("X-CSRF-Token", "withdraw-test"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/user/account/withdrawals/{id}/cancel", id).contextPath("/api").cookie(buyerCookie))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/withdrawals/{id}/reject", id).contextPath("/api")
                        .cookie(credential(admin), csrf()).header("X-CSRF-Token", "withdraw-test")
                        .contentType("application/json").content("{\"reason\":\"收款码失效\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("REJECTED"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM operation_logs WHERE action='withdrawal.reject' AND target_id=? AND user_id=?
                """, Integer.class, id.toString(), admin));
        assertEquals(new BigDecimal("60.00"), balance(buyer));
    }

    @Test void rejectsInvalidAmountsAccountsAndFilesBeforeDebiting() {
        UUID buyer = user("USER", "12.00");
        login(buyer, "USER");
        assertEquals(ErrorCode.INSUFFICIENT_BALANCE,
                assertThrows(BusinessException.class, () -> submit("13.00")).getCode());
        for (String invalid : List.of("0.99", "5000.01", "1.001", "1.000")) {
            assertThrows(BusinessException.class, () -> submit(invalid));
        }
        for (String invalid : List.of(" ", "人".repeat(51))) {
            assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, invalid, qr(), null));
        }
        assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, "测试",
                new MockMultipartFile("qr", "bad.png", "image/png", new byte[]{1, 2, 3}), null));
        assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, "测试",
                new MockMultipartFile("qr", "bad.svg", "image/svg+xml", new byte[]{1}), null));
        assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, "测试", null, null));
        assertEquals(new BigDecimal("12.00"), balance(buyer));
        assertEquals(0, ledgerCount(buyer));

        UUID disabled = user("USER", "20.00");
        jdbc.update("UPDATE users SET is_deleted=1 WHERE id=?", disabled);
        login(disabled, "USER");
        assertThrows(BusinessException.class, () -> submit("2.00"));
        login(user("ADMIN", "20.00"), "ADMIN");
        assertThrows(BusinessException.class, () -> submit("2.00"));
    }

    @Test void privateQrCanOnlyReuseTheOwnersLatestRequestAndKeepsOldFiles() {
        UUID buyer = user("USER", "40.00");
        UUID stranger = user("USER", "40.00");
        login(buyer, "USER");
        LocalDateTime startedAt = LocalDateTime.now();
        View first = submit("10.00");
        assertTrue(first.createdAt().isAfter(startedAt.minusSeconds(1)));
        assertThrows(BusinessException.class, () -> submit("1.00"));
        View cancelled = withdrawals.cancel(first.id());
        assertEquals(Status.CANCELLED, cancelled.status());
        assertFalse(cancelled.handledAt().isBefore(first.createdAt()));
        assertLedger(cancelled.refundTransactionId(), buyer, "WITHDRAWAL_REFUND", "10.00", "10.00", "30.00", "40.00");
        assertThrows(BusinessException.class, () -> withdrawals.cancel(first.id()));

        login(stranger, "USER");
        assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, "测试", null, first.id()));
        login(buyer, "USER");
        View second = withdrawals.submit(BigDecimal.ONE, "新名字", null, first.id());
        assertEquals(storageKey(first.id()), storageKey(second.id()));
        assertEquals("新名字", second.payeeName());
        withdrawals.cancel(second.id());
        assertThrows(BusinessException.class, () -> withdrawals.submit(BigDecimal.ONE, "测试", null, first.id()));
        View replacement = submit("1.00");
        assertNotEquals(storageKey(first.id()), storageKey(replacement.id()));
        withdrawals.cancel(replacement.id());
        assertEquals(3, withdrawals.listMine(1, 20).getList().size());
    }

    @Test void concurrentSubmissionAndCancelVersusRejectMoveBalanceOnlyOnce() throws Exception {
        UUID buyer = user("USER", "50.00");
        UUID admin = user("ADMIN", "0.00");
        Callable<View> submit = () -> {
            login(buyer, "USER");
            return submit("9.50");
        };
        View request = race(submit, submit);
        assertEquals(1, ledgerCount(buyer));
        assertEquals(new BigDecimal("40.50"), balance(buyer));

        var unique = assertThrows(DuplicateKeyException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            UUID duplicateLedger = jdbc.queryForObject("""
                    INSERT INTO balance_transactions(user_id,type,amount,delta,balance_before,balance_after,operator_id)
                    VALUES (?, 'WITHDRAWAL', 1, -1, 40.50, 39.50, ?) RETURNING id
                    """, UUID.class, buyer, buyer);
            jdbc.update("""
                    INSERT INTO withdrawal_requests(user_id,amount,payee_name,qr_storage_key,qr_content_type,
                        qr_file_size,qr_original_filename,withdraw_transaction_id)
                    VALUES (?,1,'并发','withdrawals/test.png','image/png',1,'test.png',?)
                    """, buyer, duplicateLedger);
        }));
        assertTrue(unique.getMostSpecificCause().getMessage().contains("uq_withdrawal_requests_pending_user"));

        View terminal = race(() -> {
            login(buyer, "USER");
            return withdrawals.cancel(request.id());
        }, () -> {
            login(admin, "ADMIN");
            return withdrawals.reject(request.id(), "并发处理");
        });
        assertTrue(terminal.status() == Status.CANCELLED || terminal.status() == Status.REJECTED);
        assertEquals(2, ledgerCount(buyer));
        assertEquals(new BigDecimal("50.00"), balance(buyer));
        assertLedger(terminal.refundTransactionId(), buyer, "WITHDRAWAL_REFUND", "9.50", "9.50", "40.50", "50.00");
        login(admin, "ADMIN");
        assertThrows(BusinessException.class, () -> withdrawals.reject(request.id(), null));
        assertThrows(BusinessException.class, () -> withdrawals.complete(request.id()));
        assertEquals(2, ledgerCount(buyer));
    }

    @Test void supportSummaryAndTimelineShowTheCorrectNotificationAndRefundLedger() throws Exception {
        UUID buyer = user("USER", "50.00");
        UUID admin = user("ADMIN", "0.00");
        login(buyer, "USER");
        View request = submit("17.50");
        assertActivity(request, "WITHDRAWAL_SUBMITTED", true, false);
        assertEquals(0L, timeline.customerSummary(null).get("unread"));

        login(admin, "ADMIN");
        assertTrue(timeline.list(true, null, null, null, false, false, null, null, 0, 20).stream()
                .anyMatch(row -> request.conversationId().equals(row.get("id"))
                        && "收到提现申请 ¥17.50".equals(row.get("preview"))));
        Map<String, Object> summary = attention.summary();
        long pending = ((Number) summary.get("withdrawals_pending")).longValue();
        assertTrue(pending >= 1);
        long total = ((Number) summary.get("total")).longValue();
        long other = List.of("orders_total", "support_total", "supplier_needs_attention", "low_stock_products")
                .stream().mapToLong(key -> ((Number) summary.get(key)).longValue()).sum();
        assertEquals(other + pending, total);
        assertThrows(BusinessException.class, () -> withdrawals.reject(request.id(), "因".repeat(201)));
        View rejected = withdrawals.reject(request.id(), "账号信息有误");
        assertActivity(request, "WITHDRAWAL_REJECTED", false, true);
        assertEquals(pending - 1, attention.summary().get("withdrawals_pending"));

        login(buyer, "USER");
        assertEquals(1L, timeline.customerSummary(null).get("unread"));
        assertEquals("提现已驳回，款项已退回余额 ¥17.50", timeline.detail(request.conversationId(), false, null).get("preview"));
        var event = (Map<?, ?>) ((List<?>) timeline.activities(request.conversationId(), false, null, null, null, 20)
                .get("items")).getLast();
        assertEquals("WITHDRAWAL_REJECTED", event.get("event_type"));
        assertEquals("账号信息有误", event.get("reject_reason"));
        assertEquals(rejected.refundTransactionId(), event.get("ledger_id"));

        View next = withdrawals.submit(BigDecimal.TEN, "测试账户", null, request.id());
        mvc().perform(post("/api/admin/withdrawals/{id}/complete", next.id()).contextPath("/api")
                        .cookie(credential(admin), csrf()).header("X-CSRF-Token", "withdraw-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("COMPLETED"));
        assertActivity(next, "WITHDRAWAL_COMPLETED", false, true);
        assertEquals(new BigDecimal("40.00"), balance(buyer));
        assertEquals(3, ledgerCount(buyer));
        assertEquals(admin, jdbc.queryForObject("SELECT handled_by FROM withdrawal_requests WHERE id=?", UUID.class, next.id()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT count(*) FROM operation_logs WHERE action='withdrawal.complete' AND target_id=? AND user_id=?
                """, Integer.class, next.id().toString(), admin));
    }

    @Test void rolledBackSubmissionRemovesItsFileBalanceLedgerAndEvent() {
        UUID buyer = user("USER", "20.00");
        login(buyer, "USER");
        var rolledBack = new TransactionTemplate(transactions).execute(transaction -> {
            View request = submit("10.00");
            String key = storageKey(request.id());
            assertTrue(Files.exists(ROOT.resolve("private").resolve(key)));
            transaction.setRollbackOnly();
            return Map.entry(request, key);
        });
        assertNotNull(rolledBack);
        assertFalse(Files.exists(ROOT.resolve("private").resolve(rolledBack.getValue())));
        assertEquals(0, ledgerCount(buyer));
        assertEquals(new BigDecimal("20.00"), balance(buyer));
        assertTrue(withdrawals.listMine(1, 20).getList().isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM support_system_events WHERE user_id=?", Integer.class, buyer));
    }

    @Test void configValidationAndDisabledSwitchDoNotPreventCancellation() {
        UUID buyer = user("USER", "20.00");
        login(buyer, "USER");
        View request = submit("3.00");
        try {
            assertThrows(BusinessException.class, () -> config.updateConfigs(List.of(setting("enabled", "maybe"))));
            assertThrows(BusinessException.class, () -> config.updateConfigs(List.of(setting("min_amount", "0.001"))));
            assertThrows(BusinessException.class, () -> config.updateConfigs(List.of(setting("max_amount", "0.01"))));
            config.updateConfigs(List.of(setting("enabled", "FALSE"), setting("min_amount", "2.00"), setting("max_amount", "6.00")));
            assertEquals(Status.CANCELLED, withdrawals.cancel(request.id()).status());
            assertThrows(BusinessException.class, () -> submit("3.00"));
            config.updateConfigs(List.of(setting("enabled", "true")));
            assertThrows(BusinessException.class, () -> submit("1.00"));
            assertThrows(BusinessException.class, () -> submit("7.00"));
            View next = submit("6.00");
            withdrawals.cancel(next.id());
        } finally {
            config.updateConfigs(List.of(setting("enabled", "true"), setting("min_amount", "1.00"), setting("max_amount", "5000.00")));
        }
    }

    private View race(Callable<View> first, Callable<View> second) throws Exception {
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> attempt(start, first));
            var b = executor.submit(() -> attempt(start, second));
            View resultA = a.get(10, TimeUnit.SECONDS);
            View resultB = b.get(10, TimeUnit.SECONDS);
            assertTrue((resultA == null) != (resultB == null));
            return resultA != null ? resultA : resultB;
        }
    }

    private View attempt(CyclicBarrier start, Callable<View> operation) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try { return operation.call(); }
        catch (BusinessException rejected) {
            assertEquals(ErrorCode.BAD_REQUEST, rejected.getCode());
            return null;
        } finally { RequestContext.clear(); }
    }

    private void assertActivity(View request, String event, boolean notifyAdmin, boolean notifyCustomer) {
        assertEquals(Map.of("notify_admin", notifyAdmin, "notify_customer", notifyCustomer), jdbc.queryForMap("""
                SELECT a.notify_admin,a.notify_customer FROM support_activity a
                JOIN support_system_events e ON a.source_type='SYSTEM_RESULT' AND a.source_id=e.id
                WHERE e.source_type='WITHDRAWAL' AND e.withdrawal_id=? AND e.event_type=?
                """, request.id(), event));
    }

    private void assertLedger(UUID id, UUID user, String type, String amount, String delta, String before, String after) {
        assertEquals(Map.of("user_id", user, "type", type, "amount", new BigDecimal(amount),
                        "delta", new BigDecimal(delta), "balance_before", new BigDecimal(before), "balance_after", new BigDecimal(after)),
                jdbc.queryForMap("SELECT user_id,type,amount,delta,balance_before,balance_after FROM balance_transactions WHERE id=?", id));
    }

    private static Map<String, String> setting(String name, String value) {
        return Map.of("config_key", "withdrawal_" + name, "config_value", value);
    }

    private int ledgerCount(UUID buyer) {
        return jdbc.queryForObject("SELECT count(*) FROM balance_transactions WHERE user_id=?", Integer.class, buyer);
    }

    private BigDecimal balance(UUID buyer) {
        return jdbc.queryForObject("SELECT balance FROM users WHERE id=?", BigDecimal.class, buyer);
    }

    private String storageKey(UUID id) {
        return jdbc.queryForObject("SELECT qr_storage_key FROM withdrawal_requests WHERE id=?", String.class, id);
    }

    private UUID user(String role, String balance) {
        UUID id = UUID.randomUUID();
        Long userNo = role.equals("USER") ? jdbc.queryForObject("""
                UPDATE user_number_sequences SET next_user_no=next_user_no+1 WHERE id=1 RETURNING next_user_no-1
                """, Long.class) : null;
        jdbc.update("""
                INSERT INTO users(id,username,email,password_hash,role,balance,user_no,user_level_id)
                VALUES (?, ?, ?, 'test', ?, ?, ?,
                    CASE WHEN ?='USER' THEN (SELECT id FROM user_levels WHERE is_default LIMIT 1) ELSE NULL END)
                """, id, "withdraw-" + id, id + "@example.test", role, new BigDecimal(balance), userNo, role);
        return id;
    }

    private void login(UUID id, String role) {
        RequestContext.set(new RequestContext.UserInfo(id, "withdrawal-test", role));
    }

    private MockMvc mvc() { return MockMvcBuilders.webAppContextSetup(webContext).addFilters(security).build(); }

    private Cookie credential(UUID id) {
        return new Cookie("myshop_access_token", sessions.create(users.findById(id).orElseThrow()).value());
    }

    private Cookie csrf() { return new Cookie("myshop_csrf", "withdraw-test"); }

    private View submit(String amount) { return withdrawals.submit(new BigDecimal(amount), "测试账户", qr(), null); }

    private static MockMultipartFile qr() { return new MockMultipartFile("qr", "code.png", "image/png", PNG); }

    private static Path temporaryDirectory() {
        try { return Files.createTempDirectory("myshop-withdrawal-integration-"); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
    }
}
