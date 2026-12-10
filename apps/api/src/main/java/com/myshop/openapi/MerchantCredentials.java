package com.myshop.openapi;

import com.myshop.constant.ErrorCode;
import com.myshop.context.SiteRequestContext;
import com.myshop.exception.BusinessException;
import com.myshop.supplier.SupplierSecretCipher;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.security.SecureRandom;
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

    public record Merchant(UUID id, String username, BigDecimal balance) {}

    public record Key(Merchant merchant, String appId, String secret, String whitelist) {
        @Override
        public String toString() {
            return "MerchantKey[redacted]";
        }
    }

    public record Settings(
            String appId, boolean enabled, String ipWhitelist, String secretSuffix) {}

    public record Update(boolean enabled, String ipWhitelist) {}

    private static final String ELIGIBLE =
            "u.role='USER' AND u.is_deleted=0 AND u.subsite_id IS NULL";

    public Settings settings(UUID id) {
        return jdbc
                .query(
                        """
                        SELECT u.user_no, c.enabled, c.ip_whitelist, c.secret_suffix FROM users u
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
                .findFirst()
                .orElseThrow(() -> bad("仅支持主站普通用户"));
    }

    @Transactional
    public String rotate(UUID id) {
        Settings s = settings(id);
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
                """
                INSERT INTO open_api_credentials(user_id,app_id,encrypted_secret,secret_suffix) VALUES (?,?,?,?)
                ON CONFLICT(user_id) DO UPDATE SET encrypted_secret=excluded.encrypted_secret, secret_suffix=excluded.secret_suffix
                """,
                id,
                s.appId(),
                encrypted,
                secret.substring(28));
        return secret;
    }

    @Transactional
    public Settings update(UUID id, Update update) {
        settings(id);
        String whitelist = Objects.toString(update.ipWhitelist(), "").trim();
        if (whitelist.length() > 4096) throw bad("IP 白名单过长");
        var ips = new LinkedHashSet<String>();
        if (!whitelist.isEmpty())
            for (String ip : whitelist.split("[,，\\s]+")) ips.add(literal(ip));
        if (!whitelist.isEmpty() && ips.isEmpty()) throw bad("IP 白名单格式无效");
        if (jdbc.update(
                        "UPDATE open_api_credentials SET enabled=?,ip_whitelist=? WHERE user_id=?",
                        update.enabled(),
                        String.join("\n", ips),
                        id)
                != 1) throw bad("请先生成 appSecret");
        return settings(id);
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
                        SELECT u.id,u.username,u.balance,c.app_id,c.encrypted_secret,c.ip_whitelist
                        FROM open_api_credentials c JOIN users u ON u.id=c.user_id
                        WHERE c.enabled AND c.app_id=? AND
                        """
                                + ELIGIBLE,
                        (r, n) ->
                                new Key(
                                        new Merchant(
                                                r.getObject(1, UUID.class),
                                                r.getString(2),
                                                r.getBigDecimal(3)),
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
}
