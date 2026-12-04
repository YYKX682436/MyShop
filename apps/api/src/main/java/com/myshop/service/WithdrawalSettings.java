package com.myshop.service;

import com.myshop.entity.SiteConfig;
import com.myshop.repository.SiteConfigRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

public record WithdrawalSettings(boolean enabled, BigDecimal minAmount, BigDecimal maxAmount) {
    public static final String ENABLED = "withdrawal_enabled";
    public static final String MIN = "withdrawal_min_amount";
    public static final String MAX = "withdrawal_max_amount";
    public static final String DEFAULT_MIN = "1.00";
    public static final String DEFAULT_MAX = "5000.00";

    public static WithdrawalSettings read(SiteConfigRepository configs) {
        var values = configs.findByConfigKeyIn(List.of(ENABLED, MIN, MAX)).stream()
                .collect(Collectors.toMap(SiteConfig::getConfigKey, SiteConfig::getConfigValue));
        return new WithdrawalSettings(Boolean.parseBoolean(values.getOrDefault(ENABLED, "true")),
                new BigDecimal(values.getOrDefault(MIN, DEFAULT_MIN)).setScale(2),
                new BigDecimal(values.getOrDefault(MAX, DEFAULT_MAX)).setScale(2));
    }
}
