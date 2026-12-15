package com.myshop.openapi.legacy;

import static com.myshop.openapi.MerchantCredentials.bad;
import static com.myshop.openapi.legacy.LegacyKayixinWire.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.myshop.config.ClientIpResolver;
import com.myshop.exception.BusinessException;
import com.myshop.openapi.MerchantCredentials;
import com.myshop.openapi.MerchantOrders;
import com.myshop.openapi.kayixin.KayixinCatalog;
import com.myshop.openapi.kayixin.KayixinWire;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@Slf4j
@RestController
@RequiredArgsConstructor
public class LegacyKayixinController {
    private static final byte[] EMPTY_BODY = new byte[0];
    private static final int MAX_BODY = 128_000;

    private final MerchantCredentials credentials;
    private final KayixinCatalog catalog;
    private final ClientIpResolver ips;
    private final MerchantOrders orders;
    private final LegacyKayixinOrders checkout;

    @PostMapping(value = ORDER, produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] create(HttpServletRequest request, HttpServletResponse response) throws IOException {
        return handle(request, response);
    }

    @GetMapping(value = {CATEGORIES, LIST, DETAIL, PROFILE, ORDER}, produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        String uri = request.getRequestURI();
        if (!isRequest(request.getMethod(), uri)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return error(404, "接口不存在");
        }

        String path = uri.substring(API_PREFIX.length());
        String appId = request.getHeader("AppId");
        String timestamp = request.getHeader("AppTimestamp");
        byte[] token = readToken(request.getHeader("AppToken"));
        String query = request.getQueryString();
        String target = query == null ? uri : uri + "?" + query;
        String ip = ips.resolve(request);
        boolean create = "POST".equals(request.getMethod());
        try {
            if (token == null) return error(403, "商户认证失败");
            MerchantCredentials.Merchant merchant;
            try {
                merchant = credentials.authenticate(appId, timestamp, ip, secret -> {
                    if (!verify(appId, secret, target, timestamp, token))
                        throw bad("商户认证失败");
                    return EMPTY_BODY;
                }).merchant();
            } catch (BusinessException e) {
                return error(403, e.getMessage());
            }
            Object result = switch (path) {
                case CATEGORIES -> categories(catalog.directories());
                case LIST -> listings(catalog.listingsBySpecification());
                case DETAIL -> {
                    long number = number(request, "goodsSN");
                    var item = catalog.catalogDetail(merchant.id(), number);
                    var responseItem = detail(item);
                    log.info("Legacy catalog appId={} goodsSN={} goodsStock={} isClose={}",
                            appId, number, item.buyerStock(), responseItem.path("isClose").asBoolean());
                    yield responseItem;
                }
                case PROFILE -> profile(appId, merchant);
                case ORDER -> {
                    if (!create) {
                        var id = orders.locate(merchant.id(), number(request, "orderSN"), null);
                        yield order(orders.detail(merchant.id(), id));
                    }
                    if (query != null) throw bad("下单参数请使用 JSON 请求体");
                    byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
                    if (body.length > MAX_BODY) throw bad("请求体过大");
                    var input = KayixinWire.readBody(body);
                    if (input != null && input.isObject()) {
                        log.info("Legacy submission appId={} goodsSNType={} numberType={} paramsType={}",
                                appId, input.path("goodsSN").getNodeType(), input.path("number").getNodeType(),
                                input.path("params").getNodeType());
                    }
                    var sale = checkout.create(merchant.id(), timestamp, input, ip);
                    log.info("Legacy order appId={} orderSN={} state={} count={}",
                            appId, sale.orderNumber(), sale.state(), sale.count());
                    yield order(sale);
                }
                default -> throw new IllegalStateException("Unhandled legacy route");
            };
            return success(result);
        } catch (BusinessException e) {
            if (create) log.info("Legacy order rejected appId={} code={}", appId, e.getCode());
            return error(400, e.getMessage());
        } catch (JsonProcessingException e) {
            return error(400, "JSON 请求格式无效");
        } catch (RuntimeException e) {
            log.error("Legacy API operation {} failed ({})", path, e.getClass().getSimpleName());
            return error(500, "服务暂不可用，请稍后重试");
        }
    }

    private long number(HttpServletRequest request, String field) {
        String[] values = request.getParameterValues(field);
        if (values == null || values.length != 1 || !values[0].matches("[0-9]{1,19}")) {
            throw bad(field + " 格式无效");
        }
        try {
            long number = Long.parseLong(values[0]);
            if (number > 0) return number;
        } catch (NumberFormatException e) {
            throw bad(field + " 超出范围");
        }
        throw bad(field + " 格式无效");
    }
}
