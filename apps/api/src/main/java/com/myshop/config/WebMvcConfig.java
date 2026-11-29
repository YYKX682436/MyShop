package com.myshop.config;

import com.myshop.service.UploadStorage;
import com.myshop.service.PublicMediaVisibility;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.CacheControl;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.core.io.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.Arrays;
import java.util.List;
import java.time.Duration;
import java.util.regex.Pattern;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private static final Pattern IMMUTABLE_MEDIA = Pattern.compile(
            "(?i)(?:(?:[0-9a-f]{64}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\.(?:jpg|jpeg|png|gif|webp|bmp)|(?:images/|avatars/managed-)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-(?:display|thumb|clear)\\.(?:jpg|jpeg|png|gif|webp|avif|heic|heif|bmp)|videos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.mp4)");
    private static final String MEDIA_ACCESS_ATTRIBUTE = WebMvcConfig.class.getName() + ".mediaAccess";
    private record MediaAccess(String path, boolean visible) { }

    /** CORS 允许的来源列表，逗号分隔。默认允许 localhost 开发环境。 */
    @Value("${cors.allowed-origins:http://localhost:3000,http://localhost:3001}")
    private String corsAllowedOrigins;

    private static final String[] ALLOWED_HEADERS = {
            "Content-Type",
            "Accept",
            "X-Session-Token",
            "X-Message-Viewer",
            "X-CSRF-Token",
            "X-Device-Id",
            "X-Turnstile-Token",
            "Tus-Resumable", "Upload-Length", "Upload-Offset", "Upload-Metadata", "Upload-Checksum"
    };

    private final UploadStorage uploadStorage;
    private final PublicMediaVisibility publicMediaVisibility;

    public WebMvcConfig(UploadStorage uploadStorage, PublicMediaVisibility publicMediaVisibility) {
        this.uploadStorage = uploadStorage;
        this.publicMediaVisibility = publicMediaVisibility;
    }

    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);  // 连接超时 5 秒
        factory.setReadTimeout(15_000);    // 读取超时 15 秒
        return new RestTemplate(factory);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = Arrays.stream(corsAllowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);

        if (origins.length == 0 || (origins.length == 1 && "*".equals(origins[0]))) {
            // 通配符模式：不允许 credentials
            registry.addMapping("/**")
                    .allowedOriginPatterns("*")
                    .allowedMethods("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                    .allowedHeaders(ALLOWED_HEADERS)
                    .exposedHeaders("X-Session-Token", "Location", "Tus-Resumable", "Tus-Version", "Tus-Extension", "Tus-Max-Size", "Upload-Offset", "Upload-Length", "Upload-Expires")
                    .allowCredentials(false)
                    .maxAge(3600);
        } else {
            registry.addMapping("/**")
                    .allowedOrigins(origins)
                    .allowedMethods("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                    .allowedHeaders(ALLOWED_HEADERS)
                    .exposedHeaders("X-Session-Token", "Location", "Tus-Resumable", "Tus-Version", "Tus-Extension", "Tus-Max-Size", "Upload-Offset", "Upload-Length", "Upload-Expires")
                    .allowCredentials(true)
                    .maxAge(3600);
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                String uri = request.getRequestURI();
                String context = request.getContextPath();
                String path = uri.startsWith(context) ? uri.substring(context.length()) : "";
                if (("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
                        && path.startsWith("/uploads/")) {
                    String filename = path.substring("/uploads/".length());
                    boolean visible = publicMediaVisibility.visible(filename);
                    request.setAttribute(MEDIA_ACCESS_ATTRIBUTE, new MediaAccess(filename, visible));
                    if (IMMUTABLE_MEDIA.matcher(filename).matches() && visible) {
                        response.setHeader("Cache-Control", CacheControl.maxAge(Duration.ofDays(365))
                                .cachePublic().immutable().getHeaderValue());
                    }
                }
                return true;
            }
        }).addPathPatterns("/uploads/**");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = "file:" + uploadStorage.directory().toString().replace('\\', '/') + "/";
        // ResourceHttpRequestHandler retains native GET/HEAD, conditional requests and byte ranges.
        registry.addResourceHandler("/uploads/public/*")
                .addResourceLocations(location)
                .setCacheControl(CacheControl.noCache().cachePublic())
                .resourceChain(false)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource resolveResourceInternal(HttpServletRequest request, String resourcePath,
                            List<? extends Resource> locations, ResourceResolverChain chain) {
                        String filename;
                        try { filename = org.springframework.web.util.UriUtils.decode(resourcePath, java.nio.charset.StandardCharsets.UTF_8); }
                        catch (IllegalArgumentException invalid) { return null; }
                        String path = publicMediaVisibility.aliasPath(filename);
                        return path == null ? null : super.resolveResourceInternal(request, path, locations, chain);
                    }
                });
        registry.addResourceHandler("/uploads/**")
                .addResourceLocations(location)
                .resourceChain(false)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource resolveResourceInternal(HttpServletRequest request, String resourcePath,
                            List<? extends Resource> locations, ResourceResolverChain chain) {
                        Object checked = request == null ? null : request.getAttribute(MEDIA_ACCESS_ATTRIBUTE);
                        boolean visible = checked instanceof MediaAccess access && access.path().equals(resourcePath)
                                ? access.visible() : publicMediaVisibility.visible(resourcePath);
                        if (!visible) return null;
                        return super.resolveResourceInternal(request, resourcePath, locations, chain);
                    }
                });
    }
}
