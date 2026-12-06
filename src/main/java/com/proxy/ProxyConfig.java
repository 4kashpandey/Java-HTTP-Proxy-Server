package com.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * Immutable runtime configuration for {@link ProxyServer}.
 * Precedence: CLI arguments &gt; environment variables &gt; properties file &gt; defaults.
 */
public final class ProxyConfig {

    public static final int DEFAULT_PORT = 8080;
    public static final int DEFAULT_THREAD_POOL_SIZE = 16;
    public static final int DEFAULT_CACHE_CAPACITY = 256;
    public static final long DEFAULT_TTL_MILLIS = 60_000L;
    public static final int DEFAULT_MAX_CACHEABLE_BYTES = 1_048_576; // 1 MiB
    public static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 5_000;
    public static final int DEFAULT_READ_TIMEOUT_MILLIS = 10_000;
    public static final int DEFAULT_TUNNEL_IDLE_TIMEOUT_MILLIS = 60_000;

    private final int port;
    private final int threadPoolSize;
    private final int cacheCapacity;
    private final long defaultTtlMillis;
    private final int maxCacheableBytes;
    private final int connectTimeoutMillis;
    private final int readTimeoutMillis;
    private final int tunnelIdleTimeoutMillis;

    private ProxyConfig(Builder builder) {
        if (builder.port < 0 || builder.port > 65535) {
            throw new IllegalArgumentException("Port must be between 0 and 65535, got: " + builder.port);
        }
        if (builder.threadPoolSize < 1) {
            throw new IllegalArgumentException("Thread pool size must be >= 1, got: " + builder.threadPoolSize);
        }
        if (builder.cacheCapacity < 0) {
            throw new IllegalArgumentException("Cache capacity must be >= 0, got: " + builder.cacheCapacity);
        }
        if (builder.defaultTtlMillis < 0) {
            throw new IllegalArgumentException("Default TTL must be >= 0, got: " + builder.defaultTtlMillis);
        }
        if (builder.maxCacheableBytes < 0) {
            throw new IllegalArgumentException("Max cacheable bytes must be >= 0, got: " + builder.maxCacheableBytes);
        }
        if (builder.connectTimeoutMillis < 0 || builder.readTimeoutMillis < 0 || builder.tunnelIdleTimeoutMillis < 0) {
            throw new IllegalArgumentException("Timeouts must be >= 0");
        }

        this.port = builder.port;
        this.threadPoolSize = builder.threadPoolSize;
        this.cacheCapacity = builder.cacheCapacity;
        this.defaultTtlMillis = builder.defaultTtlMillis;
        this.maxCacheableBytes = builder.maxCacheableBytes;
        this.connectTimeoutMillis = builder.connectTimeoutMillis;
        this.readTimeoutMillis = builder.readTimeoutMillis;
        this.tunnelIdleTimeoutMillis = builder.tunnelIdleTimeoutMillis;
    }

