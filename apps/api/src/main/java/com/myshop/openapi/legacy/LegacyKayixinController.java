package com.myshop.openapi.legacy;

import static com.myshop.openapi.MerchantCredentials.bad;
import static com.myshop.openapi.legacy.LegacyKayixinWire.API_PREFIX;
import static com.myshop.openapi.legacy.LegacyKayixinWire.CATEGORIES;
import static com.myshop.openapi.legacy.LegacyKayixinWire.DETAIL;
import static com.myshop.openapi.legacy.LegacyKayixinWire.LIST;
import static com.myshop.openapi.legacy.LegacyKayixinWire.PROFILE;

import com.myshop.config.ClientIpResolver;
import com.myshop.exception.BusinessException;
import com.myshop.openapi.MerchantCredentials;
import com.myshop.openapi.kayixin.KayixinCatalog;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@Slf4j
@RestController
@RequiredArgsConstructor
public class LegacyKayixinController {
    private static final byte[] EMPTY_BODY = new byte[0];

    private final MerchantCredentials credentials;
    private final KayixinCatalog catalog;
    private final ClientIpResolver ips;

    @GetMapping(value = {CATEGORIES, LIST, DETAIL, PROFILE}, produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] read(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        String uri = request.getRequestURI();
        if (!LegacyKayixinWire.isReadRequest(request.getMethod(), uri)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return LegacyKayixinWire.error(404, "接口不存在");
        }

        String path = uri.substring(API_PREFIX.length());
        String appId = request.getHeader("AppId");
        String timestamp = request.getHeader("AppTimestamp");
        byte[] token = LegacyKayixinWire.readToken(request.getHeader("AppToken"));
        String query = request.getQueryString();
        String target = query == null ? uri : uri + "?" + query;
        try {
            if (token == null) return LegacyKayixinWire.error(403, "商户认证失败");
            MerchantCredentials.Merchant merchant;
            try {
                merchant = credentials.authenticate(appId, timestamp, ips.resolve(request), secret -> {
                    if (!LegacyKayixinWire.verify(appId, secret, target, timestamp, token))
                        throw bad("商户认证失败");
                    return EMPTY_BODY;
                }).merchant();
            } catch (BusinessException e) {
                return LegacyKayixinWire.error(403, e.getMessage());
            }
            Object result = switch (path) {
                case CATEGORIES -> LegacyKayixinWire.categories(catalog.directories());
                case LIST -> LegacyKayixinWire.listings(catalog.listingsBySpecification());
                case DETAIL -> LegacyKayixinWire.detail(catalog.catalogDetail(merchant.id(), goodsNumber(request)));
                case PROFILE -> LegacyKayixinWire.profile(appId, merchant);
                default -> throw new IllegalStateException("Unhandled legacy read route");
            };
            return LegacyKayixinWire.success(result);
        } catch (BusinessException e) {
            return LegacyKayixinWire.error(400, e.getMessage());
        } catch (RuntimeException e) {
            log.error("Legacy API operation {} failed ({})", path, e.getClass().getSimpleName());
            return LegacyKayixinWire.error(500, "服务暂不可用，请稍后重试");
        }
    }

    private long goodsNumber(HttpServletRequest request) {
        String[] values = request.getParameterValues("goodsSN");
        if (values == null || values.length != 1 || !values[0].matches("[0-9]{1,19}")) {
            throw bad("goodsSN 格式无效");
        }
        try {
            long number = Long.parseLong(values[0]);
            if (number > 0) return number;
        } catch (NumberFormatException e) {
            throw bad("goodsSN 超出范围");
        }
        throw bad("goodsSN 格式无效");
    }
}
