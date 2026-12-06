# Java HTTP Proxy Server

A concurrent HTTP/1.1 forward proxy with RFC-aware LRU/TTL caching, streaming response forwarding, and HTTPS `CONNECT` tunneling built in Java 21.

## Features

- **HTTP/1.1 Forwarding & Streaming**: Supports `GET`, `HEAD`, `POST`, `PUT`, `DELETE`, `OPTIONS`, and `PATCH` in both absolute-form (`GET http://host/path`) and origin-form (`GET /path` + `Host` header), streaming upstream bodies directly to clients in 8 KiB chunks.
- **HTTPS `CONNECT` Tunneling**: Establishes raw bidirectional TCP tunnels (`200 Connection Established`) for TLS/HTTPS traffic without deadlocking the bounded worker pool.
- **HTTP Caching Semantics**: Evaluates `Cache-Control` (`no-store`, `private`, `no-cache`, `max-age`, `s-maxage`), `Expires`, `Age`, `Vary: *`, and `ETag` / `Last-Modified` conditional revalidation (`304 Not Modified`), skipping non-cacheable error responses (`4xx`/`5xx`) and payloads exceeding `maxCacheableBytes`.
- **Thread-Safe LRU + TTL Cache**: Bounded `LinkedHashMap` cache with per-entry TTL expiration and `ReentrantReadWriteLock` synchronization.
- **Observability & Configuration**: Exposes `/stats` (JSON), `/dashboard` (live HTML view), `/health`, and a JMX `ProxyMetrics` MBean; configurable via CLI flags, environment variables, or a `.properties` file.

## Architecture

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant Server as ProxyServer (ExecutorService)
    participant Handler as ClientHandler (Worker)
    participant Cache as HttpCache (LinkedHashMap + RWLock)
    participant Upstream as Upstream Server

    Client->>Server: TCP Connection
    Server->>Handler: Dispatch socket to fixed thread pool
    Handler->>Handler: Parse request line & headers

    alt CONNECT host:port
        Handler->>Upstream: Open raw TCP socket
        Handler-->>Client: HTTP/1.1 200 Connection Established
        Handler->>Upstream: Bidirectional raw byte relay
    else GET (Cacheable)
        Handler->>Cache: lookup(url) [WriteLock]
        alt Fresh Hit
            Cache-->>Handler: CacheEntry
            Handler-->>Client: Cached response + X-Cache: HIT
        else Expired with ETag / Last-Modified
            Handler->>Upstream: Conditional GET (If-None-Match / If-Modified-Since)
            alt 304 Not Modified
                Handler->>Cache: refreshAfterRevalidation()
                Handler-->>Client: Cached body + X-Cache: REVALIDATED
            else New Response
                Upstream-->>Handler: Stream headers & body
                Handler-->>Client: Stream chunks + X-Cache: MISS
                Handler->>Cache: put(url, entry) if <= maxCacheableBytes
            end
        else Cache Miss
            Handler->>Upstream: Stream GET
            Upstream-->>Handler: Stream headers & body
            Handler-->>Client: Stream chunks + X-Cache: MISS
            Handler->>Cache: put(url, entry) if cacheable & <= maxCacheableBytes
        end
    end
