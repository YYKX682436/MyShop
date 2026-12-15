package com.myshop.openapi.legacy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.myshop.openapi.MerchantCredentials;
import com.myshop.openapi.MerchantOrders;
import com.myshop.openapi.kayixin.KayixinCatalog;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class LegacyKayixinWire {
    static final String API_PREFIX = "/api";
    static final String CATEGORIES = "/client/goods/v2/category";
    static final String LIST = "/client/goods/v2/goods/list";
    static final String DETAIL = "/client/goods/v2/goods";
    static final String PROFILE = "/client/account/v2/profile";

    static final String ORDER = "/client/goods/v2/order";

    private static final Set<String> READ_ROUTES = Set.of(
            API_PREFIX + CATEGORIES, API_PREFIX + LIST, API_PREFIX + DETAIL, API_PREFIX + PROFILE, API_PREFIX + ORDER);
    private static final ObjectMapper JSON = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE);

    private LegacyKayixinWire() {}

    public static boolean isRequest(String method, String requestUri) {
        return ("GET".equals(method) && requestUri != null && READ_ROUTES.contains(requestUri))
                || ("POST".equals(method) && (API_PREFIX + ORDER).equals(requestUri));
    }

    public static void reject(HttpServletResponse response, int status, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.getOutputStream().write(error(403, message));
    }

    static byte[] readToken(String token) {
        return token != null && token.matches("[0-9a-fA-F]{40}")
                ? HexFormat.of().parseHex(token)
                : null;
    }

    static boolean verify(String id, String secret, String target, String timestamp, byte[] token) {
        try {
            var digest = MessageDigest.getInstance("SHA-1");
            byte[] signed = (id + secret + target + timestamp).getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(digest.digest(signed), token);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Legacy signature digest unavailable", e);
        }
    }

    static byte[] success(Object result) throws JsonProcessingException {
        return JSON.writeValueAsBytes(Map.of("code", 100, "msg", "ok", "result", result));
    }

    static byte[] error(int code, String message) throws JsonProcessingException {
        return JSON.writeValueAsBytes(Map.of("code", code, "msg", message, "result", Map.of("data", "")));
    }

    private record Category(long categoryId, String categoryName, String categoryThumb, long parentCategoryId) {}

    static Object categories(List<KayixinCatalog.Directory> roots) {
        var categories = new ArrayList<Category>();
        for (var root : roots) {
            categories.add(new Category(root.id(), root.name(), root.img(), 0));
            for (var child : root.children()) {
                categories.add(new Category(child.id(), child.name(), child.img(), root.id()));
            }
        }
        return Map.of("data", categories, "total", categories.size());
    }

    private record Listing(long goodsSN, String goodsName, String goodsThumb, long categoryId, String categoryName) {}

    static Object listings(List<KayixinCatalog.Listing> listings) {
        var items = listings.stream()
                .map(item -> new Listing(item.id(), item.name(), item.imageUrl(), item.categoryId(), item.categoryName()))
                .toList();
        return Map.of("data", items, "total", items.size());
    }

    static JsonNode detail(KayixinCatalog.CatalogDetail detail) throws JsonProcessingException {
        var fields = JSON.valueToTree(detail.fields());
        var templates = JSON.createArrayNode();
        for (var field : fields.path("rechargeTemplates")) {
            templates.addObject()
                    .put("name", field.path("title").asText())
                    .put("alias", field.path("title").asText())
                    .put("assist", "input")
                    .put("desc", field.path("placeholder").asText())
                    .put("required", field.path("required").asInt() == 1);
        }
        int minimum = fields.path("minQuantity").asInt();
        boolean closed = fields.path("skuType").asInt() == 1
                || detail.buyerStock() < minimum || fields.path("maxQuantity").asInt() < minimum;
        var result = JSON.createObjectNode()
                .put("goodsSN", fields.path("goodsId").asLong())
                .put("goodsId", fields.path("goodsId").asLong())
                .put("goodsName", fields.path("name").asText())
                .put("goodsThumb", fields.path("imgUrl").asText())
                .put("goodsUnit", "件")
                .put("goodsDesc", fields.path("goodsDescribe").asText())
                .put("goodsDetail", fields.path("goodsDetail").asText())
                .put("minOrderNum", minimum)
                .put("maxOrderNum", fields.path("maxQuantity").asInt())
                .put("goodsPrice", detail.buyerPrice().toPlainString())
                .put("goodsStock", detail.buyerStock())
                .put("preUnitNum", 1)
                .put("ParamsTemplate", JSON.writeValueAsString(templates))
                .put("goodsType", fields.path("goodsType").asInt() == 1 ? 2 : 1)
                .put("canTui", "0")
                .put("canRepeat", fields.path("isRepeat").asInt())
                .put("categoryId", detail.categoryId())
                .put("categoryName", detail.categoryName())
                .put("isClose", closed);
        result.set("paramsTemplate", templates);
        return result;
    }

    static Object order(MerchantOrders.Detail detail) {
        int state = switch (detail.state()) {
            case "PENDING" -> 0;
            case "PAID" -> detail.processing() ? 2 : 1;
            case "DELIVERED" -> 4;
            case "AFTER_SALE" -> 5;
            case "EXPIRED" -> 6;
            case "REFUNDED" -> 7;
            default -> throw MerchantCredentials.bad("未知订单状态");
        };
        String cards = detail.cards().stream()
                .filter(card -> card.state() != 2)
                .map(card -> (card.number() + " " + card.password()).strip())
                .collect(Collectors.joining(","));
        return Map.of("orderSN", detail.orderNumber(), "orderState", state,
                "cardNumber", cards, "number", detail.count(), "orderMoney", detail.money(),
                "startNum", detail.startCount(), "currentNum", detail.nowCount(),
                "finishTotal", detail.delivered() ? detail.count() : 0);
    }

    static Object profile(String appId, MerchantCredentials.Merchant merchant) {
        return Map.of("uid", Long.parseLong(appId), "username", merchant.username(),
                "balance", merchant.balance().toPlainString());
    }
}
