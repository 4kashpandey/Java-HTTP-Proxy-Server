package com.proxy;

/**
 * JMX MBean interface exposing live proxy and cache metrics.
 */
public interface ProxyMetricsMBean {

    int getActiveConnections();

    long getTotalRequests();

    long getConnectTunnels();

    long getUpstreamErrors();

    long getCacheHits();

    long getCacheMisses();

    long getCacheEvictions();

    long getCacheExpirations();

    long getCacheRevalidations();

    double getCacheHitRatio();

    int getCacheEntries();

    int getCacheCapacity();

    long getCacheBytesUsed();

    long getBytesServedFromCache();

    long getBytesForwarded();

    long getUptimeMillis();
}
