package com.myshop.openapi;

import com.myshop.common.ApiResponse;
import com.myshop.constant.ErrorCode;
import com.myshop.context.RequestContext;
import com.myshop.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/user/open-api")
@RequiredArgsConstructor
public class UserMerchantController {
    private final MerchantCredentials merchants;

    @GetMapping
    public ResponseEntity<ApiResponse<MerchantCredentials.SelfSettings>> get(
            @RequestParam(value = "expected_user_id", required = false) String expectedUserId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(merchants.selfSettings(requireViewer(expectedUserId))));
    }

    @PostMapping("/secret")
    public ResponseEntity<ApiResponse<Map<String, String>>> rotate(@RequestBody SecretChange change) {
        if (change.reset() == null) throw MerchantCredentials.bad("请指定密钥操作");
        String secret = merchants.rotate(requireViewer(change.expectedUserId()), change.reset());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(Map.of("app_secret", secret)));
    }

    @PutMapping("/catalog")
    public ResponseEntity<ApiResponse<MerchantCredentials.SelfSettings>> updateCatalog(
            @RequestBody CatalogChange change) {
        if (change.splitSpecs() == null) throw MerchantCredentials.bad("请指定规格拆分状态");
        var settings = merchants.updateCatalog(requireViewer(change.expectedUserId()), change.splitSpecs());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(settings));
    }

    // The expected ID detects a changed browser session. Authorization uses only the session.
    private static UUID requireViewer(String expectedUserId) {
        UUID expected;
        try {
            expected = UUID.fromString(Objects.toString(expectedUserId, ""));
        } catch (IllegalArgumentException ex) {
            throw MerchantCredentials.bad("请指定有效的当前账号");
        }
        UUID actual = RequestContext.getUserId();
        if (!expected.equals(actual)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "登录账号已变化，请刷新后重试", HttpStatus.CONFLICT);
        }
        return actual;
    }

    public record SecretChange(Boolean reset, String expectedUserId) {}

    public record CatalogChange(Boolean splitSpecs, String expectedUserId) {}
}
