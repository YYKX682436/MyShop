package com.myshop.backup;

import com.myshop.common.ApiResponse;
import com.myshop.constant.ErrorCode;
import com.myshop.context.RequestContext;
import com.myshop.context.SiteRequestContext;
import com.myshop.exception.BusinessException;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Semaphore;

@RestController
@RequestMapping("/admin/backup")
@RequiredArgsConstructor
public class AdminBackupController {
    private final BackupSettings settings;
    private final BackupArchive archive;
    private final Semaphore exportSlot = new Semaphore(1);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    public record Toggle(@NotNull Boolean enabled) {}
    public record Password(String password) {
        @Override public String toString() { return "Password[redacted]"; }
    }

    @GetMapping
    public ApiResponse<BackupSettings.Status> status() {
        requireSuperAdmin();
        return ApiResponse.success(settings.status());
    }

    @PutMapping("/enabled")
    public ApiResponse<BackupSettings.Status> toggle(@Valid @RequestBody Toggle request) {
        requireSuperAdmin();
        return ApiResponse.success(settings.setEnabled(request.enabled()));
    }

    @PutMapping("/password")
    public ApiResponse<BackupSettings.Status> password(@RequestBody Password request) {
        requireSuperAdmin();
        return ApiResponse.success(settings.setPassword(request.password()));
    }

    @RequestMapping(path = "/export", method = RequestMethod.HEAD)
    public void checkExport(@RequestHeader(name = "Sec-Fetch-Site", defaultValue = "none") String fetchSite,
                            HttpServletResponse response) {
        requireExportAuthority(fetchSite);
        settings.exportPassword();
        response.setHeader("Cache-Control", "private, no-store");
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    @GetMapping("/export")
    public void export(@RequestParam(name = "include_media", defaultValue = "true") boolean media,
                       @RequestHeader(name = "Sec-Fetch-Site", defaultValue = "none") String fetchSite,
                       HttpServletResponse response) throws Exception {
        requireExportAuthority(fetchSite);
        String password = settings.exportPassword();
        if (!exportSlot.tryAcquire()) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "已有备份正在进行", HttpStatus.TOO_MANY_REQUESTS);
        }
        try {
            Instant now = Instant.now();
            response.setHeader("Cache-Control", "private, no-store");
            response.setHeader("X-Accel-Buffering", "no");
            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition", "attachment; filename=\"myshop-backup-" + STAMP.format(now) + ".tar.gz.enc\"");
            archive.write(password, media, now, response.getOutputStream());
        } catch (Exception failure) {
            if (response.isCommitted()) throw new IncompleteDownload(failure);
            response.reset();
            throw failure;
        } finally {
            exportSlot.release();
        }
    }

    // Propagate committed failures to the servlet container so it aborts the transfer.
    @ExceptionHandler(IncompleteDownload.class)
    public void abort(IncompleteDownload failure) throws IncompleteDownload { throw failure; }

    static class IncompleteDownload extends IOException {
        IncompleteDownload(Exception cause) { super("备份传输中断", cause); }
    }

    private static void requireExportAuthority(String fetchSite) {
        requireSuperAdmin();
        // A native download is a GET; a cross-origin navigation may carry a SameSite=Lax cookie.
        if (!"same-origin".equals(fetchSite) && !"none".equals(fetchSite)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "请从主站后台开始备份", HttpStatus.FORBIDDEN);
        }
    }

    private static void requireSuperAdmin() {
        if (SiteRequestContext.getSite() != null || !"SUPER_ADMIN".equals(RequestContext.getRole())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅主站超级管理员可管理数据备份", HttpStatus.FORBIDDEN);
        }
    }
}
