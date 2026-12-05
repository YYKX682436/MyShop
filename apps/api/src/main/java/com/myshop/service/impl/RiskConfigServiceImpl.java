package com.myshop.service.impl;

import com.myshop.entity.SiteConfig;
import com.myshop.repository.SiteConfigRepository;
import com.myshop.service.RiskConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class RiskConfigServiceImpl implements RiskConfigService {

    private final SiteConfigRepository siteConfigRepository;

    private static final List<String> RISK_KEYS = List.copyOf(
            com.myshop.config.RiskConfigPolicy.defaults().keySet());

    @org.springframework.beans.factory.annotation.Value("${turnstile.secret-key:}")
    private String turnstileSecretKey;

    @org.springframework.beans.factory.annotation.Value("${turnstile.site-key:}")
    private String turnstileSiteKey;

    @Override
    public Map<String, Object> getRiskConfig() {
        Map<String, Object> result = com.myshop.config.RiskConfigPolicy.defaults();
        for (String key : RISK_KEYS) {
            siteConfigRepository.findByConfigKey(key).ifPresent(config ->
                    result.put(key, com.myshop.config.RiskConfigPolicy.storedValue(key, config.getConfigValue())));
        }
        if (Boolean.TRUE.equals(result.get("turnstile_enabled")) && !turnstileConfigured()) {
            result.put("turnstile_enabled", false);
        }
        return result;
    }

    @Override
    @Transactional
    public void updateRiskConfig(Map<String, Object> request) {
        if (request == null) {
            throw new com.myshop.exception.BusinessException(
                    com.myshop.constant.ErrorCode.BAD_REQUEST, "风控配置不能为空");
        }

        Map<String, String> validated = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : request.entrySet()) {
            String key = entry.getKey();
            if (key == null || !RISK_KEYS.contains(key)) continue;
            validated.put(key, com.myshop.config.RiskConfigPolicy.validateRequestValue(key, entry.getValue()));
        }

        if ("true".equals(validated.get("turnstile_enabled")) && !turnstileConfigured()) {
            throw new com.myshop.exception.BusinessException(
                    com.myshop.constant.ErrorCode.BAD_REQUEST,
                    "无法启用 Turnstile：请先配置服务端密钥和站点密钥");
        }

        for (Map.Entry<String, String> entry : validated.entrySet()) {
            SiteConfig config = siteConfigRepository.findByConfigKey(entry.getKey())
                    .orElseGet(() -> {
                        SiteConfig created = new SiteConfig();
                        created.setConfigKey(entry.getKey());
                        created.setConfigGroup("risk");
                        return created;
                    });
            config.setConfigValue(entry.getValue());
            siteConfigRepository.save(config);
        }
    }

    private boolean turnstileConfigured() {
        return turnstileSecretKey != null && !turnstileSecretKey.isBlank()
                && turnstileSiteKey != null && !turnstileSiteKey.isBlank();
    }

}
