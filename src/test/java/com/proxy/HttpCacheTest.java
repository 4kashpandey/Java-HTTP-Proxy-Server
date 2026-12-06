package com.proxy;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HttpCacheTest {

    @Test
    void ttlExpirationRemovesUnvalidatedEntry() {
        HttpCache cache = new HttpCache(10, 100);
        long t0 = 1_000_000L;
        cache.put("http://test.com/item1", new HttpCache.CacheEntry(
                200, "OK", Map.of(), "Payload1".getBytes(StandardCharsets.UTF_8),
                null, null, 100L, false, t0
        ));

        assertEquals(HttpCache.LookupStatus.HIT, cache.lookup("http://test.com/item1", false, t0 + 50).status());
        assertEquals(HttpCache.LookupStatus.MISS, cache.lookup("http://test.com/item1", false, t0 + 150).status());
        assertEquals(0, cache.size());
        assertEquals(1, cache.getCacheExpirations());
        assertEquals(1, cache.getCacheHits());
        assertEquals(1, cache.getCacheMisses());
    }

    @Test
    void lruEvictsLeastRecentlyUsedAndTracksEvictions() {
        HttpCache cache = new HttpCache(2, 60_000);
        cache.put("http://test.com/a", "A".getBytes(StandardCharsets.UTF_8));
        cache.put("http://test.com/b", "B".getBytes(StandardCharsets.UTF_8));

        // Access 'a' so 'b' becomes the least recently used entry
        assertNotNull(cache.get("http://test.com/a"));

        cache.put("http://test.com/c", "C".getBytes(StandardCharsets.UTF_8));

        assertNotNull(cache.get("http://test.com/a"));
        assertNull(cache.get("http://test.com/b"));
        assertNotNull(cache.get("http://test.com/c"));
        assertEquals(2, cache.size());
        assertEquals(1, cache.getCacheEvictions());
    }

    @Test
    void zeroCapacityDisablesCaching() {
        HttpCache cache = new HttpCache(0, 60_000);
        cache.put("http://test.com/a", "A".getBytes(StandardCharsets.UTF_8));
        assertNull(cache.get("http://test.com/a"));
        assertEquals(0, cache.size());
        assertEquals(1, cache.getCacheMisses());
    }

    @Test
    void expiredEntryWithValidatorReturnsRevalidateAndCanBeRefreshed() {
        HttpCache cache = new HttpCache(10, 60_000);
        long t0 = 10_000L;
        cache.put("http://test.com/etag", new HttpCache.CacheEntry(
                200, "OK", Map.of("Content-Length", List.of("5")),
                "Hello".getBytes(StandardCharsets.UTF_8),
                "\"v1\"", null, 50L, false, t0
        ));

        HttpCache.LookupResult expired = cache.lookup("http://test.com/etag", false, t0 + 100);
        assertEquals(HttpCache.LookupStatus.REVALIDATE, expired.status());
        assertEquals("\"v1\"", expired.entry().getETag());

        CachePolicy.ResponseDecision refreshDecision =
                new CachePolicy.ResponseDecision(true, 5_000L, false, "\"v2\"", null);
        HttpCache.CacheEntry refreshed = cache.refreshAfterRevalidation(
                "http://test.com/etag",
                Map.of("Content-Length", List.of("0"), "Cache-Control", List.of("max-age=5")),
                refreshDecision,
                t0 + 100
        );

        assertNotNull(refreshed);
        assertEquals("\"v2\"", refreshed.getETag());
        // 304's Content-Length: 0 must not clobber the cached body's Content-Length: 5
        assertEquals(List.of("5"), refreshed.getHeaders().get("Content-Length"));
        assertEquals(HttpCache.LookupStatus.HIT, cache.lookup("http://test.com/etag", false, t0 + 200).status());
        assertEquals(1, cache.getCacheRevalidations());
    }

    @Test
    void concurrentGetsAndPutsDoNotCorruptLinkedHashMap() throws Exception {
        HttpCache cache = new HttpCache(16, 60_000);
        int threads = 32;
        int iterationsPerThread = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int workerId = t;
            tasks.add(() -> {
                for (int i = 0; i < iterationsPerThread; i++) {
                    String key = "http://example.com/item/" + ((workerId + i) % 32);
                    if (i % 3 == 0) {
                        cache.put(key, ("val-" + workerId + "-" + i).getBytes(StandardCharsets.UTF_8));
                    } else {
                        cache.get(key);
                    }
                }
                return null;
            });
        }

        List<Future<Void>> futures = pool.invokeAll(tasks, 15, TimeUnit.SECONDS);
        pool.shutdown();
        for (Future<Void> f : futures) {
            f.get(); // Fails if any ConcurrentModificationException or NullPointerException occurred
        }

        assertTrue(cache.size() <= 16);
        assertTrue(cache.getTotalBytes() > 0);
        assertTrue(cache.getCacheHits() + cache.getCacheMisses() > 0);
    }
}
