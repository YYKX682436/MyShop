package com.myshop.controller;

import com.myshop.annotation.LogOperation;
import com.myshop.common.ApiResponse;
import com.myshop.constant.ErrorCode;
import com.myshop.exception.BusinessException;
import com.myshop.service.WithdrawalService;
import com.myshop.service.WithdrawalService.QrDownload;
import com.myshop.service.WithdrawalService.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class WithdrawalController {
    private final WithdrawalService withdrawals;

    public record Rejection(String reason) {}

    @GetMapping("/user/account/withdrawals")
    public ApiResponse<?> listMine(@RequestParam(defaultValue = "1") int page,
                                   @RequestParam(name = "page_size", defaultValue = "20") int size) {
        return ApiResponse.success(withdrawals.listMine(page, size));
    }

    @PostMapping(value = "/user/account/withdrawals", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<?> submit(@RequestParam BigDecimal amount, @RequestParam("payee_name") String payeeName,
                                 @RequestParam(name = "qr", required = false) MultipartFile[] images,
                                 @RequestParam(name = "reuse_id", required = false) UUID reuseId) {
        if (images != null && images.length != 1) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请上传一张收款码");
        }
        return ApiResponse.success(withdrawals.submit(amount, payeeName, images == null ? null : images[0], reuseId));
    }

    @PostMapping("/user/account/withdrawals/{id}/cancel")
    public ApiResponse<?> cancel(@PathVariable UUID id) {
        return ApiResponse.success(withdrawals.cancel(id));
    }

    @GetMapping("/user/account/withdrawals/{id}/qr")
    public ResponseEntity<Resource> userQr(@PathVariable UUID id) {
        return image(withdrawals.openQr(id, false));
    }

    @GetMapping("/admin/withdrawals")
    public ApiResponse<?> listAdmin(@RequestParam(defaultValue = "PENDING") Status status,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(name = "page_size", defaultValue = "20") int size) {
        return ApiResponse.success(withdrawals.listAdmin(status, page, size));
    }

    @GetMapping("/admin/withdrawals/{id}/qr")
    public ResponseEntity<Resource> adminQr(@PathVariable UUID id) {
        return image(withdrawals.openQr(id, true));
    }

    @PostMapping("/admin/withdrawals/{id}/complete")
    @LogOperation(action = "withdrawal.complete", targetType = "WITHDRAWAL", targetId = "#id", detail = "'确认提现已打款'")
    public ApiResponse<?> complete(@PathVariable UUID id) {
        return ApiResponse.success(withdrawals.complete(id));
    }

    @PostMapping("/admin/withdrawals/{id}/reject")
    @LogOperation(action = "withdrawal.reject", targetType = "WITHDRAWAL", targetId = "#id", detail = "'驳回提现并退回余额'")
    public ApiResponse<?> reject(@PathVariable UUID id, @RequestBody(required = false) Rejection body) {
        return ApiResponse.success(withdrawals.reject(id, body == null ? null : body.reason()));
    }

    private static ResponseEntity<Resource> image(QrDownload image) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.contentType()))
                .contentLength(image.size()).cacheControl(CacheControl.noStore().cachePrivate())
                .header("X-Content-Type-Options", "nosniff").body(image.resource());
    }
}
