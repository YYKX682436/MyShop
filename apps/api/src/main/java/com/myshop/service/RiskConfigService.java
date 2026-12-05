package com.myshop.service;


import java.util.Map;

public interface RiskConfigService {

    Map<String, Object> getRiskConfig();

    void updateRiskConfig(Map<String, Object> request);

}
