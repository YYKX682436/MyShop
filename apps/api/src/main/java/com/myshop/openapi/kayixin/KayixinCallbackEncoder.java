package com.myshop.openapi.kayixin;

import com.myshop.openapi.*;
import com.myshop.service.PrivateUploadStorage;
import com.myshop.supplier.kayixin.KayixinProvider;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.time.Clock;
import java.util.*;

@Component
@RequiredArgsConstructor
public class KayixinCallbackEncoder implements MerchantCallbackQueue.Encoder {
    private final MerchantOrders orders;
    private final JdbcTemplate jdbc;
    private final PrivateUploadStorage files;
    private final Clock clock;

    public MerchantCallbackQueue.Delivery encode(
            MerchantCallbackQueue.Event event, MerchantCredentials.Key key) throws Exception {

        byte[] body;
        if (event.complaint() == null)
            body =
                    KayixinWire.callback(
                            MerchantOrders.readSnapshot(event.orderSnapshot()), key.secret());
        else {
            var order = orders.detail(event.user(), event.order());
            int status =
                    switch (event.type()) {
                        case "OPENED" -> 1;
                        case "REPLY" -> 2;
                        case "REFUNDED" -> 3;
                        case "REJECTED" -> 4;
                        default -> throw new IllegalStateException("未知申诉状态");
                    };
            var images = new ArrayList<String>();
            if (event.messageId() != null) {
                for (String path :
                        jdbc.queryForList(
                                "SELECT storage_key FROM after_sale_attachments WHERE message_id=?"
                                    + " ORDER BY id",
                                String.class,
                                event.messageId())) {
                    images.add(
                            Base64.getEncoder()
                                    .encodeToString(
                                            Files.readAllBytes(files.resolveForRead(path))));
                }
            }
            body =
                    KayixinWire.JSON.writeValueAsBytes(
                            Map.of(
                                    "reqId",
                                    event.complaint(),
                                    "orderNumber",
                                    order.orderNumber(),
                                    "outerNumber",
                                    order.outerNumber(),
                                    "replay",
                                    Objects.toString(event.reply(), ""),
                                    "status",
                                    status,
                                    "base64Image",
                                    images));
        }
        String time = Long.toString(clock.instant().getEpochSecond());
        return new MerchantCallbackQueue.Delivery(
                Map.of(
                        "X-App-Id",
                        key.appId(),
                        "X-Version",
                        "3.0",
                        "X-Timestamp",
                        time,
                        "X-Signature",
                        KayixinProvider.signature(key.appId(), key.secret(), "3.0", time, body)),
                body);
    }
}
