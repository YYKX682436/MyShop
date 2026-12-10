package com.myshop.openapi;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@Component
public class CallbackDestination {
    public void validate(String url) {
        if (url != null) resolve(url);
    }

    record Target(URI uri, InetAddress[] addresses) implements DnsResolver {
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!uri.getHost().equalsIgnoreCase(host)) throw new UnknownHostException();
            return addresses.clone();
        }

        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            resolve(host);
            return host;
        }
    }

    Target resolve(String url) {
        try {
            URI uri = URI.create(url);
            boolean https = "https".equalsIgnoreCase(uri.getScheme());
            if ((!https && !"http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || uri.getHost().contains("%")
                    || (uri.getPort() != -1 && uri.getPort() != (https ? 443 : 80)))
                throw new IllegalArgumentException();
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            for (InetAddress ip : addresses)
                if (!isPublic(ip)) throw new IllegalArgumentException();
            return new Target(uri, addresses);
        } catch (IllegalArgumentException | UnknownHostException ex) {
            throw MerchantCredentials.bad("回调地址必须指向公网 HTTP/HTTPS 标准端口");
        }
    }

    static boolean isPublic(InetAddress ip) {
        byte[] b = ip.getAddress();
        int a = b[0] & 255, n = b[1] & 255, c = b[2] & 255;
        if (b.length == 16) {
            // Global unicast only, excluding transition, protocol and documentation prefixes.
            return (a & 224) == 32
                    && !(a == 32 && (n == 2 || n == 1 && (c < 2 || c == 13 && b[3] == (byte) 184)))
                    && !(a == 63 && (n & 240) == 240);
        }
        return a != 0
                && a != 10
                && a != 127
                && a < 224
                && !(a == 100 && n >= 64 && n <= 127)
                && !(a == 169 && n == 254)
                && !(a == 172 && n >= 16 && n <= 31)
                && !(a == 192 && (n == 168 || n == 0 || n == 88 && c == 99))
                && !(a == 198 && (n == 18 || n == 19 || n == 51 && c == 100))
                && !(a == 203 && n == 0 && c == 113);
    }

    public void send(String url, Map<String, String> headers, byte[] body) throws IOException {
        Target target = resolve(url);
        Timeout timeout = Timeout.ofSeconds(4);
        var manager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(target)
                        .setDefaultConnectionConfig(
                                ConnectionConfig.custom()
                                        .setConnectTimeout(timeout)
                                        .setSocketTimeout(timeout)
                                        .build())
                        .build();
        try (var client =
                HttpClients.custom()
                        .setConnectionManager(manager)
                        .disableRedirectHandling()
                        .disableAutomaticRetries()
                        .disableContentCompression()
                        .setDefaultRequestConfig(
                                RequestConfig.custom().setResponseTimeout(timeout).build())
                        .build()) {
            HttpPost post = new HttpPost(target.uri());
            java.util.concurrent.CompletableFuture.delayedExecutor(
                            8, java.util.concurrent.TimeUnit.SECONDS)
                    .execute(post::cancel);
            headers.forEach(post::setHeader);
            post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
            // Close the exchange without consuming an arbitrarily large or streaming response.
            try (var response = client.executeOpen(null, post, null)) {
                if (response.getCode() != 200
                        || response.getEntity() == null
                        || !"ok"
                                .equalsIgnoreCase(
                                        new String(
                                                        response.getEntity()
                                                                .getContent()
                                                                .readNBytes(9),
                                                        StandardCharsets.UTF_8)
                                                .trim())) throw new IOException("回调未确认");
            }
        }
    }
}