    public static ProxyConfig defaults() {
        return new Builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static ProxyConfig fromArgs(String[] args) throws IOException {
        return fromArgs(args, System.getenv());
    }

    static ProxyConfig fromArgs(String[] args, Map<String, String> env) throws IOException {
        Builder builder = new Builder();

        String configPath = env.get("PROXY_CONFIG");
        for (int i = 0; i < args.length; i++) {
            if ("--config".equals(args[i]) && i + 1 < args.length) {
                configPath = args[i + 1];
                break;
            }
        }
        if (configPath != null && !configPath.isBlank()) {
            applyProperties(builder, Path.of(configPath));
        }

        applyEnvironment(builder, env);
        applyCliArgs(builder, args);
        return builder.build();
    }

    private static void applyProperties(Builder builder, Path path) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
        }
        if (props.containsKey("proxy.port")) {
            builder.port(parseInt(props.getProperty("proxy.port"), "proxy.port"));
        }
        if (props.containsKey("proxy.threads")) {
            builder.threadPoolSize(parseInt(props.getProperty("proxy.threads"), "proxy.threads"));
        }
        if (props.containsKey("proxy.cache.capacity")) {
            builder.cacheCapacity(parseInt(props.getProperty("proxy.cache.capacity"), "proxy.cache.capacity"));
        }
        if (props.containsKey("proxy.cache.ttlMillis")) {
            builder.defaultTtlMillis(parseLong(props.getProperty("proxy.cache.ttlMillis"), "proxy.cache.ttlMillis"));
        }
        if (props.containsKey("proxy.cache.maxEntryBytes")) {
            builder.maxCacheableBytes(parseInt(props.getProperty("proxy.cache.maxEntryBytes"), "proxy.cache.maxEntryBytes"));
        }
        if (props.containsKey("proxy.connectTimeoutMillis")) {
            builder.connectTimeoutMillis(parseInt(props.getProperty("proxy.connectTimeoutMillis"), "proxy.connectTimeoutMillis"));
        }
        if (props.containsKey("proxy.readTimeoutMillis")) {
            builder.readTimeoutMillis(parseInt(props.getProperty("proxy.readTimeoutMillis"), "proxy.readTimeoutMillis"));
        }
        if (props.containsKey("proxy.tunnelIdleTimeoutMillis")) {
            builder.tunnelIdleTimeoutMillis(parseInt(props.getProperty("proxy.tunnelIdleTimeoutMillis"), "proxy.tunnelIdleTimeoutMillis"));
        }
    }

    private static void applyEnvironment(Builder builder, Map<String, String> env) {
        if (env.containsKey("PROXY_PORT")) {
            builder.port(parseInt(env.get("PROXY_PORT"), "PROXY_PORT"));
        }
        if (env.containsKey("PROXY_THREADS")) {
            builder.threadPoolSize(parseInt(env.get("PROXY_THREADS"), "PROXY_THREADS"));
        }
        if (env.containsKey("PROXY_CACHE_SIZE")) {
            builder.cacheCapacity(parseInt(env.get("PROXY_CACHE_SIZE"), "PROXY_CACHE_SIZE"));
        }
        if (env.containsKey("PROXY_CACHE_TTL_MS")) {
            builder.defaultTtlMillis(parseLong(env.get("PROXY_CACHE_TTL_MS"), "PROXY_CACHE_TTL_MS"));
        }
        if (env.containsKey("PROXY_MAX_CACHE_BYTES")) {
            builder.maxCacheableBytes(parseInt(env.get("PROXY_MAX_CACHE_BYTES"), "PROXY_MAX_CACHE_BYTES"));
        }
        if (env.containsKey("PROXY_CONNECT_TIMEOUT_MS")) {
            builder.connectTimeoutMillis(parseInt(env.get("PROXY_CONNECT_TIMEOUT_MS"), "PROXY_CONNECT_TIMEOUT_MS"));
        }
        if (env.containsKey("PROXY_READ_TIMEOUT_MS")) {
            builder.readTimeoutMillis(parseInt(env.get("PROXY_READ_TIMEOUT_MS"), "PROXY_READ_TIMEOUT_MS"));
        }
        if (env.containsKey("PROXY_TUNNEL_TIMEOUT_MS")) {
            builder.tunnelIdleTimeoutMillis(parseInt(env.get("PROXY_TUNNEL_TIMEOUT_MS"), "PROXY_TUNNEL_TIMEOUT_MS"));
        }
    }

    private static void applyCliArgs(Builder builder, String[] args) {
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("-")) {
                if (i == 0) {
                    builder.port(parseInt(arg, "port"));
                    continue;
                }
                throw new IllegalArgumentException("Unexpected positional argument: " + arg);
            }
            switch (arg) {
                case "--config" -> requireNext(args, ++i, arg);
                case "--port", "-p" -> builder.port(parseInt(requireNext(args, ++i, arg), arg));
                case "--threads", "-t" -> builder.threadPoolSize(parseInt(requireNext(args, ++i, arg), arg));
                case "--cache-size", "-c" -> builder.cacheCapacity(parseInt(requireNext(args, ++i, arg), arg));
                case "--ttl-ms" -> builder.defaultTtlMillis(parseLong(requireNext(args, ++i, arg), arg));
                case "--max-cache-bytes" -> builder.maxCacheableBytes(parseInt(requireNext(args, ++i, arg), arg));
                case "--connect-timeout-ms" -> builder.connectTimeoutMillis(parseInt(requireNext(args, ++i, arg), arg));
                case "--read-timeout-ms" -> builder.readTimeoutMillis(parseInt(requireNext(args, ++i, arg), arg));
                case "--tunnel-timeout-ms" -> builder.tunnelIdleTimeoutMillis(parseInt(requireNext(args, ++i, arg), arg));
                default -> throw new IllegalArgumentException("Unknown CLI option: " + arg);
            }
        }
    }

    private static String requireNext(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for option: " + flag);
        }
        return args[index];
    }

    private static int parseInt(String raw, String name) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + name + ": " + raw, e);
        }
    }

    private static long parseLong(String raw, String name) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid long for " + name + ": " + raw, e);
        }
    }

    public int getPort() {
        return port;
    }

    public int getThreadPoolSize() {
        return threadPoolSize;
    }

    public int getCacheCapacity() {
        return cacheCapacity;
    }

    public long getDefaultTtlMillis() {
        return defaultTtlMillis;
    }

    public int getMaxCacheableBytes() {
        return maxCacheableBytes;
    }

    public int getConnectTimeoutMillis() {
        return connectTimeoutMillis;
    }

    public int getReadTimeoutMillis() {
        return readTimeoutMillis;
    }

    public int getTunnelIdleTimeoutMillis() {
        return tunnelIdleTimeoutMillis;
    }

    public static String usage() {
        return """
                Usage: java -jar java-http-proxy-server.jar [PORT | OPTIONS]
                  -p, --port <port>                 Listening port (default: 8080)
                  -t, --threads <count>             Worker thread pool size (default: 16)
                  -c, --cache-size <entries>        Max LRU cache entries, 0 disables cache (default: 256)
                      --ttl-ms <millis>             Default TTL when upstream omits caching headers (default: 60000)
                      --max-cache-bytes <bytes>     Max response body size to cache (default: 1048576)
                      --connect-timeout-ms <millis> Upstream connect timeout (default: 5000)
                      --read-timeout-ms <millis>    Upstream/client HTTP read timeout (default: 10000)
                      --tunnel-timeout-ms <millis>  Idle timeout for CONNECT tunnels (default: 60000)
                      --config <path>               Load defaults from Java properties file
                  -h, --help                        Print this help message
                """;
    }

    public static final class Builder {
        private int port = DEFAULT_PORT;
        private int threadPoolSize = DEFAULT_THREAD_POOL_SIZE;
        private int cacheCapacity = DEFAULT_CACHE_CAPACITY;
        private long defaultTtlMillis = DEFAULT_TTL_MILLIS;
        private int maxCacheableBytes = DEFAULT_MAX_CACHEABLE_BYTES;
        private int connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MILLIS;
        private int readTimeoutMillis = DEFAULT_READ_TIMEOUT_MILLIS;
        private int tunnelIdleTimeoutMillis = DEFAULT_TUNNEL_IDLE_TIMEOUT_MILLIS;

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder threadPoolSize(int threadPoolSize) {
            this.threadPoolSize = threadPoolSize;
            return this;
        }

        public Builder cacheCapacity(int cacheCapacity) {
            this.cacheCapacity = cacheCapacity;
            return this;
        }

        public Builder defaultTtlMillis(long defaultTtlMillis) {
            this.defaultTtlMillis = defaultTtlMillis;
            return this;
        }

        public Builder maxCacheableBytes(int maxCacheableBytes) {
            this.maxCacheableBytes = maxCacheableBytes;
            return this;
        }

        public Builder connectTimeoutMillis(int connectTimeoutMillis) {
            this.connectTimeoutMillis = connectTimeoutMillis;
            return this;
        }

        public Builder readTimeoutMillis(int readTimeoutMillis) {
            this.readTimeoutMillis = readTimeoutMillis;
            return this;
        }

        public Builder tunnelIdleTimeoutMillis(int tunnelIdleTimeoutMillis) {
            this.tunnelIdleTimeoutMillis = tunnelIdleTimeoutMillis;
            return this;
        }

        public ProxyConfig build() {
            return new ProxyConfig(this);
        }
    }
}
