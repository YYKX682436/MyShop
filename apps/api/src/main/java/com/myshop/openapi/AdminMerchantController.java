package com.myshop.openapi;

import com.myshop.common.ApiResponse;

import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/admin/users/{id}/open-api")
@RequiredArgsConstructor
public class AdminMerchantController {
    private final MerchantCredentials merchants;

    @GetMapping
    public ApiResponse<?> get(@PathVariable UUID id) {
        return ApiResponse.success(merchants.settings(id));
    }

    @PutMapping
    public ApiResponse<?> update(
            @PathVariable UUID id, @RequestBody MerchantCredentials.Update settings) {
        return ApiResponse.success(merchants.update(id, settings));
    }
}
