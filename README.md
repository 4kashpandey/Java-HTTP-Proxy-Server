# Multithreaded In-Memory Caching HTTP Proxy Server

![Java Version](https://img.shields.io/badge/Java-JDK%2021-orange?style=flat-square&logo=openjdk)
![Concurrency](https://img.shields.io/badge/Concurrency-ReentrantReadWriteLock-blue?style=flat-square)
![Dependencies](https://img.shields.io/badge/Dependencies-Standard%20Library%20Only-green?style=flat-square)
![Architecture](https://img.shields.io/badge/Architecture-Thread--Safe%20LRU%20Cache-purple?style=flat-square)

A production-grade, high-performance, multithreaded HTTP Proxy Server built from scratch in standard Core Java (**JDK 21**). The project provides thread-safe in-memory response caching with LRU eviction and TTL expiration, fixed-thread-pool concurrency, robust HTTP request parsing, and a built-in automated benchmark suite.

---

## 🏗️ System Architecture & Data Flow

The server uses a master-worker concurrency model. A master socket loop accepts incoming TCP connections and dispatches them to a bounded thread pool. Worker threads evaluate client GET requests against an in-memory thread-safe LRU cache before making upstream HTTP network calls.

```mermaid
sequenceDiagram
    autonumber
    actor Client as Client Application
    participant Server as ProxyServer (ExecutorService)
    participant Worker as ClientHandler (Runnable)
    participant Cache as HttpCache (LinkedHashMap + ReadWriteLock)
    participant Target as Upstream Web Server

    Client->>Server: TCP Connection (port 8080)
    Server->>Worker: Submit socket to fixed thread pool
    Worker->>Worker: Read & Parse HTTP Request Line (GET)
    Worker->>Cache: get(targetUrl)
    
    alt Cache Hit (Valid & Non-Expired)
        Cache-->>Worker: Return byte[] payload (AtomicLong cacheHits++)
        Worker->>Client: Send HTTP/1.1 200 OK + Payload
    else Cache Miss (or Expired Entry)
        Cache-->>Worker: Return null (AtomicLong cacheMisses++)
        Worker->>Target: Open TCP Socket (Proxy.NO_PROXY) & GET
        Target-->>Worker: HTTP 200 OK + Raw Byte Response
        Worker->>Cache: put(targetUrl, byte[]) [LRU Evict if Full]
        Worker->>Client: Send HTTP/1.1 200 OK + Raw Byte Response
    end
    Worker->>Client: Close Socket (try-with-resources)
```

---

## 📂 Project Directory Structure

```text
Java-Proxy-Server/
├── src/
│   ├── ProxyServer.java       # Master socket server loop & thread pool executor
│   ├── ClientHandler.java     # Worker runnable handling HTTP request parsing & socket I/O
│   ├── HttpCache.java         # Thread-safe LRU cache with TTL & ReadWriteLock
│   └── BenchmarkRunner.java   # Automated unit testing & benchmark suite
├── bin/                       # Compiled Java bytecode (.class files)
├── .gitignore                 # Repository ignore rules
├── LICENSE                    # MIT License
└── README.md                  # Project documentation & benchmark metrics
```

---

## ⚡ Key Engineering Decisions

### 1. Bounded Thread Pool Concurrency
* **Problem**: Spawning a new thread per client request (thread-per-request model) leads to system resource exhaustion and Out-Of-Memory (`OOM`) errors under burst traffic.
* **Solution**: Implemented a fixed-size `ExecutorService` thread pool in [`ProxyServer.java`](file:///c:/Users/Dell/Downloads/Java-Proxy-Server-master/Java-Proxy-Server-master/src/ProxyServer.java). Connections are queued cleanly when pool capacity is saturated, preventing unbounded OS thread allocation.

### 2. Lock-Fine-Grained In-Memory LRU Cache
* **Problem**: Concurrent reads to a global HashMap cause data races, while coarse `synchronized` methods block all reader threads during high-concurrency workloads.
* **Solution**: Built [`HttpCache.java`](file:///c:/Users/Dell/Downloads/Java-Proxy-Server-master/Java-Proxy-Server-master/src/HttpCache.java) using an access-ordered `LinkedHashMap<String, CacheEntry>` protected by a `ReentrantReadWriteLock`. 
  * Multiple concurrent readers acquire the **Read Lock** simultaneously for cache hits.
  * Structural mutations (insertions, expirations, and LRU evictions) acquire the **Write Lock**.
  * Cache hit and miss metrics are tracked via lock-free `AtomicLong` counters.

### 3. Strict Resource Leak Prevention
* **Problem**: Network timeouts and unexpected client socket aborts leave TCP file descriptors open, causing socket leaks.
* **Solution**: Every socket interaction inside [`ClientHandler.java`](file:///c:/Users/Dell/Downloads/Java-Proxy-Server-master/Java-Proxy-Server-master/src/ClientHandler.java) is wrapped in `try-with-resources` blocks. Read timeouts (`5000ms`) prevent hung threads, and client disconnects are handled gracefully without stdout noise.

---

## 📊 Benchmark & Performance Metrics

The embedded benchmark suite ([`BenchmarkRunner.java`](file:///c:/Users/Dell/Downloads/Java-Proxy-Server-master/Java-Proxy-Server-master/src/BenchmarkRunner.java)) spins up a local upstream HTTP server with artificial 50ms processing latency and executes high-concurrency throughput tests over the proxy.

### Benchmark Execution Results

| Metric | Measured Value | Notes |
| :--- | :--- | :--- |
| **Total Requests Executed** | `251` | 1 Miss + 50 Hit Samples + 200 Concurrent Load |
| **Concurrency Level** | `20 Threads` | Concurrent worker pool issuing requests |
| **Cache Miss Latency** | `289.00 ms` | Initial fetch + upstream network connection |
| **Avg Cache Hit Latency** | **`4.42 ms`** | **~65x latency reduction** via in-memory lookup |
| **Successful Requests** | **`200 / 200 (100%)`** | Zero dropped connections under peak load |
| **Throughput** | **`569.80 req/sec`** | High-throughput concurrent execution |
| **Cache Hits / Misses** | `250 Hits / 1 Miss` | Verified cache hit ratio |

---

## 🚀 Quickstart & How to Run

### Prerequisites
* JDK 17 or JDK 21 installed (`java -version` and `javac -version`).

### 1. Compile the Project
```bash
javac -d bin src/*.java
```

### 2. Run the Benchmark & Verification Suite
Runs automated unit tests (TTL expiration & LRU capacity eviction) and the full performance benchmark:
```bash
java -cp bin BenchmarkRunner
```

### 3. Run the Standalone Proxy Server
Start the server on port `8080` (or pass a custom port as an argument):
```bash
java -cp bin ProxyServer 8080
```

### 4. Test Proxying Requests via `curl`
In another terminal, route HTTP requests through the proxy:
```bash
curl -x http://localhost:8080 http://httpbin.org/get
```

---

## 🔮 Future Production Extensions

* **Non-Blocking I/O (Java NIO / Epoll)**: Migrate from blocking TCP sockets (`java.net.Socket`) to `ServerSocketChannel` and `Selector` for an event-driven architecture handling tens of thousands of concurrent connections.
* **Persistent Cache Snapshots**: Add asynchronous background disk snapshotting (e.g. WAL or periodic file persistence) to restore cache state on startup without blocking worker threads.
* **HTTP/2 and HTTPS Inspection**: Support ALPN negotiation and dynamic TLS certificate generation for secure proxying.

---

## 📜 License
Distributed under the MIT License. See [`LICENSE`](file:///c:/Users/Dell/Downloads/Java-Proxy-Server-master/Java-Proxy-Server-master/LICENSE) for details.
