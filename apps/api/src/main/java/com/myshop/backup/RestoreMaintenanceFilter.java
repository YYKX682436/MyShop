package com.myshop.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myshop.common.ApiResponse;
import com.myshop.config.SubsiteDomainRules;
import com.myshop.constant.ErrorCode;
import com.myshop.service.AuthCookieService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RestoreMaintenanceFilter extends OncePerRequestFilter {
    private final BackupImports imports;
    private final AuthCookieService cookies;
    private final ObjectMapper json;
    private final String mainHost;
    public RestoreMaintenanceFilter(BackupImports imports, AuthCookieService cookies, ObjectMapper json,
                                    @Value("${app.public-site-url:http://localhost:3000}") String origin) {
        this.imports = imports; this.cookies = cookies; this.json = json;
        this.mainHost = SubsiteDomainRules.fromPublicSiteUrl(origin).mainHost();
    }
    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        String uri = req.getRequestURI(), context = req.getContextPath();
        if ("GET".equals(req.getMethod()) && uri.equals(context + "/admin/backup/import/status")) {
            String site = req.getHeader("Sec-Fetch-Site");
            String host = req.getHeader("Host");
            if ((site == null || site.equals("none") || site.equals("same-origin")) && host != null
                    && host.replaceFirst(":[0-9]{1,5}$", "").equalsIgnoreCase(mainHost)) {
                var receipt = imports.receipt(req.getHeader(AdminRestoreController.TICKET), cookies.getAccessToken(req));
                if (receipt != null) {
                    write(res, AdminRestoreController.httpStatus(receipt), ApiResponse.success(receipt)); return;
                }
            }
        }
        if (RestoreTraffic.enter()) {
            try { chain.doFilter(req, res); }
            finally { RestoreTraffic.leave(); }
        } else if ("GET".equals(req.getMethod()) && uri.equals(context + "/site/config")
                && ("127.0.0.1".equals(req.getRemoteAddr()) || "::1".equals(req.getRemoteAddr()))
                && java.util.Set.of("localhost","127.0.0.1").contains(req.getServerName())) {
            write(res, 200, ApiResponse.success());
        } else {
            res.setHeader("Retry-After", "5");
            write(res, 503, ApiResponse.error(ErrorCode.MAINTENANCE, "正在还原商城数据，请稍后访问"));
        }
    }
    private void write(HttpServletResponse res, int code, Object value) throws IOException {
        res.setStatus(code); res.setContentType("application/json"); res.setCharacterEncoding("UTF-8");
        res.setHeader("Cache-Control", "private, no-store");
        json.writeValue(res.getOutputStream(), value);
    }
}
