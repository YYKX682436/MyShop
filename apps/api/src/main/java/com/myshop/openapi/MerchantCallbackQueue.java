package com.myshop.openapi;

import jakarta.annotation.PreDestroy;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@RequiredArgsConstructor
public class MerchantCallbackQueue {
    public record Event(
            long id,
            int attempt,
            UUID order,
            UUID user,
            String appId,
            Long complaint,
            String type,
            String reply,
            UUID messageId,
            String url,
            String orderSnapshot) {
        @Override
        public String toString() {
            return "CallbackEvent[" + id + "]";
        }
    }

    public record Delivery(Map<String, String> headers, byte[] body) {
        @Override
        public String toString() {
            return "CallbackDelivery[redacted]";
        }
    }

    public interface Encoder {
        Delivery encode(Event event, MerchantCredentials.Key key) throws Exception;
    }

    private final JdbcTemplate jdbc;
    private final MerchantCredentials credentials;
    private final Encoder encoder;
    private final CallbackDestination destinations;
    private final ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(
            fixedDelayString = "${open-api.callback-scan-ms:2000}",
            initialDelayString = "${open-api.callback-initial-ms:5000}")
    public void scan() {
        if (!running.compareAndSet(false, true)) return;
        worker.submit(
                () -> {
                    try {
                        for (int i = 0; i < 32 && deliverNext(); i++) {
                            /* bounded scan */
                        }
                    } catch (RuntimeException failure) {
                        org.slf4j.LoggerFactory.getLogger(getClass())
                                .warn(
                                        "Open API callback scan failed ({})",
                                        failure.getClass().getSimpleName());
                    } finally {
                        running.set(false);
                    }
                });
    }

    @PreDestroy
    public void stop() {
        worker.shutdownNow();
    }

    // One autocommitted statement claims a leased event. Other workers can drain unrelated orders.
    @Transactional(propagation = Propagation.NEVER)
    public boolean deliverNext() {
        var claimed =
                jdbc.query(
                        """
                        WITH candidate AS (
                          SELECT e.id FROM open_api_callback_events e
                          WHERE e.state='PENDING' AND e.due_at<=now() AND NOT EXISTS (
                            SELECT 1 FROM open_api_callback_events prev WHERE prev.order_id=e.order_id
                              AND prev.id<e.id AND prev.state='PENDING' AND (prev.complaint_id IS NULL)=(e.complaint_id IS NULL))
                          ORDER BY e.due_at,e.id LIMIT 1 FOR UPDATE OF e SKIP LOCKED
                        ), leased AS (
                          UPDATE open_api_callback_events e SET attempts=least(8,e.attempts+1),due_at=now()+interval '60 seconds',
                            state=CASE WHEN e.attempts>=8 THEN 'FAILED' ELSE 'PENDING' END,
                            last_error=CASE WHEN e.attempts>=8 THEN '投递租约已过期' ELSE NULL END
                          FROM candidate WHERE e.id=candidate.id RETURNING e.*
                        )
                        SELECT e.*,o.user_id,c.app_id,CASE WHEN e.complaint_id IS NULL THEN o.notify_url ELSE a.notify_url END AS url
                        FROM leased e JOIN open_api_orders o ON o.order_id=e.order_id
                        JOIN open_api_credentials c ON c.user_id=o.user_id LEFT JOIN open_api_complaints a ON a.req_id=e.complaint_id
                        """,
                        (r, n) ->
                                new Event(
                                        r.getLong("id"),
                                        "FAILED".equals(r.getString("state"))
                                                ? 0
                                                : r.getInt("attempts"),
                                        r.getObject("order_id", UUID.class),
                                        r.getObject("user_id", UUID.class),
                                        r.getString("app_id"),
                                        r.getObject("complaint_id", Long.class),
                                        r.getString("event_type"),
                                        r.getString("reply"),
                                        r.getObject("message_id", UUID.class),
                                        r.getString("url"),
                                        r.getString("order_snapshot")));
        if (claimed.isEmpty()) return false;
        Event event = claimed.getFirst();
        if (event.attempt() == 0) return true; // The final lease expired without acknowledgement.
        String error = null;
        try {
            var key = credentials.active(event.appId());
            var delivery = encoder.encode(event, key);
            destinations.send(event.url(), delivery.headers(), delivery.body());
        } catch (Exception failure) {
            error = "回调投递失败（" + failure.getClass().getSimpleName() + "）";
        }
        String state = error == null ? "SENT" : event.attempt() >= 8 ? "FAILED" : "PENDING";
        jdbc.update(
                """
                UPDATE open_api_callback_events SET state=?,last_error=?,order_snapshot=CASE WHEN ? THEN NULL ELSE order_snapshot END,
                    due_at=now()+(? * interval '1 second')
                WHERE id=? AND attempts=? AND state='PENDING'
                """,
                state,
                error,
                "SENT".equals(state),
                5L << Math.min(8, event.attempt() - 1),
                event.id(),
                event.attempt());
        return true;
    }
}
