package com.myshop.openapi;

import static com.myshop.openapi.MerchantCredentials.bad;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myshop.model.CustomerInputField;
import com.myshop.service.OrderService;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.*;

@Service
@RequiredArgsConstructor
public class MerchantOrders {
    private final OrderService checkout;
    private final com.myshop.service.FulfillmentService fulfillment;
    private final CallbackDestination destinations;
    private final JdbcTemplate jdbc;

    public record Purchase(
            long productNo,
            UUID specId,
            int quantity,
            BigDecimal safePrice,
            String outerNumber,
            String notifyUrl,
            SortedMap<String, String> inputs) {
        public List<Map<String, String>> customerInputs(List<CustomerInputField> fields) {
            var rest = new HashMap<>(inputs);
            List<Map<String, String>> values = new ArrayList<>();
            for (var field : fields) {
                String value = rest.remove(field.label());
                if (value == null && !Boolean.FALSE.equals(field.required()))
                    throw bad("缺少充值字段：" + field.label());
                values.add(Map.of("id", field.id(), "value", Objects.toString(value, "")));
            }
            if (!rest.isEmpty()) throw bad("充值字段与商品不匹配");
            return values;
        }

        @Override
        public String toString() {
            return "MerchantPurchase[redacted]";
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    public static String fingerprint(Object value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(JSON.writeValueAsBytes(value)));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算请求摘要", e);
        }
    }

    @Transactional
    public UUID create(UUID userId, Purchase purchase, String ip) {
        // Serialize only this merchant reference, including its first insert. Hash collisions
        // merely serialize.
        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                userId + "/" + purchase.outerNumber());
        String hash = fingerprint(purchase);
        var existing =
                jdbc.queryForList(
                        "SELECT order_id,fingerprint FROM open_api_orders WHERE user_id=? AND"
                            + " outer_number=?",
                        userId,
                        purchase.outerNumber());
        if (!existing.isEmpty()) {
            if (!hash.equals(existing.getFirst().get("fingerprint")))
                throw bad("outerNumber 已用于不同的下单参数");
            return (UUID) existing.getFirst().get("order_id");
        }
        destinations.validate(purchase.notifyUrl());
        UUID orderId = checkout.createMerchantBalanceOrder(purchase, userId, ip);
        jdbc.update(
                """
                INSERT INTO open_api_orders(user_id,outer_number,fingerprint,order_id,order_no,notify_url)
                SELECT user_id,?,?,id,order_no,? FROM orders WHERE id=?
                """,
                purchase.outerNumber(),
                hash,
                purchase.notifyUrl(),
                orderId);
        if (Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT stock_mode='CARD_KEY' FROM order_items WHERE order_id=?",
                        Boolean.class,
                        orderId))) {
            fulfillment.fulfillNewMerchantCards(orderId);
            jdbc.update(
                    """
                    INSERT INTO open_api_local_cards(order_id,card_key_id,content_parts)
                    SELECT order_id,id,content_parts FROM card_keys WHERE order_id=? AND status='SOLD'
                    """,
                    orderId);
        }
        return orderId;
    }

    public UUID locate(UUID user, Long number, String outer) {
        if (number == null && outer == null) throw bad("请提供 orderNumber 或 outerNumber");
        return jdbc
                .query(
                        """
                        SELECT order_id FROM open_api_orders WHERE user_id=? AND
                        (cast(? as bigint) IS NULL OR order_no=?) AND (cast(? as text) IS NULL OR outer_number=?)
                        """,
                        (r, n) -> r.getObject(1, UUID.class),
                        user,
                        number,
                        number,
                        outer,
                        outer)
                .stream()
                .findFirst()
                .orElseThrow(() -> bad("订单不存在"));
    }

    public record Card(String id, String number, String password, int state, String result) {
        @Override
        public String toString() {
            return "MerchantCard[redacted]";
        }
    }

    public Card card(UUID user, UUID id) {
        return jdbc
                .query(
                        "SELECT * FROM open_api_cards WHERE user_id=? AND card_id=?",
                        (r, n) ->
                                new Card(
                                        r.getString("card_id"),
                                        r.getString("card_no"),
                                        r.getString("card_pwd"),
                                        r.getInt("status"),
                                        r.getString("result")),
                        user,
                        id)
                .stream()
                .findFirst()
                .orElseThrow(() -> bad("卡券不存在"));
    }

    public record Detail(
            String orderNumber,
            String outerNumber,
            String state,
            boolean delivered,
            boolean processing,
            int count,
            BigDecimal money,
            String result,
            String startCount,
            String nowCount,
            String endCount,
            List<Card> cards) {}

    public static Detail readSnapshot(String snapshot) {
        try {
            return JSON.readValue(snapshot, Detail.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("订单快照无效", e);
        }
    }

    public Detail detail(UUID user, UUID orderId) {
        return jdbc
                .query(
                        """
                        SELECT (to_jsonb(d)-'order_id'-'user_id')::text FROM open_api_order_details d
                        WHERE d.user_id=? AND d.order_id=?
                        """,
                        (r, n) -> readSnapshot(r.getString(1)),
                        user,
                        orderId)
                .stream()
                .findFirst()
                .orElseThrow(() -> bad("订单不存在"));
    }
}
