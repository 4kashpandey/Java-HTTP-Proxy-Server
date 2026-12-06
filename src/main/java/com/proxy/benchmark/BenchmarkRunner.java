package com.proxy.benchmark;

import com.proxy.HttpCache;
import com.proxy.ProxyConfig;
import com.proxy.ProxyServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Automated latency and throughput benchmark comparing an uncached pass-through proxy
 * against the caching proxy under concurrent load.
 */
public class BenchmarkRunner {

    private static final int UPSTREAM_LATENCY_MS = 50;
    private static final int CONCURRENCY = 20;
    private static final int WARMUP_REQUESTS = 30;
    private static final int LOAD_REQUESTS = 200;

    public static void main(String[] args) throws Exception {
        ExecutorService upstreamExecutor = Executors.newFixedThreadPool(32);
        HttpServer upstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamServer.createContext("/test-endpoint", new UpstreamHandler());
        upstreamServer.setExecutor(upstreamExecutor);
        upstreamServer.start();

        int upstreamPort = upstreamServer.getAddress().getPort();
        String targetUrl = "http://127.0.0.1:" + upstreamPort + "/test-endpoint";

        // 1. Uncached proxy (capacity = 0)
        ProxyConfig uncachedConfig = ProxyConfig.builder()
                .port(0)
                .threadPoolSize(16)
                .cacheCapacity(0)
                .build();
        ProxyServer uncachedProxy = new ProxyServer(uncachedConfig);

        // 2. Cached proxy (capacity = 256, TTL = 60s)
        ProxyConfig cachedConfig = ProxyConfig.builder()
                .port(0)
                .threadPoolSize(16)
                .cacheCapacity(256)
                .defaultTtlMillis(60_000L)
                .build();
        ProxyServer cachedProxy = new ProxyServer(cachedConfig);

        try {
            uncachedProxy.startAsync();
            cachedProxy.startAsync();

            System.out.println("==================================================================");
            System.out.println("  JAVA HTTP PROXY BENCHMARK (JDK " + System.getProperty("java.version") + ")");
            System.out.println("  Upstream simulated latency: " + UPSTREAM_LATENCY_MS + " ms | Concurrency: " + CONCURRENCY);
            System.out.println("==================================================================");

            // Warm-up JVM & pools
            runConcurrentLoad(targetUrl, cachedProxy.getPort(), WARMUP_REQUESTS, 8);
            cachedProxy.getCache().clear();

            // Miss vs Hit single-request latency
            long startMiss = System.nanoTime();
            byte[] missBody = fetchViaProxy(targetUrl, cachedProxy.getPort());
            double missMs = (System.nanoTime() - startMiss) / 1_000_000.0;

            int hitSamples = 50;
            double[] hitLatenciesMs = new double[hitSamples];
            for (int i = 0; i < hitSamples; i++) {
                long startHit = System.nanoTime();
                fetchViaProxy(targetUrl, cachedProxy.getPort());
                hitLatenciesMs[i] = (System.nanoTime() - startHit) / 1_000_000.0;
            }
            Arrays.sort(hitLatenciesMs);
            double avgHitMs = Arrays.stream(hitLatenciesMs).average().orElse(0.0);
            double p95HitMs = hitLatenciesMs[(int) (hitSamples * 0.95) - 1];

            // Concurrent comparison: Uncached vs Cached
            LoadResult uncachedResult = runConcurrentLoad(targetUrl, uncachedProxy.getPort(), LOAD_REQUESTS, CONCURRENCY);
            LoadResult cachedResult = runConcurrentLoad(targetUrl, cachedProxy.getPort(), LOAD_REQUESTS, CONCURRENCY);

            HttpCache cache = cachedProxy.getCache();
            System.out.printf(Locale.ROOT, "Miss Latency (1st req)       : %.2f ms (%d bytes)%n",
                    missMs, missBody != null ? missBody.length : 0);
            System.out.printf(Locale.ROOT, "Hit Latency (avg / p95)      : %.2f ms / %.2f ms%n",
                    avgHitMs, p95HitMs);
            System.out.println("------------------------------------------------------------------");
            System.out.printf(Locale.ROOT, "Uncached Proxy (%d reqs)    : %d/%d ok | %.2f req/s | avg %.2f ms%n",
                    LOAD_REQUESTS, uncachedResult.successes, LOAD_REQUESTS, uncachedResult.rps, uncachedResult.avgMs);
            System.out.printf(Locale.ROOT, "Cached Proxy   (%d reqs)    : %d/%d ok | %.2f req/s | avg %.2f ms%n",
                    LOAD_REQUESTS, cachedResult.successes, LOAD_REQUESTS, cachedResult.rps, cachedResult.avgMs);
            System.out.printf(Locale.ROOT, "Throughput Speedup           : %.2fx%n",
                    uncachedResult.rps > 0 ? cachedResult.rps / uncachedResult.rps : 0.0);
            System.out.printf(Locale.ROOT, "Cache Stats                  : hits=%d, misses=%d, ratio=%.2f%%%n",
                    cache.getCacheHits(), cache.getCacheMisses(), cache.getHitRatio() * 100.0);
            System.out.println("==================================================================");
        } finally {
            cachedProxy.stop();
            uncachedProxy.stop();
            upstreamServer.stop(0);
            upstreamExecutor.shutdownNow();
        }
    }

    private record LoadResult(int successes, double rps, double avgMs) {
    }

    private static LoadResult runConcurrentLoad(String targetUrl, int proxyPort, int totalRequests, int concurrency)
            throws InterruptedException {
        ExecutorService clientPool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch latch = new CountDownLatch(totalRequests);
        AtomicInteger successes = new AtomicInteger(0);
        long[] latenciesNs = new long[totalRequests];

        long startNs = System.nanoTime();
        for (int i = 0; i < totalRequests; i++) {
            final int idx = i;
            clientPool.submit(() -> {
                long reqStart = System.nanoTime();
                try {
                    byte[] res = fetchViaProxy(targetUrl, proxyPort);
                    if (res != null && res.length > 0) {
                        successes.incrementAndGet();
                    }
                } finally {
                    latenciesNs[idx] = System.nanoTime() - reqStart;
                    latch.countDown();
                }
            });
        }
        latch.await(30, TimeUnit.SECONDS);
        long elapsedNs = System.nanoTime() - startNs;
        clientPool.shutdownNow();

        double elapsedSec = elapsedNs / 1_000_000_000.0;
        double rps = elapsedSec > 0 ? successes.get() / elapsedSec : 0.0;
        double avgMs = Arrays.stream(latenciesNs).average().orElse(0.0) / 1_000_000.0;
        return new LoadResult(successes.get(), rps, avgMs);
    }

    private static byte[] fetchViaProxy(String targetUrl, int proxyPort) {
        HttpURLConnection conn = null;
        try {
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxyPort));
            conn = (HttpURLConnection) URI.create(targetUrl).toURL().openConnection(proxy);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static final class UpstreamHandler implements HttpHandler {
        private static final byte[] PAYLOAD =
                "Hello World - Caching Proxy Test Payload!".getBytes(StandardCharsets.UTF_8);

        @Override
        public void handle(HttpExchange exchange) {
            try {
                Thread.sleep(UPSTREAM_LATENCY_MS);
                exchange.getResponseHeaders().add("Cache-Control", "public, max-age=60");
                exchange.sendResponseHeaders(200, PAYLOAD.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(PAYLOAD);
                }
            } catch (Exception e) {
                exchange.close();
            }
        }
    }
}
