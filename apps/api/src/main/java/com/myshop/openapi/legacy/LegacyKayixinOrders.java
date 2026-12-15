package com.myshop.openapi.legacy;

import static com.myshop.openapi.MerchantCredentials.bad;

import com.fasterxml.jackson.databind.JsonNode;
import com.myshop.openapi.MerchantOrders;
import com.myshop.openapi.kayixin.KayixinCatalog;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class LegacyKayixinOrders {
    // Without a shop reference, a re-signed retry cannot be distinguished from a new sale.
    private static final long DUPLICATE_WINDOW_SECONDS = 600;
    private final MerchantOrders orders;
    private final KayixinCatalog catalog;
    private final JdbcTemplate jdbc;

    @Transactional
    public MerchantOrders.Detail create(UUID merchant, String timestamp, JsonNode body, String ip) {
        if (body == null || !body.isObject()) throw bad("下单参数格式无效");
        long goods = positive(body, "goodsSN");
        long number = positive(body, "number");
        if (number > Integer.MAX_VALUE) throw bad("购买数量无效");
        var inputs = new TreeMap<String, String>();
        if (body.hasNonNull("params")) {
            var params = body.get("params");
            if ((!params.isArray() && !(params.isObject() && params.isEmpty())) || params.size() > 40) throw bad("params 格式无效");
            for (var param : params) {
                if (!param.isObject()) throw bad("params 格式无效");
                if (param.path("value").isContainerNode()) throw bad("充值字段格式无效");
                String alias = param.path("alias").asText("");
                String value = param.path("value").asText("");
                if (value.isBlank()) continue;
                if (alias.isBlank() || inputs.put(alias, value) != null) throw bad("充值字段无效或重复");
            }
        }
        BigDecimal limit = BigDecimal.ZERO;
        if (body.hasNonNull("safePrice")) {
            String price = body.get("safePrice").asText();
            if (!price.matches("[0-9]{1,18}([.][0-9]{1,8})?")) throw bad("safePrice 格式无效");
            limit = new BigDecimal(price).stripTrailingZeros();
        }
        String reference = reference(body);
        String key = orderKey(merchant, timestamp, reference, goods, number, inputs);
        var purchase = catalog.normalizePurchase(new MerchantOrders.Purchase(
                goods, null, (int) number, limit, key, null, inputs));
        return orders.detail(merchant, orders.create(merchant, purchase, ip));
    }

    // V2 signs the path and second, not the JSON. Bind that signed request to one purchase.
    // Reuse the original checkout key when the shop re-signs an existing merchant reference.
    private String orderKey(UUID merchant, String timestamp, String reference, long goods,
                            long number, TreeMap<String, String> inputs) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "kyx2/" + merchant);
        String prefix = "kyx2:" + timestamp + ":";
        String suffix = reference == null
                ? "n" + MerchantOrders.fingerprint(List.of(goods, number, inputs))
                : "r" + MerchantOrders.fingerprint(reference);
        long time = Long.parseLong(timestamp);
        var previous = jdbc.queryForList("""
                SELECT outer_number FROM open_api_orders WHERE user_id=? AND
                (outer_number LIKE ? OR (outer_number LIKE ? AND
                  (? OR split_part(outer_number, ':', 2) BETWEEN ? AND ?)))
                """, String.class, merchant, prefix + "%", "kyx2:%:" + suffix, reference != null,
                Long.toString(time - DUPLICATE_WINDOW_SECONDS),
                Long.toString(time + DUPLICATE_WINDOW_SECONDS));
        String key = prefix + suffix;
        for (String saved : previous) {
            if (saved.startsWith(prefix) && !saved.equals(prefix + suffix))
                throw bad("该签名已用于其他订单");
            if (reference == null && !saved.equals(key))
                throw bad("未传外部单号，10 分钟内有相同订单，请先核对原订单");
            key = saved;
        }
        return key;
    }

    private String reference(JsonNode body) {
        String found = null;
        for (String field : List.of("outOrderSN", "outerOrderSN", "outOrderNo", "outTradeNo", "outerNumber")) {
            if (!body.hasNonNull(field)) continue;
            var value = body.get(field);
            if (!value.isTextual() && !value.isIntegralNumber()) throw bad("外部单号格式无效");
            String ref = value.asText().strip();
            if (ref.isEmpty()) continue;
            if (ref.length() > 100 || found != null && !found.equals(ref)) throw bad("外部单号无效或冲突");
            found = ref;
        }
        return found;
    }

    private long positive(JsonNode body, String field) {
        String value = body.path(field).asText();
        if (value.matches("[0-9]{1,19}")) {
            try {
                long n = Long.parseLong(value);
                if (n > 0) return n;
            } catch (NumberFormatException e) {
                throw bad(field + " 超出范围");
            }
        }
        throw bad(field + " 格式无效");
    }
}
