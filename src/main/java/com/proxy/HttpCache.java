package com.proxy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe in-memory HTTP response cache with LRU eviction, per-entry TTL,
 * and conditional validator retention (ETag / Last-Modified).
 *
 * <p>Because {@link LinkedHashMap} configured with {@code accessOrder = true} mutates its
 * internal doubly-linked list on every {@code get()}, all lookups acquire the exclusive
 * write lock, while non-mutating inspections ({@link #size()}, {@link #getTotalBytes()})
 * use the shared read lock.</p>
 */
public class HttpCache {

    public static final class CacheEntry {
        private final int statusCode;
        private final String reasonPhrase;
        private final Map<String, List<String>> headers;
        private final byte[] body;
        private final String eTag;
        private final String lastModified;
        private final long createdAtMillis;
        private final long ttlMillis;
        private final boolean mustRevalidate;

        public CacheEntry(
                int statusCode,
                String reasonPhrase,
                Map<String, List<String>> headers,
                byte[] body,
                String eTag,
                String lastModified,
                long ttlMillis,
                boolean mustRevalidate,
                long createdAtMillis
        ) {
            this.statusCode = statusCode;
            this.reasonPhrase = reasonPhrase != null ? reasonPhrase : "";
            this.headers = copyHeaders(headers);
            this.body = body != null ? body : new byte[0];
            this.eTag = eTag;
            this.lastModified = lastModified;
            this.ttlMillis = Math.max(0L, ttlMillis);
            this.mustRevalidate = mustRevalidate;
            this.createdAtMillis = createdAtMillis;
        }

        public CacheEntry(byte[] body, long ttlMillis) {
            this(200, "OK", Map.of(), body, null, null, ttlMillis, false, System.currentTimeMillis());
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getReasonPhrase() {
            return reasonPhrase;
        }

        public Map<String, List<String>> getHeaders() {
            return headers;
        }

        public byte[] getBody() {
            return body;
        }

        public String getETag() {
            return eTag;
        }

        public String getLastModified() {
            return lastModified;
        }

        public long getCreatedAtMillis() {
            return createdAtMillis;
        }

        public long getTtlMillis() {
            return ttlMillis;
        }

        public boolean isMustRevalidate() {
            return mustRevalidate;
        }

        public boolean hasValidator() {
            return (eTag != null && !eTag.isBlank()) || (lastModified != null && !lastModified.isBlank());
        }

        public boolean isExpired() {
            return isExpired(System.currentTimeMillis());
        }

        public boolean isExpired(long nowMillis) {
            if (ttlMillis <= 0L) {
                return true;
            }
            return nowMillis - createdAtMillis >= ttlMillis;
        }

        private static Map<String, List<String>> copyHeaders(Map<String, List<String>> source) {
            if (source == null || source.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, List<String>> copy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (Map.Entry<String, List<String>> entry : source.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    copy.put(entry.getKey(), List.copyOf(entry.getValue()));
                }
            }
            return Collections.unmodifiableMap(copy);
        }
    }

    public enum LookupStatus {
        HIT,
        REVALIDATE,
        MISS
    }

    public record LookupResult(LookupStatus status, CacheEntry entry) {
        public static LookupResult hit(CacheEntry entry) {
            return new LookupResult(LookupStatus.HIT, entry);
        }

        public static LookupResult revalidate(CacheEntry entry) {
            return new LookupResult(LookupStatus.REVALIDATE, entry);
        }

        public static LookupResult miss() {
            return new LookupResult(LookupStatus.MISS, null);
        }
    }

    private final int maxCapacity;
    private final long defaultTtlMillis;
    private final Map<String, CacheEntry> cacheMap;

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock.ReadLock readLock = lock.readLock();
    private final ReentrantReadWriteLock.WriteLock writeLock = lock.writeLock();

    private final AtomicLong cacheHits = new AtomicLong(0);
    private final AtomicLong cacheMisses = new AtomicLong(0);
    private final AtomicLong cacheEvictions = new AtomicLong(0);
    private final AtomicLong cacheExpirations = new AtomicLong(0);
    private final AtomicLong cacheRevalidations = new AtomicLong(0);
    private long totalBytes = 0L;

    public HttpCache(int maxCapacity, long defaultTtlMillis) {
        if (maxCapacity < 0) {
            throw new IllegalArgumentException("maxCapacity must be >= 0");
        }
        if (defaultTtlMillis < 0) {
            throw new IllegalArgumentException("defaultTtlMillis must be >= 0");
        }
        this.maxCapacity = maxCapacity;
        this.defaultTtlMillis = defaultTtlMillis;
        int initialCapacity = Math.max(16, maxCapacity);
        this.cacheMap = new LinkedHashMap<>(initialCapacity, 0.75f, true);
    }

    public HttpCache() {
        this(ProxyConfig.DEFAULT_CACHE_CAPACITY, ProxyConfig.DEFAULT_TTL_MILLIS);
    }

    /**
     * Convenience lookup returning cached body bytes when fresh, or {@code null} on miss/expiration.
     */
    public byte[] get(String uri) {
        LookupResult result = lookup(uri, false, System.currentTimeMillis());
        return result.status() == LookupStatus.HIT ? result.entry().getBody() : null;
    }

    public LookupResult lookup(String uri, boolean forceRevalidate) {
        return lookup(uri, forceRevalidate, System.currentTimeMillis());
    }

    public LookupResult lookup(String uri, boolean forceRevalidate, long nowMillis) {
        if (maxCapacity == 0 || uri == null) {
            cacheMisses.incrementAndGet();
            return LookupResult.miss();
        }

        // Write lock required because access-ordered LinkedHashMap.get() mutates internal links.
        writeLock.lock();
        try {
            CacheEntry entry = cacheMap.get(uri);
            if (entry == null) {
                cacheMisses.incrementAndGet();
                return LookupResult.miss();
            }

            if (forceRevalidate || entry.isExpired(nowMillis)) {
                if (entry.hasValidator()) {
                    return LookupResult.revalidate(entry);
                }
                removeEntryLocked(uri);
                cacheExpirations.incrementAndGet();
                cacheMisses.incrementAndGet();
                return LookupResult.miss();
            }

            cacheHits.incrementAndGet();
            return LookupResult.hit(entry);
        } finally {
            writeLock.unlock();
        }
    }

    public void put(String uri, byte[] body) {
        put(uri, body, defaultTtlMillis);
    }

    public void put(String uri, byte[] body, long ttlMillis) {
        put(uri, new CacheEntry(200, "OK", Map.of(), body, null, null, ttlMillis, false, System.currentTimeMillis()));
    }

    public void put(String uri, CacheEntry entry) {
        if (maxCapacity == 0 || uri == null || entry == null) {
            return;
        }
        writeLock.lock();
        try {
            CacheEntry previous = cacheMap.put(uri, entry);
            if (previous != null) {
                totalBytes -= previous.getBody().length;
            }
            totalBytes += entry.getBody().length;

            while (cacheMap.size() > maxCapacity) {
                String eldestKey = cacheMap.keySet().iterator().next();
                removeEntryLocked(eldestKey);
                cacheEvictions.incrementAndGet();
            }
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Refreshes an existing entry after a 304 Not Modified response from upstream.
     */
    public CacheEntry refreshAfterRevalidation(
            String uri,
            Map<String, List<String>> updatedHeaders,
            CachePolicy.ResponseDecision decision,
            long nowMillis
    ) {
        writeLock.lock();
        try {
            CacheEntry existing = cacheMap.get(uri);
            if (existing == null) {
                return null;
            }
            Map<String, List<String>> mergedHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            mergedHeaders.putAll(existing.getHeaders());
            if (updatedHeaders != null) {
                for (Map.Entry<String, List<String>> h : updatedHeaders.entrySet()) {
                    String headerName = h.getKey();
                    if (headerName != null && h.getValue() != null && !"content-length".equalsIgnoreCase(headerName)) {
                        mergedHeaders.put(headerName, h.getValue());
                    }
                }
            }

            String eTag = decision.eTag() != null ? decision.eTag() : existing.getETag();
            String lastModified = decision.lastModified() != null ? decision.lastModified() : existing.getLastModified();
            CacheEntry refreshed = new CacheEntry(
                    existing.getStatusCode(),
                    existing.getReasonPhrase(),
                    mergedHeaders,
                    existing.getBody(),
                    eTag,
                    lastModified,
                    decision.ttlMillis(),
                    decision.mustRevalidate(),
                    nowMillis
            );
            cacheMap.put(uri, refreshed);
            cacheRevalidations.incrementAndGet();
            cacheHits.incrementAndGet();
            return refreshed;
        } finally {
            writeLock.unlock();
        }
    }

    public void recordMiss() {
        cacheMisses.incrementAndGet();
    }

    public void remove(String uri) {
        if (uri == null) {
            return;
        }
        writeLock.lock();
        try {
            removeEntryLocked(uri);
        } finally {
            writeLock.unlock();
        }
    }

    private void removeEntryLocked(String key) {
        CacheEntry removed = cacheMap.remove(key);
        if (removed != null) {
            totalBytes -= removed.getBody().length;
        }
    }

    public int size() {
        readLock.lock();
        try {
            return cacheMap.size();
        } finally {
            readLock.unlock();
        }
    }

    public long getTotalBytes() {
        readLock.lock();
        try {
            return totalBytes;
        } finally {
            readLock.unlock();
        }
    }

    public void clear() {
        writeLock.lock();
        try {
            cacheMap.clear();
            totalBytes = 0L;
        } finally {
            writeLock.unlock();
        }
    }

    public int getMaxCapacity() {
        return maxCapacity;
    }

    public long getDefaultTtlMillis() {
        return defaultTtlMillis;
    }

    public long getCacheHits() {
        return cacheHits.get();
    }

    public long getCacheMisses() {
        return cacheMisses.get();
    }

    public long getCacheEvictions() {
        return cacheEvictions.get();
    }

    public long getCacheExpirations() {
        return cacheExpirations.get();
    }

    public long getCacheRevalidations() {
        return cacheRevalidations.get();
    }

    public double getHitRatio() {
        long hits = cacheHits.get();
        long misses = cacheMisses.get();
        long total = hits + misses;
        return total == 0 ? 0.0 : (double) hits / total;
    }
}
