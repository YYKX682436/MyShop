package com.myshop.service;

import java.util.Map;
import java.util.UUID;

public interface PaymentService {

    /**
     * Create an online payment for an ONLINE order using its payment channel code.
     * Returns provider-neutral payment info including payment_id, status,
     * next_action, and expires_at.
     */
    Map<String, Object> createPayment(UUID orderId, String paymentChannelCode, java.math.BigDecimal amount);

    /**
     * Create payment with device hint (pc/mobile/wxpay/alipay).
     */
    Map<String, Object> createPayment(UUID orderId, String paymentChannelCode, java.math.BigDecimal amount, String device);

    /** Join the caller's order transaction; no provider request is sent here. */
    Map<String, Object> preparePayment(UUID orderId, String paymentChannelCode, java.math.BigDecimal amount, String device);

    /** Read an existing attempt during an authorized idempotent order replay. */
    Map<String, Object> inspectPayment(UUID orderId);

    /** Join the authorized order transaction to prepare a repayment. */
    Map<String, Object> prepareRepayment(UUID orderId, String device);

    /** Join an account transaction to the existing durable payment INTENT flow. */
    Map<String, Object> prepareAccountPayment(UUID accountTransactionId, String channelCode, String device, String clientIp);

    /** Claim an already committed intent and contact its provider outside transactions. */
    Map<String, Object> dispatchPayment(UUID paymentId);

    /** Confirm the active attempt through its provider without changing authorization context. */
    void refreshPayment(UUID orderId);

    /** Query a provider transaction linked to a wallet or level purchase. */
    void refreshAccountPayment(UUID accountTransactionId);

    /**
     * Re-initiate payment for a PENDING order by closing its current attempt
     * and creating a new independent attempt.
     */
    Map<String, Object> repay(UUID orderId, String device);
}
