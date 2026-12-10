package com.myshop.openapi;

import static com.myshop.openapi.MerchantCredentials.bad;

import com.myshop.context.RequestContext;
import com.myshop.repository.OrderRepository;
import com.myshop.service.AfterSaleService;
import com.myshop.supplier.SupplierComplaintNotifications;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
@RequiredArgsConstructor
public class MerchantComplaints {
    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final AfterSaleService afterSales;
    private final SupplierComplaintNotifications evidence;

    @Transactional
    public long apply(
            MerchantCredentials.Merchant merchant,
            UUID orderId,
            String topic,
            String content,
            String notifyUrl,
            List<String> images) {
        var order = orders.findByIdForUpdate(orderId).orElseThrow(() -> bad("订单不存在"));
        if (!merchant.id().equals(order.getUserId()) || order.getSubsiteId() != null)
            throw bad("订单不存在");
        String fingerprint =
                MerchantOrders.fingerprint(Arrays.asList(topic, content, notifyUrl, images));
        var replay =
                jdbc.queryForList(
                        "SELECT req_id FROM open_api_complaints WHERE order_id=? AND fingerprint=?",
                        Long.class,
                        orderId,
                        fingerprint);
        if (!replay.isEmpty()) return replay.getFirst();
        var latest =
                jdbc.queryForList(
                        """
                        SELECT c.after_sale_request_id,c.notify_url,r.status FROM open_api_complaints c
                        JOIN after_sale_requests r ON r.id=c.after_sale_request_id
                        WHERE c.order_id=? ORDER BY c.req_id DESC LIMIT 1
                        """,
                        orderId);
        var previous = RequestContext.get();
        RequestContext.set(new RequestContext.UserInfo(merchant.id(), merchant.username(), "USER"));
        try {
            UUID requestId;
            if (!latest.isEmpty()) {
                var row = latest.getFirst();
                if (!"PENDING".equals(row.get("status"))) throw bad("申诉已结束");
                requestId = (UUID) row.get("after_sale_request_id");
                notifyUrl = (String) row.get("notify_url");
                int round =
                        jdbc.queryForObject(
                                "SELECT count(*) FROM after_sale_requests WHERE order_id=?",
                                Integer.class,
                                orderId);
                afterSales.replyFromCustomerWithContext(
                        orderId,
                        requestId,
                        round,
                        merchant.id(),
                        content,
                        evidence.decodeImages(images),
                        UUID.nameUUIDFromBytes(fingerprint.getBytes(StandardCharsets.US_ASCII)));
            } else {
                if (topic == null) throw bad("首次申诉须提供 topic");
                var result =
                        afterSales.apply(
                                orderId,
                                merchant.id(),
                                topic + " — " + content,
                                evidence.decodeImages(images));
                requestId = (UUID) ((Map<?, ?>) result.get("after_sale")).get("id");
            }
            long reqId =
                    jdbc.queryForObject(
                            """
                            INSERT INTO open_api_complaints(order_id,after_sale_request_id,notify_url,fingerprint)
                            VALUES (?,?,?,?) RETURNING req_id
                            """,
                            Long.class,
                            orderId,
                            requestId,
                            notifyUrl,
                            fingerprint);
            if (notifyUrl != null)
                jdbc.update(
                        """
                        INSERT INTO open_api_callback_events(order_id,complaint_id,event_type) VALUES (?,?,'OPENED')
                        """,
                        orderId,
                        reqId);
            return reqId;
        } finally {
            if (previous == null) RequestContext.clear();
            else RequestContext.set(previous);
        }
    }
}