```

## Project Structure

```text
.
├── pom.xml
├── Dockerfile
├── docker-compose.yml
├── src/
│   ├── main/java/com/proxy/
│   │   ├── ProxyServer.java              # ServerSocket loop, thread pool, JMX registration
│   │   ├── ProxyConfig.java              # CLI, env var, and properties configuration
│   │   ├── ClientHandler.java            # HTTP forwarding, streaming, CONNECT tunneling, error handling
│   │   ├── HttpRequestParser.java        # RFC 9112 request line/header & authority parser
│   │   ├── CachePolicy.java              # Cache-Control, Expires, Age, ETag policy evaluator
│   │   ├── HttpCache.java                # Thread-safe LRU/TTL cache with eviction & hit counters
│   │   ├── ProxyMetricsMBean.java        # JMX MBean contract
│   │   ├── ProxyMetrics.java             # Runtime metrics, /stats JSON, and /dashboard HTML
│   │   └── benchmark/BenchmarkRunner.java # Uncached vs. cached comparison benchmark
│   └── test/java/com/proxy/
│       ├── HttpCacheTest.java            # TTL, LRU eviction, revalidation, 32-thread stress test
│       ├── CachePolicyTest.java          # Cache-Control, Expires, Vary, error-status rules
│       ├── HttpRequestParserTest.java    # Absolute-form, origin-form + Host, CONNECT authority
│       ├── ProxyConfigTest.java          # Config precedence tests
│       └── ProxyServerIntegrationTest.java # End-to-end HTTP, caching, 304, CONNECT, 502/504, /stats
└── LICENSE
```

## Design Decisions

- **Why `LinkedHashMap` for LRU (with write-lock on `get()`)**: `LinkedHashMap(capacity, 0.75f, true)` provides $O(1)$ lookup, insertion, and eldest-key eviction with minimal overhead. Because access-order mode mutates the internal doubly-linked list on `get()`, lookups acquire the write lock rather than a read lock—preventing concurrent structural corruption at the cost of serializing cache lookups (an acceptable trade-off vs. maintaining a `ConcurrentHashMap` plus a separate concurrent eviction queue).
- **Why `ReentrantReadWriteLock`**: Non-mutating inspections (`size()`, `getTotalBytes()`) safely share the read lock, while `lookup()`, `put()`, `refreshAfterRevalidation()`, and `clear()` serialize LRU link updates and evictions under the write lock.
- **Why a bounded fixed thread pool + virtual thread tunnel relay**: A fixed `ExecutorService` bounds OS thread usage under burst HTTP traffic. For `CONNECT` tunnels, the reverse `upstream -> client` copy runs on a Java 21 virtual thread rather than submitting back into the same fixed pool, preventing thread-pool deadlock when all worker threads hold active tunnels.
- **Why streaming tee-buffering with a size cap**: Upstream responses stream directly to the client socket in 8 KiB chunks instead of buffering full payloads in heap. Only cacheable `GET` responses whose size stays within `maxCacheableBytes` (default 1 MiB) are tee-buffered into memory for caching.

## Benchmark Results

Methodology: Localhost `com.sun.net.httpserver.HttpServer` upstream with 50 ms simulated latency, 30-request warm-up, 200 requests across 20 concurrent client threads on Windows 11 / OpenJDK 21.0.12.1 (`BenchmarkRunner`).

| Configuration / Metric | Measured Result |
| :--- | :--- |
| Cold Cache Miss Latency (1st request) | `54.70 ms` |
| Warm Cache Hit Latency (avg / p95 over 50 reqs) | `1.86 ms` / `3.42 ms` |
| Uncached Proxy Throughput (200 reqs, 20 threads) | `280.15 req/s` (avg `67.98 ms`) |
| Cached Proxy Throughput (200 reqs, 20 threads) | `3355.74 req/s` (avg `3.26 ms`) |
| Throughput Speedup | `11.98x` (`200/200` succeeded) |

Run the benchmark locally:

```bash
mvn package
java -cp target/java-http-proxy-server-2.0.0.jar com.proxy.benchmark.BenchmarkRunner
```

## Quickstart

### Build and Test (Maven + JDK 21)

```bash
mvn test
mvn package
```

### Run the Proxy Server

```bash
java -jar target/java-http-proxy-server-2.0.0.jar --port 8080 --threads 16 --cache-size 256 --ttl-ms 60000
```

Supported CLI flags (`--help` prints all options): `--port` / `-p`, `--threads` / `-t`, `--cache-size` / `-c`, `--ttl-ms`, `--max-cache-bytes`, `--connect-timeout-ms`, `--read-timeout-ms`, `--tunnel-timeout-ms`, `--config <file>`. Equivalent environment variables (`PROXY_PORT`, `PROXY_THREADS`, `PROXY_CACHE_SIZE`, `PROXY_CACHE_TTL_MS`, `PROXY_MAX_CACHE_BYTES`) are also supported.

### Test HTTP, HTTPS (`CONNECT`), and Observability

```bash
# HTTP forward proxy request (inspect X-Cache: MISS then HIT)
curl -i -x http://localhost:8080 http://httpbin.org/cache/60

# HTTPS tunnel via CONNECT
curl -i -x http://localhost:8080 https://example.com/

# Live proxy metrics (JSON, health check, and HTML dashboard)
curl http://localhost:8080/stats
curl http://localhost:8080/health
```

Open `http://localhost:8080/dashboard` in a browser for the auto-refreshing metrics view, or connect `jconsole` to inspect the `com.proxy:type=ProxyMetrics,port=8080` JMX MBean.

### Docker Compose Demo

```bash
docker compose up --build
curl -i -x http://localhost:8080 http://upstream/cache/30
```

## Limitations & Future Work

- **No TLS Inspection**: `CONNECT` tunnels encrypted bytes end-to-end without TLS termination, so HTTPS responses are not cached.
- **Blocking Socket I/O**: Built on `java.net.Socket` with a bounded thread pool rather than non-blocking NIO (`Selector`/Netty), so maximum concurrent slow/tunnel connections scale with thread capacity (for HTTP) and file descriptors.
- **Per-Request `Connection: close`**: Downstream HTTP/1.1 connections close after each request/response instead of pooling persistent keep-alive connections or supporting HTTP/2.
- **In-Memory Single-Node Cache**: Cache contents are volatile and not shared across multiple proxy instances.
- **Request Body Streaming**: Forwarding `POST`/`PUT`/`PATCH` bodies requires a `Content-Length` header (`Transfer-Encoding: chunked` request bodies are not supported).

## License

Distributed under the MIT License. See [LICENSE](LICENSE).
