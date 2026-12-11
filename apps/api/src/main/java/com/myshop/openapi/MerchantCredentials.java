package com.myshop.openapi;

import com.myshop.constant.ErrorCode;
import com.myshop.context.SiteRequestContext;
import com.myshop.exception.BusinessException;
import com.myshop.supplier.SupplierSecretCipher;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;

@Service
public class MerchantCredentials {
    private final JdbcTemplate jdbc;
    private final SupplierSecretCipher cipher;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public MerchantCredentials(
            JdbcTemplate jdbc,
            Clock clock,
            @Value("${OPEN_API_MASTER_KEY:}") String key,
            @Value("${SUPPLIER_MASTER_KEY:}") String fallback) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.cipher = new SupplierSecretCipher(key.isBlank() ? fallback : key);
    }

    public record Merchant(UUID id, String username, BigDecimal balance, boolean splitSpecs) {}

    public record Key(Merchant merchant, String appId, String secret, String whitelist) {
        @Override
        public String toString() {
            return "MerchantKey[redacted]";
        }
    }

    public record Settings(
            String appId, boolean enabled, String ipWhitelist, String secretSuffix) {}

    public record SelfSettings(boolean enabled, String appId, String secretSuffix, boolean splitSpecs) {}

    public record Update(Boolean enabled, String ipWhitelist) {}

    private static final String ELIGIBLE =
            "u.role='USER' AND u.is_deleted=0 AND u.subsite_id IS NULL";
    private static final SelfSettings DISABLED = new SelfSettings(false, null, null, false);

    public Settings settings(UUID id) {
        return findSettings(id).orElseThrow(() -> bad("仅支持主站普通用户"));
    }

    public SelfSettings selfSettings(UUID id) {
        if (SiteRequestContext.getSite() != null) return DISABLED;
        return jdbc.query(
                        """
                        SELECT c.app_id,c.secret_suffix,c.split_specs
                        FROM open_api_credentials c JOIN users u ON u.id=c.user_id
                        WHERE c.user_id=? AND c.enabled AND
                        """ + ELIGIBLE,
                        MerchantCredentials::readSelfSettings, id)
                .stream().findFirst().orElse(DISABLED);
    }

    @Transactional
    public SelfSettings updateCatalog(UUID id, boolean splitSpecs) {
        if (SiteRequestContext.getSite() != null) throw notEnabled();
        return jdbc.query(
                        """
                        UPDATE open_api_credentials c SET split_specs=?
                        FROM users u WHERE c.user_id=? AND c.user_id=u.id AND c.enabled AND
                        """ + ELIGIBLE + " RETURNING c.app_id,c.secret_suffix,c.split_specs",
                        MerchantCredentials::readSelfSettings, splitSpecs, id)
                .stream().findFirst().orElseThrow(MerchantCredentials::notEnabled);
    }

    private static SelfSettings readSelfSettings(ResultSet row, int number) throws SQLException {
        return new SelfSettings(true, row.getString("app_id"), row.getString("secret_suffix"), row.getBoolean("split_specs"));
    }

    private Optional<Settings> findSettings(UUID id) {
        return jdbc
                .query(
                        """
                        SELECT coalesce(c.app_id,u.user_no::text), c.enabled, c.ip_whitelist, c.secret_suffix FROM users u
                        LEFT JOIN open_api_credentials c ON c.user_id=u.id WHERE u.id=? AND
                        """
                                + ELIGIBLE,
                        (r, n) ->
                                new Settings(
                                        r.getString(1),
                                        r.getBoolean(2),
                                        Objects.toString(r.getString(3), ""),
                                        r.getString(4)),
                        id)
                .stream()
                .findFirst();
    }

    @Transactional
    public String rotate(UUID id, boolean reset) {
        if (SiteRequestContext.getSite() != null) throw notEnabled();
        // The same row serializes the administrator's switch and the user's secret changes.
        boolean hasSecret = jdbc.query(
                        """
                        SELECT c.encrypted_secret IS NOT NULL
                        FROM open_api_credentials c JOIN users u ON u.id=c.user_id
                        WHERE c.user_id=? AND c.enabled AND
                        """ + ELIGIBLE + " FOR UPDATE OF c",
                        (row, n) -> row.getBoolean(1), id)
                .stream().findFirst().orElseThrow(MerchantCredentials::notEnabled);
        if (reset != hasSecret) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "密钥状态已变化，请刷新后重试", HttpStatus.CONFLICT);
        }
        byte[] entropy = new byte[16];
        random.nextBytes(entropy);
        String secret = HexFormat.of().formatHex(entropy);
        String encrypted;
        try {
            encrypted = cipher.encrypt(secret);
        } catch (BusinessException ex) {
            throw bad("请配置 OPEN_API_MASTER_KEY 或 SUPPLIER_MASTER_KEY（32 字节 Base64）");
        }
        jdbc.update(
                "UPDATE open_api_credentials SET encrypted_secret=?,secret_suffix=? WHERE user_id=?",
                encrypted,
                secret.substring(28),
                id);
        return secret;
    }

    @Transactional
    public Settings update(UUID id, Update update) {
        Settings current = settings(id);
        if (update.enabled() == null) throw bad("请指定启用状态");
        String whitelist = update.ipWhitelist() == null ? null : normalizeWhitelist(update.ipWhitelist());
        jdbc.update(
                """
                INSERT INTO open_api_credentials AS c(user_id,app_id,enabled,ip_whitelist)
                VALUES (?,?,?,coalesce(?,''))
                ON CONFLICT(user_id) DO UPDATE SET enabled=excluded.enabled,ip_whitelist=coalesce(?,c.ip_whitelist)
                """,
                id, current.appId(), update.enabled(), whitelist, whitelist);
        return settings(id);
    }

    private static String normalizeWhitelist(String value) {
        String whitelist = value.trim();
        if (whitelist.length() > 4096) throw bad("IP 白名单过长");
        var ips = new LinkedHashSet<String>();
        if (!whitelist.isEmpty())
            for (String ip : whitelist.split("[,，\\s]+")) ips.add(literal(ip));
        if (!whitelist.isEmpty() && ips.isEmpty()) throw bad("IP 白名单格式无效");
        return String.join("\n", ips);
    }

    private static String literal(String ip) {
        try {
            return InetAddress.ofLiteral(ip).getHostAddress();
        } catch (RuntimeException ex) {
            throw bad("IP 地址无效");
        }
    }

    public Key active(String appId) {
        return jdbc
                .query(
                        """
                        SELECT u.id,u.username,u.balance,c.app_id,c.encrypted_secret,c.ip_whitelist,c.split_specs
                        FROM open_api_credentials c JOIN users u ON u.id=c.user_id
                        WHERE c.enabled AND c.encrypted_secret IS NOT NULL AND c.app_id=? AND
                        """
                                + ELIGIBLE,
                        (r, n) ->
                                new Key(
                                        new Merchant(
                                                r.getObject(1, UUID.class),
                                                r.getString(2),
                                                r.getBigDecimal(3),
                                                r.getBoolean(7)),
                                        r.getString(4),
                                        cipher.decrypt(r.getString(5)),
                                        r.getString(6)),
                        appId)
                .stream()
                .findFirst()
                .orElseThrow(() -> bad("商户认证失败"));
    }

    public interface SignatureCheck {
        byte[] readVerifiedBody(String secret) throws IOException;
    }

    public record SignedRequest(Merchant merchant, byte[] body) {}

    public SignedRequest authenticate(
            String appId, String timestamp, String ip, SignatureCheck verify) throws IOException {
        if (SiteRequestContext.getSite() != null) throw bad("开放接口仅支持主站");
        if (appId == null
                || !appId.matches("[0-9]{1,19}")
                || timestamp == null
                || !timestamp.matches("[0-9]{10}")
                || Math.abs(clock.instant().getEpochSecond() - Long.parseLong(timestamp)) > 300)
            throw bad("商户认证失败或时间戳已过期");
        Key key = active(appId);
        if (!key.whitelist().isEmpty() && !key.whitelist().lines().anyMatch(literal(ip)::equals))
            throw bad("请求 IP 不在白名单中");
        byte[] body = verify.readVerifiedBody(key.secret());
        jdbc.update(
                """
                UPDATE open_api_credentials SET last_used_at=now() WHERE user_id=?
                AND (last_used_at IS NULL OR last_used_at < now()-interval '1 minute')
                """,
                key.merchant().id());
        return new SignedRequest(key.merchant(), body);
    }

    public static BusinessException bad(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private static BusinessException notEnabled() {
        return new BusinessException(ErrorCode.FORBIDDEN, "开放供货接口未开通", HttpStatus.FORBIDDEN);
    }
}
