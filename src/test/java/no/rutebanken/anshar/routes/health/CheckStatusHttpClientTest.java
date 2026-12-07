package no.rutebanken.anshar.routes.health;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.http.HttpHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CheckStatusHttpClientTest {

    private static final String RESPONSE = "<Siri><CheckStatusResponse><Status>true</Status><ProducerRef>Départ</ProducerRef></CheckStatusResponse></Siri>";

    private final CheckStatusHttpClient client = new CheckStatusHttpClient(Duration.ofSeconds(10));
    private HttpServer server;
    private ExecutorService serverExecutor;
    private final CountDownLatch releaseHangingProducer = new CountDownLatch(1);
    private final AtomicInteger unavailableHits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicReference<String> receivedContentType = new AtomicReference<>();
    private final AtomicReference<String> receivedCustomHeader = new AtomicReference<>();
    private final AtomicReference<String> receivedBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/plain", exchange -> {
            captureRequest(exchange);
            byte[] bytes = RESPONSE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, "text/xml; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/gzip", exchange -> {
            captureRequest(exchange);
            byte[] bytes = gzip(RESPONSE.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, "text/xml; charset=utf-8");
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_ENCODING, "gzip");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.createContext("/hanging", exchange -> {
            try {
                releaseHangingProducer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.createContext("/unavailable", exchange -> {
            unavailableHits.incrementAndGet();
            exchange.getResponseHeaders().add(HttpHeaders.RETRY_AFTER, "60");
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add(HttpHeaders.LOCATION, "/redirect-target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-target", exchange -> {
            redirectTargetHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.start();
    }

    @AfterEach
    void stopServer() throws IOException {
        client.close();
        releaseHangingProducer.countDown();
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    private void captureRequest(HttpExchange exchange) throws IOException {
        receivedContentType.set(exchange.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
        receivedCustomHeader.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
        receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static byte[] gzip(byte[] in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(in);
        }
        return out.toByteArray();
    }

    private String url(String path) {
        return "http://localhost:" + server.getAddress().getPort() + path;
    }

    @Test
    void plainResponse() throws IOException {
        CheckStatusHttpClient.Response response = client.post(url("/plain"), "text/xml; charset=utf-8", null, "<request/>");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(RESPONSE);
    }

    @Test
    void gzipResponseIsDecompressed() throws IOException {
        CheckStatusHttpClient.Response response = client.post(url("/gzip"), "text/xml; charset=utf-8", null, "<request/>");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(RESPONSE);
    }

    @Test
    void requestCarriesSubscriptionContentTypeHeadersAndBody() throws IOException {
        client.post(url("/plain"), "application/soap+xml", Map.of("X-Api-Key", "secret"), "<request>é</request>");

        assertThat(receivedContentType.get()).isEqualTo("application/soap+xml");
        assertThat(receivedCustomHeader.get()).isEqualTo("secret");
        assertThat(receivedBody.get()).isEqualTo("<request>é</request>");
    }

    @Test
    void missingContentTypeFallsBackToDefault() throws IOException {
        client.post(url("/plain"), null, null, "<request/>");

        assertThat(receivedContentType.get()).isEqualTo("text/xml; charset=UTF-8");
    }

    @Test
    void hangingProducerTimesOut() throws IOException {
        try (CheckStatusHttpClient shortTimeoutClient = new CheckStatusHttpClient(Duration.ofMillis(300))) {
            assertThatThrownBy(() -> shortTimeoutClient.post(url("/hanging"), "text/xml", null, "<request/>"))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void errorStatusIsReturnedWithoutRetry() throws IOException {
        CheckStatusHttpClient.Response response = client.post(url("/unavailable"), "text/xml", null, "<request/>");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(unavailableHits.get()).isEqualTo(1);
    }

    @Test
    void redirectIsNotFollowed() throws IOException {
        CheckStatusHttpClient.Response response = client.post(url("/redirect"), "text/xml", null, "<request/>");

        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(redirectTargetHits.get()).isZero();
    }
}
