package com.myshop.openapi.kayixin;

import static com.myshop.openapi.MerchantCredentials.bad;
import static com.myshop.openapi.kayixin.KayixinWire.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myshop.config.ClientIpResolver;
import com.myshop.exception.BusinessException;
import com.myshop.openapi.*;

import jakarta.servlet.http.HttpServletRequest;

import lombok.RequiredArgsConstructor;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/v3")
@RequiredArgsConstructor
public class KayixinOpenController {
    private final MerchantCredentials credentials;
    private final MerchantOrders orders;
    private final MerchantComplaints complaints;
    private final CallbackDestination destinations;
    private final KayixinCatalog catalog;
    private final ClientIpResolver ips;

    @PostMapping(value = "/{group}/{action}", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] handle(
            @PathVariable String group,
            @PathVariable String action,
            HttpServletRequest req,
            jakarta.servlet.http.HttpServletResponse response)
            throws Exception {
        response.setHeader("Cache-Control", "no-store");
        String path = group + "/" + action;
        try {
            String ip = ips.resolve(req),
                    id = req.getHeader("X-App-Id"),
                    timestamp = req.getHeader("X-Timestamp");
            int max = path.equals("complaint/create") ? 14_100_000 : 128_000;
            if (req.getContentLengthLong() > max) throw bad("请求体过大");
            String version = req.getHeader("X-Version"), signature = req.getHeader("X-Signature");
            if (!"3.0".equals(version)
                    || signature == null
                    || !signature.matches("[0-9A-Fa-f]{32}")) throw bad("协议版本或签名无效");
            var request =
                    credentials.authenticate(
                            id,
                            timestamp,
                            ip,
                            secret -> {
                                byte[] raw = req.getInputStream().readNBytes(max + 1);
                                if (raw.length > max) throw bad("请求体过大");
                                if (!verify(id, secret, version, timestamp, signature, raw))
                                    throw bad("商户签名无效");
                                return raw;
                            });
            JsonNode body = readBody(request.body());
            if (body == null || !body.isObject()) throw bad("JSON 请求格式无效");
            Object data = dispatch(path, body, request.merchant(), ip);
            return JSON.writeValueAsBytes(Map.of("code", 1000, "msg", "success", "data", data));
        } catch (BusinessException e) {
            return JSON.writeValueAsBytes(error(e.getMessage()));
        } catch (IllegalArgumentException
                | ArithmeticException
                | com.fasterxml.jackson.core.JsonProcessingException e) {
            return JSON.writeValueAsBytes(error("请求参数格式无效"));
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Open API operation {} failed ({})", path, e.getClass().getSimpleName());
            return JSON.writeValueAsBytes(error("服务暂不可用，请稍后重试"));
        }
    }

    private Object dispatch(
            String path, JsonNode b, MerchantCredentials.Merchant merchant, String ip) {
        UUID user = merchant.id();
        return switch (path) {
            case "user/getAccount" -> Map.of("balance", merchant.balance());
            case "goods/getDirs" -> catalog.directories();
            case "goods/getList" -> {
                int page =
                        Math.toIntExact(Objects.requireNonNullElse(number(b, "page", false), 1L));
                if (page < 1) throw bad("页码无效");
                yield catalog.list(
                        user,
                        merchant.splitSpecs(),
                        page,
                        option(b, "goodsType", 1, 3),
                        option(b, "skuType", 0, 1),
                        text(b, "keyWord", 255, false),
                        number(b, "dirId", false),
                        Objects.equals(option(b, "showDirId", 0, 1), 1));
            }
            case "goods/getDetail" -> catalog.detail(user, number(b, "goodsId", true));
            case "order/create" -> {
                var purchase = catalog.normalizePurchase(purchase(b));
                var detail = orders.detail(user, orders.create(user, purchase, ip));
                yield Map.of("orderNumber", detail.orderNumber(), "cards", cards(detail));
            }
            case "order/getDetail", "order/refunds" -> {
                var detail =
                        orders.detail(
                                user,
                                orders.locate(
                                        user,
                                        number(b, "orderNumber", false),
                                        text(b, "outerNumber", 100, false)));
                if (path.equals("order/getDetail")) yield detail(detail);
                if (Set.of("AFTER_SALE", "REFUNDED").contains(detail.state()))
                    yield Map.of("status", status(detail));
                throw bad("不支持自助退单，请发起售后申诉");
            }
            case "complaint/create" -> {
                UUID order = orders.locate(user, number(b, "orderNumber", true), null);
                String url = text(b, "notifyUrl", 2048, false);
                destinations.validate(url);
                List<String> images = new ArrayList<>();
                if (b.hasNonNull("base64Image")) {
                    var list = b.get("base64Image");
                    if (!list.isArray() || list.size() > 5) throw bad("最多上传 5 张图片");
                    for (var image : list) {
                        if (!image.isTextual()) throw bad("图片格式无效");
                        images.add(image.textValue());
                    }
                }
                yield Map.of(
                        "reqId",
                        complaints.apply(
                                merchant,
                                order,
                                text(b, "topic", 50, false),
                                text(b, "content", 500, true),
                                url,
                                images));
            }
            case "card/getDetail", "card/void" -> {
                var card = orders.card(user, UUID.fromString(text(b, "cardId", 36, true)));
                if (path.equals("card/void")) throw bad("该卡券不支持作废");
                yield KayixinWire.card(card);
            }
            case "user/transfer", "cdkey/create" -> throw bad("暂不支持该接口");
            default -> throw bad("接口不存在");
        };
    }
}
