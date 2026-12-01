package com.myshop.backup;

import com.myshop.common.ApiResponse;
import com.myshop.context.RequestContext;
import com.myshop.service.AuthCookieService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/admin/backup/import")
@RequiredArgsConstructor
public class AdminRestoreController {
    private final BackupImports imports;
    private final AuthCookieService cookies;
    static final String TICKET = "X-Restore-Session";

    record Start(long size) {}
    record Restore(String password, boolean confirmed) {
        @Override public String toString() { return "Restore[redacted]"; }
    }

    private static UUID owner(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        AdminBackupController.requireBackupAuthority(site == null ? "none" : site);
        return RequestContext.getUserId();
    }
    @PostMapping
    public ApiResponse<BackupImports.Ticket> open(@RequestBody Start body, HttpServletRequest request) throws IOException {
        return ApiResponse.success(imports.open(owner(request), cookies.getAccessToken(request), body.size()));
    }
    @PutMapping(value="/chunk", consumes="application/octet-stream")
    public ApiResponse<BackupImports.Status> chunk(@RequestHeader(TICKET) UUID id, @RequestParam long offset,
                                                  HttpServletRequest request) throws IOException {
        return ApiResponse.success(imports.append(id, owner(request), offset, request.getInputStream()));
    }
    @DeleteMapping
    public ApiResponse<Void> cancel(@RequestHeader(TICKET) UUID id, HttpServletRequest request) throws IOException {
        imports.cancel(id, owner(request)); return ApiResponse.success();
    }
    @PostMapping("/execute")
    public ApiResponse<BackupImports.Status> execute(@RequestHeader(TICKET) UUID id, @RequestBody Restore body,
                                                     HttpServletRequest request) throws IOException {
        return ApiResponse.success(imports.execute(id, owner(request), body.password(), body.confirmed()));
    }
    @GetMapping("/status")
    public ApiResponse<BackupImports.Status> status(@RequestHeader(TICKET) UUID id, HttpServletRequest request,
                                                    jakarta.servlet.http.HttpServletResponse response) {
        var state = imports.status(id, owner(request));
        response.setHeader("Cache-Control", "private, no-store");
        response.setStatus(httpStatus(state));
        return ApiResponse.success(state);
    }
    static int httpStatus(BackupImports.Status state) {
        return switch (state.phase()) { case "invalid" -> 422; case "failed" -> 500; default -> 200; };
    }
}
