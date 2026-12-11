package com.myshop.openapi;

import com.myshop.common.ApiResponse;
import com.myshop.context.RequestContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/user/open-api")
@RequiredArgsConstructor
public class UserMerchantController {
    private final MerchantCredentials merchants;

    @GetMapping
    public ResponseEntity<ApiResponse<MerchantCredentials.SelfSettings>> get() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(merchants.selfSettings(RequestContext.getUserId())));
    }

    @PostMapping("/secret")
    public ResponseEntity<ApiResponse<Map<String, String>>> rotate(@RequestBody SecretChange change) {
        if (change.reset() == null) throw MerchantCredentials.bad("请指定密钥操作");
        String secret = merchants.rotate(RequestContext.getUserId(), change.reset());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(Map.of("app_secret", secret)));
    }

    public record SecretChange(Boolean reset) {}
}
