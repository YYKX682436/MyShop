package com.myshop.openapi.kayixin;

import static com.myshop.openapi.MerchantCredentials.bad;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.myshop.openapi.MerchantOrders;
import com.myshop.supplier.kayixin.KayixinProvider;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

public final class KayixinWire {
    private KayixinWire() {}

    static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(32)
                                                    .maxStringLength(14_000_000)
                                                    .build())
                                    .build())
                    .setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE)
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public static JsonNode readBody(byte[] raw) throws com.fasterxml.jackson.core.JsonProcessingException {
        if (raw.length == 0) return JSON.createObjectNode();
        try {
            String text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .decode(java.nio.ByteBuffer.wrap(raw))
                            .toString();
            return JSON.readTree(text);
        } catch (java.nio.charset.CharacterCodingException e) {
            throw bad("请求体必须为 UTF-8");
        }
    }

    public static JsonNode error(String message) {
        return JSON.createObjectNode().put("code", 1001).put("msg", message).putNull("data");
    }

    public static void reject(
            jakarta.servlet.http.HttpServletResponse response, int status, String message)
            throws java.io.IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(JSON.writeValueAsBytes(error(message)));
    }

    static boolean verify(
            String id, String key, String version, String time, String sign, byte[] raw) {
        if (!"3.0".equals(version) || sign == null || !sign.matches("[0-9A-Fa-f]{32}"))
            return false;
        return MessageDigest.isEqual(
                HexFormat.of().parseHex(sign),
                HexFormat.of().parseHex(KayixinProvider.signature(id, key, version, time, raw)));
    }

    static String text(JsonNode node, String field, int max, boolean required) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.isTextual() && value.textValue().isBlank()) {
            if (required) throw bad("缺少 " + field);
            return null;
        }
        if (!value.isTextual() || value.asText().codePointCount(0, value.asText().length()) > max)
            throw bad(field + " 格式无效");
        return value.textValue();
    }

    static Long number(JsonNode node, String field, boolean required) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.isTextual() && value.asText().isEmpty()) {
            if (required) throw bad("缺少 " + field);
            return null;
        }
        String s = value.asText();
        if (!s.matches("[0-9]{1,19}")) throw bad(field + " 格式无效");
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            throw bad(field + " 超出范围");
        }
    }

    static Integer option(JsonNode node, String field, int... allowed) {
        Long n = number(node, field, false);
        if (n == null) return null;
        for (int value : allowed) if (n == value) return value;
        throw bad(field + " 格式无效");
    }

    static MerchantOrders.Purchase purchase(JsonNode node) {
        long count = number(node, "count", true);
        if (count < 1 || count > Integer.MAX_VALUE) throw bad("数量无效");
        String sku = text(node, "sku", 36, false);
        BigDecimal safe = BigDecimal.ZERO;
        if (node.hasNonNull("safePrice")) {
            try {
                safe = new BigDecimal(node.get("safePrice").asText());
            } catch (NumberFormatException e) {
                throw bad("safePrice 无效");
            }
            if (safe.signum() < 0 || safe.precision() > 30 || Math.abs((long) safe.scale()) > 30)
                throw bad("safePrice 无效");
        }
        var inputs = new TreeMap<String, String>();
        var attach = node.path("attach");
        if (!attach.isMissingNode() && !attach.isNull()) {
            if (!attach.isArray() || attach.size() > 40) throw bad("attach 格式无效");
            for (var entry : attach) {
                String name = text(entry, "name", 50, true);
                if (!entry.path("value").isTextual()
                        || inputs.put(name, entry.path("value").textValue()) != null)
                    throw bad("attach 字段重复或无效");
            }
        }
        inputs.values().removeIf(String::isBlank);
        return new MerchantOrders.Purchase(
                number(node, "goodsId", true),
                sku == null ? null : UUID.fromString(sku),
                (int) count,
                safe.stripTrailingZeros(),
                text(node, "outerNumber", 100, true),
                text(node, "notifyUrl", 2048, false),
                inputs);
    }

    public static int status(MerchantOrders.Detail d) {
        return switch (d.state()) {
            case "PAID" -> d.processing() ? 2 : 1;
            case "DELIVERED" -> 3;
            case "EXPIRED" -> 4;
            case "REFUNDED" -> 5;
            case "AFTER_SALE" -> d.delivered() ? 9 : 8;
            case "PENDING" -> 0;
            default -> throw bad("未知订单状态");
        };
    }

    static Map<String, Object> card(MerchantOrders.Card c) {
        return Map.of(
                "cardId",
                c.id(),
                "cardNo",
                c.number(),
                "cardPwd",
                c.password(),
                "status",
                c.state(),
                "cancelRequest",
                0,
                "result",
                c.result());
    }

    static List<Map<String, Object>> cards(MerchantOrders.Detail d) {
        return d.cards().stream().map(KayixinWire::card).toList();
    }

    static Map<String, Object> detail(MerchantOrders.Detail d) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderNumber", d.orderNumber());
        data.put("outerNumber", d.outerNumber());
        data.put("status", status(d));
        data.put("money", d.money());
        data.put("retMoney", "REFUNDED".equals(d.state()) ? d.money() : BigDecimal.ZERO);
        data.put("count", d.count());
        data.put("cards", cards(d));
        data.put("result", d.result());
        data.put("startCount", d.startCount());
        data.put("nowCount", d.nowCount());
        data.put("endCount", d.endCount());
        return data;
    }

    static byte[] callback(MerchantOrders.Detail d, String secret) throws Exception {
        var data = detail(d);
        Cipher aes = Cipher.getInstance("AES/ECB/PKCS5Padding");
        aes.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(secret.getBytes(StandardCharsets.US_ASCII), "AES"));
        data.put(
                "cards",
                Base64.getEncoder().encodeToString(aes.doFinal(JSON.writeValueAsBytes(cards(d)))));
        return JSON.writeValueAsBytes(data);
    }
}
