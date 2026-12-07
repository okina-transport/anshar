package no.rutebanken.anshar.routes.health;

import jakarta.annotation.PreDestroy;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

@Component
class CheckStatusHttpClient implements AutoCloseable {

    record Response(int statusCode, String body) {}

    private final CloseableHttpClient httpClient;

    // Checks run sequentially on the scheduler thread: one unresponsive producer must not stall the others.
    // No automatic retry (default one waits Retry-After without limit) and no redirect, as with the former JDK client.
    CheckStatusHttpClient(@Value("${anshar.healthcheck.checkstatus.timeout:PT10S}") Duration timeout) {
        Timeout t = Timeout.of(timeout);
        this.httpClient = HttpClients.custom()
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(t)
                                .setSocketTimeout(t)
                                .build())
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(t)
                        .setResponseTimeout(t)
                        .build())
                .build();
    }

    // HttpClient 5 sends Accept-Encoding and decompresses gzip/deflate responses transparently
    Response post(String url, String contentType, Map<String, Object> customHeaders, String body) throws IOException {
        HttpPost post = new HttpPost(url);
        post.setEntity(new StringEntity(body, StandardCharsets.UTF_8));
        post.setHeader(HttpHeaders.CONTENT_TYPE, StringUtils.defaultIfBlank(contentType, ContentType.TEXT_XML.toString()));
        if (MapUtils.isNotEmpty(customHeaders)) {
            customHeaders.forEach((key, value) -> post.addHeader(key, value.toString()));
        }
        return httpClient.execute(post, response -> new Response(
                response.getCode(),
                response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8)));
    }

    @PreDestroy
    @Override
    public void close() throws IOException {
        httpClient.close();
    }
}
