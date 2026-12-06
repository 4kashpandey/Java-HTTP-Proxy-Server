package com.proxy;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ProxyServerIntegrationTest {

    private HttpServer upstream;
    private ProxyServer proxy;
    private int upstreamPort;
    private int proxyPort;

    private final AtomicInteger cacheableHits = new AtomicInteger(0);
    private final AtomicInteger noStoreHits = new AtomicInteger(0);
    private final AtomicInteger errorHits = new AtomicInteger(0);
    private final AtomicInteger etagHits = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newFixedThreadPool(8));

        upstream.createContext("/cacheable", ex -> {
            int count = cacheableHits.incrementAndGet();
            byte[] body = ("cached-payload-" + count).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Cache-Control", "public, max-age=60");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        upstream.createContext("/no-store", ex -> {
            int count = noStoreHits.incrementAndGet();
            byte[] body = ("secret-" + count).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        upstream.createContext("/error", ex -> {
            int count = errorHits.incrementAndGet();
            byte[] body = ("err-" + count).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Cache-Control", "max-age=60");
            ex.sendResponseHeaders(500, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        upstream.createContext("/etag", ex -> {
            etagHits.incrementAndGet();
            String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
            if ("\"v1\"".equals(ifNoneMatch)) {
                ex.getResponseHeaders().add("Cache-Control", "max-age=60");
                ex.getResponseHeaders().add("ETag", "\"v1\"");
                ex.sendResponseHeaders(304, -1);
                ex.close();
                return;
            }
            byte[] body = "etag-body-v1".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Cache-Control", "no-cache");
            ex.getResponseHeaders().add("ETag", "\"v1\"");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        upstream.createContext("/large", ex -> {
            byte[] body = new byte[4096];
            for (int i = 0; i < body.length; i++) {
                body[i] = (byte) ('A' + (i % 26));
            }
            ex.getResponseHeaders().add("Cache-Control", "public, max-age=60");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        upstream.createContext("/echo-post", ex -> {
            byte[] reqBody = ex.getRequestBody().readAllBytes();
            byte[] resp = ("POST:" + new String(reqBody, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        upstream.createContext("/slow", ex -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
            }
            byte[] resp = "too-late".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        upstream.start();
        upstreamPort = upstream.getAddress().getPort();

        ProxyConfig config = ProxyConfig.builder()
                .port(0)
                .threadPoolSize(8)
                .cacheCapacity(32)
                .defaultTtlMillis(30_000L)
                .maxCacheableBytes(1024) // 1 KiB cap for streaming oversize test
                .connectTimeoutMillis(1_000)
                .readTimeoutMillis(350)
                .tunnelIdleTimeoutMillis(3_000)
                .build();
        proxy = new ProxyServer(config);
        proxy.startAsync();
        proxyPort = proxy.getPort();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    @Test
    void cachesCacheableGetResponsesAndSetsXCacheHeaders() throws Exception {
        String url = "http://127.0.0.1:" + upstreamPort + "/cacheable";

        HttpResponse first = getViaProxy(url);
        assertEquals(200, first.status());
        assertEquals("MISS", first.xCache());
        assertEquals("cached-payload-1", first.body());

        HttpResponse second = getViaProxy(url);
        assertEquals(200, second.status());
        assertEquals("HIT", second.xCache());
        assertEquals("cached-payload-1", second.body());
        assertEquals(1, cacheableHits.get());
    }

    @Test
    void respectsNoStoreAndDoesNotCacheErrors() throws Exception {
        String noStoreUrl = "http://127.0.0.1:" + upstreamPort + "/no-store";
        assertEquals("secret-1", getViaProxy(noStoreUrl).body());
        assertEquals("secret-2", getViaProxy(noStoreUrl).body());
        assertEquals(2, noStoreHits.get());

        String errorUrl = "http://127.0.0.1:" + upstreamPort + "/error";
        assertEquals(500, getViaProxy(errorUrl).status());
        assertEquals(500, getViaProxy(errorUrl).status());
        assertEquals(2, errorHits.get());
    }

    @Test
    void revalidatesETagWith304NotModified() throws Exception {
        String url = "http://127.0.0.1:" + upstreamPort + "/etag";

        HttpResponse first = getViaProxy(url);
        assertEquals(200, first.status());
        assertEquals("MISS", first.xCache());
        assertEquals("etag-body-v1", first.body());

        HttpResponse second = getViaProxy(url);
        assertEquals(200, second.status());
        assertEquals("REVALIDATED", second.xCache());
        assertEquals("etag-body-v1", second.body());
        assertEquals(2, etagHits.get());
        assertEquals(1, proxy.getCache().getCacheRevalidations());
    }

    @Test
    void streamsResponsesLargerThanMaxCacheableBytesWithoutCaching() throws Exception {
        String url = "http://127.0.0.1:" + upstreamPort + "/large";

        HttpResponse first = getViaProxy(url);
        assertEquals(200, first.status());
        assertEquals(4096, first.body().length());
        assertEquals(0, proxy.getCache().size());

        HttpResponse second = getViaProxy(url);
        assertEquals(200, second.status());
        assertEquals("MISS", second.xCache());
        assertEquals(4096, second.body().length());
    }

    @Test
    void forwardsOriginFormRequestWithHostHeader() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            OutputStream out = socket.getOutputStream();
            String rawReq = "GET /cacheable HTTP/1.1\r\nHost: 127.0.0.1:" + upstreamPort + "\r\n\r\n";
            out.write(rawReq.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.startsWith("HTTP/1.1 200 OK"), "Unexpected response: " + response);
            assertTrue(response.contains("cached-payload-1"));
        }
    }

    @Test
    void forwardsPostBodyWithoutCaching() throws Exception {
        Proxy javaProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + upstreamPort + "/echo-post")
                .toURL().openConnection(javaProxy);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write("payload-123".getBytes(StandardCharsets.UTF_8));
        }

        assertEquals(200, conn.getResponseCode());
        assertEquals("BYPASS", conn.getHeaderField("X-Cache"));
        String body = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("POST:payload-123", body);
    }

    @Test
    void supportsConnectRawTcpTunneling() throws Exception {
        try (ServerSocket echoServer = new ServerSocket(0)) {
            int echoPort = echoServer.getLocalPort();
            Thread echoThread = Thread.ofVirtual().start(() -> {
                try (Socket client = echoServer.accept();
                     InputStream in = client.getInputStream();
                     OutputStream out = client.getOutputStream()) {
                    byte[] buf = new byte[1024];
                    int n = in.read(buf);
                    if (n > 0) {
                        out.write(("ECHO:" + new String(buf, 0, n, StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Exception ignored) {
                }
            });

            try (Socket tunnelClient = new Socket("127.0.0.1", proxyPort)) {
                OutputStream out = tunnelClient.getOutputStream();
                InputStream in = tunnelClient.getInputStream();

                String connectReq = "CONNECT 127.0.0.1:" + echoPort + " HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + echoPort + "\r\n\r\n";
                out.write(connectReq.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.ISO_8859_1));
                String statusLine = reader.readLine();
                assertNotNull(statusLine);
                assertTrue(statusLine.startsWith("HTTP/1.1 200"), "Expected 200 Connection Established, got: " + statusLine);
                // Consume empty line terminating CONNECT response headers
                assertEquals("", reader.readLine());

                out.write("hello-tunnel".getBytes(StandardCharsets.UTF_8));
                out.flush();
                tunnelClient.shutdownOutput();

                String echoed = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertEquals("ECHO:hello-tunnel", echoed);
                assertEquals(1, proxy.getMetrics().getConnectTunnels());
            }
            echoThread.join(2000);
        }
    }

    @Test
    void returns502OnUnreachableUpstreamAnd504OnTimeout() throws Exception {
        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0)) {
            closedPort = tmp.getLocalPort();
        }

        HttpResponse unreachable = getViaProxy("http://127.0.0.1:" + closedPort + "/down");
        assertEquals(502, unreachable.status());

        HttpResponse timedOut = getViaProxy("http://127.0.0.1:" + upstreamPort + "/slow");
        assertEquals(504, timedOut.status());
        assertTrue(proxy.getMetrics().getUpstreamErrors() >= 2);
    }

    @Test
    void exposesStatsHealthDashboardAndJmxMBean() throws Exception {
        getViaProxy("http://127.0.0.1:" + upstreamPort + "/cacheable");
        getViaProxy("http://127.0.0.1:" + upstreamPort + "/cacheable");

        HttpResponse health = getDirect("/health");
        assertEquals(200, health.status());
        assertTrue(health.body().contains("\"UP\""));

        HttpResponse stats = getDirect("/stats");
        assertEquals(200, stats.status());
        assertTrue(stats.body().contains("\"hits\": 1"));
        assertTrue(stats.body().contains("\"misses\": 1"));

        HttpResponse dashboard = getDirect("/dashboard");
        assertEquals(200, dashboard.status());
        assertTrue(dashboard.body().contains("Java HTTP Proxy"));

        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        ObjectName name = new ObjectName("com.proxy:type=ProxyMetrics,port=" + proxyPort);
        assertTrue(mbs.isRegistered(name));
        assertEquals(1L, mbs.getAttribute(name, "CacheHits"));
    }

    private record HttpResponse(int status, String xCache, String body) {
    }

    private HttpResponse getViaProxy(String targetUrl) throws Exception {
        Proxy javaProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
        HttpURLConnection conn = (HttpURLConnection) URI.create(targetUrl).toURL().openConnection(javaProxy);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        return readHttpResponse(conn);
    }

    private HttpResponse getDirect(String path) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://127.0.0.1:" + proxyPort + path)
                .toURL().openConnection(Proxy.NO_PROXY);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        return readHttpResponse(conn);
    }

    private HttpResponse readHttpResponse(HttpURLConnection conn) throws Exception {
        int status = conn.getResponseCode();
        String xCache = conn.getHeaderField("X-Cache");
        InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String body = "";
        if (stream != null) {
            try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                in.transferTo(out);
                body = out.toString(StandardCharsets.UTF_8);
            }
        }
        conn.disconnect();
        return new HttpResponse(status, xCache, body);
    }
}
