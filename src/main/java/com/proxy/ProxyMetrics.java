package com.proxy;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe runtime metrics collector exported via JMX and {@code /stats}.
 */
public class ProxyMetrics implements ProxyMetricsMBean {

    private final HttpCache cache;
    private final long startedAtMillis;

    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong connectTunnels = new AtomicLong(0);
    private final AtomicLong upstreamErrors = new AtomicLong(0);
    private final AtomicLong bytesServedFromCache = new AtomicLong(0);
    private final AtomicLong bytesForwarded = new AtomicLong(0);

    public ProxyMetrics(HttpCache cache) {
        this.cache = cache;
        this.startedAtMillis = System.currentTimeMillis();
    }

    public void connectionOpened() {
        activeConnections.incrementAndGet();
    }

    public void connectionClosed() {
        activeConnections.decrementAndGet();
    }

    public void recordRequest() {
        totalRequests.incrementAndGet();
    }

    public void recordConnectTunnel() {
        connectTunnels.incrementAndGet();
    }

    public void recordUpstreamError() {
        upstreamErrors.incrementAndGet();
    }

    public void addBytesServedFromCache(long bytes) {
        if (bytes > 0) {
            bytesServedFromCache.addAndGet(bytes);
        }
    }

    public void addBytesForwarded(long bytes) {
        if (bytes > 0) {
            bytesForwarded.addAndGet(bytes);
        }
    }

    @Override
    public int getActiveConnections() {
        return activeConnections.get();
    }

    @Override
    public long getTotalRequests() {
        return totalRequests.get();
    }

    @Override
    public long getConnectTunnels() {
        return connectTunnels.get();
    }

    @Override
    public long getUpstreamErrors() {
        return upstreamErrors.get();
    }

    @Override
    public long getCacheHits() {
        return cache.getCacheHits();
    }

    @Override
    public long getCacheMisses() {
        return cache.getCacheMisses();
    }

    @Override
    public long getCacheEvictions() {
        return cache.getCacheEvictions();
    }

    @Override
    public long getCacheExpirations() {
        return cache.getCacheExpirations();
    }

    @Override
    public long getCacheRevalidations() {
        return cache.getCacheRevalidations();
    }

    @Override
    public double getCacheHitRatio() {
        return cache.getHitRatio();
    }

    @Override
    public int getCacheEntries() {
        return cache.size();
    }

    @Override
    public int getCacheCapacity() {
        return cache.getMaxCapacity();
    }

    @Override
    public long getCacheBytesUsed() {
        return cache.getTotalBytes();
    }

    @Override
    public long getBytesServedFromCache() {
        return bytesServedFromCache.get();
    }

    @Override
    public long getBytesForwarded() {
        return bytesForwarded.get();
    }

    @Override
    public long getUptimeMillis() {
        return System.currentTimeMillis() - startedAtMillis;
    }

    public String toJson() {
        return String.format(
                Locale.ROOT,
                """
                {
                  "uptimeMillis": %d,
                  "activeConnections": %d,
                  "totalRequests": %d,
                  "connectTunnels": %d,
                  "upstreamErrors": %d,
                  "bytesServedFromCache": %d,
                  "bytesForwarded": %d,
                  "cache": {
                    "entries": %d,
                    "capacity": %d,
                    "bytesUsed": %d,
                    "hits": %d,
                    "misses": %d,
                    "hitRatio": %.4f,
                    "evictions": %d,
                    "expirations": %d,
                    "revalidations": %d
                  }
                }
                """,
                getUptimeMillis(),
                getActiveConnections(),
                getTotalRequests(),
                getConnectTunnels(),
                getUpstreamErrors(),
                getBytesServedFromCache(),
                getBytesForwarded(),
                getCacheEntries(),
                getCacheCapacity(),
                getCacheBytesUsed(),
                getCacheHits(),
                getCacheMisses(),
                getCacheHitRatio(),
                getCacheEvictions(),
                getCacheExpirations(),
                getCacheRevalidations()
        );
    }

    public String toDashboardHtml() {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <title>HTTP Proxy Metrics</title>
                  <style>
                    body { font-family: system-ui, -apple-system, sans-serif; margin: 2rem auto; max-width: 900px; padding: 0 1rem; background: #0f172a; color: #e2e8f0; }
                    h1 { font-size: 1.5rem; margin-bottom: 0.25rem; }
                    p.sub { color: #94a3b8; margin-top: 0; font-size: 0.9rem; }
                    .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 1rem; margin-top: 1.5rem; }
                    .card { background: #1e293b; border: 1px solid #334155; border-radius: 8px; padding: 1rem; }
                    .label { font-size: 0.78rem; color: #94a3b8; text-transform: uppercase; letter-spacing: 0.04em; }
                    .value { font-size: 1.6rem; font-weight: 600; margin-top: 0.35rem; color: #38bdf8; }
                    .footer { margin-top: 1.5rem; font-size: 0.8rem; color: #64748b; }
                    a { color: #38bdf8; }
                  </style>
                </head>
                <body>
                  <h1>Java HTTP Proxy — Live Metrics</h1>
                  <p class="sub">Auto-refreshes every 2 seconds from <a href="/stats">/stats</a></p>
                  <div class="grid" id="cards"></div>
                  <div class="footer" id="updated">Loading...</div>
                  <script>
                    async function refresh() {
                      try {
                        const res = await fetch('/stats');
                        const d = await res.json();
                        const items = [
                          ['Active Connections', d.activeConnections],
                          ['Total Requests', d.totalRequests],
                          ['CONNECT Tunnels', d.connectTunnels],
                          ['Upstream Errors', d.upstreamErrors],
                          ['Cache Hit Ratio', (d.cache.hitRatio * 100).toFixed(1) + '%'],
                          ['Cache Hits / Misses', d.cache.hits + ' / ' + d.cache.misses],
                          ['Cache Entries', d.cache.entries + ' / ' + d.cache.capacity],
                          ['Cache Memory', (d.cache.bytesUsed / 1024).toFixed(1) + ' KiB'],
                          ['LRU Evictions', d.cache.evictions],
                          ['304 Revalidations', d.cache.revalidations],
                          ['Bytes From Cache', d.bytesServedFromCache],
                          ['Bytes Forwarded', d.bytesForwarded]
                        ];
                        document.getElementById('cards').innerHTML = items.map(([k, v]) =>
                          `<div class="card"><div class="label">${k}</div><div class="value">${v}</div></div>`
                        ).join('');
                        document.getElementById('updated').textContent = 'Uptime: ' + Math.round(d.uptimeMillis / 1000) + 's';
                      } catch (e) {
                        document.getElementById('updated').textContent = 'Failed to fetch /stats: ' + e.message;
                      }
                    }
                    refresh();
                    setInterval(refresh, 2000);
                  </script>
                </body>
                </html>
                """;
    }
}
