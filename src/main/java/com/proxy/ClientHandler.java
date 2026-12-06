package com.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Worker runnable that processes one client TCP connection:
 * internal observability endpoints, HTTPS CONNECT tunneling, or HTTP/1.x forwarding with caching.
 */
public class ClientHandler implements Runnable {

    private static final Logger LOGGER = Logger.getLogger(ClientHandler.class.getName());
    private static final int STREAM_BUFFER_SIZE = 8192;

    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "proxy-connection",
            "te",
            "trailers",
            "transfer-encoding",
            "upgrade"
    );

    private static final Set<String> SUPPORTED_METHODS = Set.of(
            "GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"
    );

    private final Socket clientSocket;
    private final HttpCache cache;
    private final ProxyConfig config;
    private final ProxyMetrics metrics;
    private final int listeningPort;

    public ClientHandler(Socket clientSocket, HttpCache cache, ProxyConfig config, ProxyMetrics metrics, int listeningPort) {
        this.clientSocket = clientSocket;
        this.cache = cache;
        this.config = config;
        this.metrics = metrics;
        this.listeningPort = listeningPort;
    }

    public ClientHandler(Socket clientSocket, HttpCache cache) {
        this(clientSocket, cache, ProxyConfig.defaults(), new ProxyMetrics(cache), ProxyConfig.DEFAULT_PORT);
    }

    @Override
    public void run() {
        metrics.connectionOpened();
        try (Socket socket = this.clientSocket;
             InputStream in = socket.getInputStream();
             OutputStream out = socket.getOutputStream()) {

            socket.setSoTimeout(config.getReadTimeoutMillis());

            HttpRequestParser.ParsedRequest request = HttpRequestParser.parse(in);
            if (request == null) {
                return;
            }
            metrics.recordRequest();

            if ("CONNECT".equals(request.method())) {
                handleConnectTunnel(socket, in, out, request);
                return;
            }

            if (!SUPPORTED_METHODS.contains(request.method())) {
                sendErrorResponse(out, "405 Method Not Allowed",
                        "HTTP method " + request.method() + " is not supported.");
                return;
            }

            if (isInternalEndpointRequest(request)) {
                handleInternalEndpoint(out, request.rawTarget());
                return;
            }

            String targetUrl = HttpRequestParser.resolveTargetUrl(request);
            handleHttpForward(in, out, request, targetUrl);

        } catch (HttpRequestParser.BadRequestException e) {
            LOGGER.log(Level.FINE, "Bad client request: {0}", e.getMessage());
            tryWriteErrorSafe(clientSocket, "400 Bad Request", e.getMessage());
        } catch (SocketTimeoutException e) {
            LOGGER.log(Level.FINE, "Client socket timed out: {0}", e.getMessage());
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Client connection I/O error: {0}", e.getMessage());
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Unexpected error handling client connection", e);
            tryWriteErrorSafe(clientSocket, "500 Internal Server Error", "Unexpected proxy error.");
        } finally {
            metrics.connectionClosed();
        }
    }

    private boolean isInternalEndpointRequest(HttpRequestParser.ParsedRequest request) {
        if (!request.isOriginForm() || !"GET".equals(request.method())) {
            return false;
        }
        String path = request.rawTarget();
        if (!"/stats".equals(path) && !"/health".equals(path) && !"/dashboard".equals(path)) {
            return false;
        }
        String host = request.hostHeader();
        if (host == null || host.isBlank()) {
            return true;
        }
        int colon = host.lastIndexOf(':');
        if (colon > 0 && !host.endsWith("]")) {
            try {
                int hostPort = Integer.parseInt(host.substring(colon + 1));
                return hostPort == listeningPort;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    private void handleInternalEndpoint(OutputStream out, String path) throws IOException {
        switch (path) {
            case "/health" -> sendStaticResponse(out, "200 OK", "application/json; charset=utf-8",
                    "{\"status\":\"UP\"}\n");
            case "/stats" -> sendStaticResponse(out, "200 OK", "application/json; charset=utf-8",
                    metrics.toJson());
            case "/dashboard" -> sendStaticResponse(out, "200 OK", "text/html; charset=utf-8",
                    metrics.toDashboardHtml());
            default -> sendErrorResponse(out, "404 Not Found", "Unknown proxy endpoint.");
        }
    }

    private void handleConnectTunnel(
            Socket clientSocket,
            InputStream clientIn,
            OutputStream clientOut,
            HttpRequestParser.ParsedRequest request
    ) throws IOException, HttpRequestParser.BadRequestException {
        HttpRequestParser.HostPort target = HttpRequestParser.parseConnectAuthority(
                request.rawTarget(), request.hostHeader());
        metrics.recordConnectTunnel();

        try (Socket upstreamSocket = new Socket()) {
            upstreamSocket.connect(new InetSocketAddress(target.host(), target.port()), config.getConnectTimeoutMillis());
            upstreamSocket.setSoTimeout(config.getTunnelIdleTimeoutMillis());
            clientSocket.setSoTimeout(config.getTunnelIdleTimeoutMillis());

            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();

            InputStream upstreamIn = upstreamSocket.getInputStream();
            OutputStream upstreamOut = upstreamSocket.getOutputStream();

            CountDownLatch reverseDone = new CountDownLatch(1);
            // Virtual thread avoids deadlocking the bounded worker pool when all workers hold tunnels.
            Thread reversePump = Thread.ofVirtual().name("connect-tunnel-reverse").start(() -> {
                try {
                    long bytes = relayBytes(upstreamIn, clientOut);
                    metrics.addBytesForwarded(bytes);
                } catch (IOException ignored) {
                } finally {
                    shutdownOutputQuietly(clientSocket);
                    reverseDone.countDown();
                }
            });

            try {
                long bytes = relayBytes(clientIn, upstreamOut);
                metrics.addBytesForwarded(bytes);
            } catch (IOException ignored) {
            } finally {
                shutdownOutputQuietly(upstreamSocket);
            }

            try {
                reverseDone.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reversePump.interrupt();
            }
        } catch (SocketTimeoutException e) {
            metrics.recordUpstreamError();
            LOGGER.log(Level.WARNING, "CONNECT timeout to {0}:{1} - {2}",
                    new Object[]{target.host(), target.port(), e.getMessage()});
            sendErrorResponse(clientOut, "504 Gateway Timeout",
                    "Timed out connecting to " + target.host() + ":" + target.port());
        } catch (IOException e) {
            metrics.recordUpstreamError();
            LOGGER.log(Level.WARNING, "CONNECT failed to {0}:{1} - {2}",
                    new Object[]{target.host(), target.port(), e.getMessage()});
            sendErrorResponse(clientOut, "502 Bad Gateway",
                    "Unable to connect to " + target.host() + ":" + target.port());
        }
    }

    private void handleHttpForward(
            InputStream clientIn,
            OutputStream clientOut,
            HttpRequestParser.ParsedRequest request,
            String targetUrl
    ) throws IOException {
        boolean isGet = "GET".equals(request.method());
        CachePolicy.RequestDirectives reqDirectives = CachePolicy.parseRequestDirectives(request.headers());
        boolean clientHasConditionalHeaders =
                CachePolicy.firstHeaderValue(request.headers(), "If-None-Match") != null
                        || CachePolicy.firstHeaderValue(request.headers(), "If-Modified-Since") != null;

        HttpCache.CacheEntry entryToRevalidate = null;

        if (isGet && !reqDirectives.noStore() && !clientHasConditionalHeaders) {
            HttpCache.LookupResult lookup = cache.lookup(targetUrl, reqDirectives.requiresRevalidation());
            if (lookup.status() == HttpCache.LookupStatus.HIT) {
                HttpCache.CacheEntry cached = lookup.entry();
                writeCachedEntry(clientOut, cached, "HIT");
                metrics.addBytesServedFromCache(cached.getBody().length);
                return;
            }
            if (lookup.status() == HttpCache.LookupStatus.REVALIDATE) {
                entryToRevalidate = lookup.entry();
            }
        } else if (isGet && reqDirectives.noStore()) {
            cache.recordMiss();
        }

        if (isGet && reqDirectives.onlyIfCached()) {
            sendErrorResponse(clientOut, "504 Gateway Timeout", "Resource not available in cache.");
            return;
        }

        forwardUpstream(clientIn, clientOut, request, targetUrl, reqDirectives, entryToRevalidate, clientHasConditionalHeaders);
    }

    private void forwardUpstream(
            InputStream clientIn,
            OutputStream clientOut,
            HttpRequestParser.ParsedRequest request,
            String targetUrl,
            CachePolicy.RequestDirectives reqDirectives,
            HttpCache.CacheEntry entryToRevalidate,
            boolean clientHasConditionalHeaders
    ) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(targetUrl).toURL().openConnection(Proxy.NO_PROXY);
            connection.setRequestMethod(request.method());
            connection.setConnectTimeout(config.getConnectTimeoutMillis());
            connection.setReadTimeout(config.getReadTimeoutMillis());
            connection.setInstanceFollowRedirects(false);

            copyRequestHeaders(request, connection);
            if (entryToRevalidate != null) {
                if (entryToRevalidate.getETag() != null) {
                    connection.setRequestProperty("If-None-Match", entryToRevalidate.getETag());
                }
                if (entryToRevalidate.getLastModified() != null) {
                    connection.setRequestProperty("If-Modified-Since", entryToRevalidate.getLastModified());
                }
            }

            if (request.contentLength() > 0) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(request.contentLength());
                try (OutputStream upstreamOut = connection.getOutputStream()) {
                    long sent = copyFixedBytes(clientIn, upstreamOut, request.contentLength());
                    metrics.addBytesForwarded(sent);
                    upstreamOut.flush();
                }
            }

            int responseCode = connection.getResponseCode();
            String reasonPhrase = connection.getResponseMessage() != null ? connection.getResponseMessage() : "";
            Map<String, List<String>> rawHeaders = sanitizeResponseHeaders(connection.getHeaderFields());
            long nowMillis = System.currentTimeMillis();

            // Proxy-initiated conditional revalidation succeeded with 304 Not Modified
            if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED
                    && entryToRevalidate != null
                    && !clientHasConditionalHeaders) {
                CachePolicy.ResponseDecision refreshDecision = CachePolicy.evaluateResponse(
                        entryToRevalidate.getStatusCode(),
                        rawHeaders,
                        reqDirectives,
                        config.getDefaultTtlMillis(),
                        nowMillis
                );
                HttpCache.CacheEntry refreshed = cache.refreshAfterRevalidation(
                        targetUrl, rawHeaders, refreshDecision, nowMillis);
                if (refreshed != null) {
                    writeCachedEntry(clientOut, refreshed, "REVALIDATED");
                    metrics.addBytesServedFromCache(refreshed.getBody().length);
                    return;
                }
            }

            if (entryToRevalidate != null) {
                cache.recordMiss();
            }

            boolean isGet = "GET".equals(request.method());
            CachePolicy.ResponseDecision decision = (isGet && config.getCacheCapacity() > 0 && config.getMaxCacheableBytes() > 0)
                    ? CachePolicy.evaluateResponse(responseCode, rawHeaders, reqDirectives, config.getDefaultTtlMillis(), nowMillis)
                    : CachePolicy.ResponseDecision.uncacheable();

            String xCacheValue = isGet ? "MISS" : "BYPASS";
            writeResponseHead(clientOut, responseCode, reasonPhrase, rawHeaders, xCacheValue);

            long declaredLength = parseDeclaredContentLength(rawHeaders);
            boolean shouldTeeBuffer = decision.cacheable()
                    && (declaredLength < 0 || declaredLength <= config.getMaxCacheableBytes());

            ByteArrayOutputStream teeBuffer = shouldTeeBuffer
                    ? new ByteArrayOutputStream(declaredLength > 0 ? (int) declaredLength : 4096)
                    : null;

            InputStream upstreamIn = (responseCode >= 400) ? connection.getErrorStream() : connection.getInputStream();
            long streamedBytes = 0L;
            if (upstreamIn != null) {
                try (InputStream bodyStream = upstreamIn) {
                    byte[] buffer = new byte[STREAM_BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = bodyStream.read(buffer)) != -1) {
                        clientOut.write(buffer, 0, bytesRead);
                        streamedBytes += bytesRead;

                        if (teeBuffer != null) {
                            if (teeBuffer.size() + bytesRead <= config.getMaxCacheableBytes()) {
                                teeBuffer.write(buffer, 0, bytesRead);
                            } else {
                                // Exceeded cacheable body cap; release buffer and keep streaming
                                teeBuffer = null;
                            }
                        }
                    }
                }
            }
            clientOut.flush();
            metrics.addBytesForwarded(streamedBytes);

            if (teeBuffer != null) {
                HttpCache.CacheEntry newEntry = new HttpCache.CacheEntry(
                        responseCode,
                        reasonPhrase,
                        rawHeaders,
                        teeBuffer.toByteArray(),
                        decision.eTag(),
                        decision.lastModified(),
                        decision.ttlMillis(),
                        decision.mustRevalidate(),
                        nowMillis
                );
                cache.put(targetUrl, newEntry);
            }
        } catch (SocketTimeoutException e) {
            metrics.recordUpstreamError();
            LOGGER.log(Level.WARNING, "Upstream timeout for {0}: {1}", new Object[]{targetUrl, e.getMessage()});
            sendErrorResponse(clientOut, "504 Gateway Timeout", "Upstream server timed out.");
        } catch (IOException e) {
            metrics.recordUpstreamError();
            LOGGER.log(Level.WARNING, "Upstream failure for {0}: {1}", new Object[]{targetUrl, e.getMessage()});
            sendErrorResponse(clientOut, "502 Bad Gateway", "Unable to reach upstream server.");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void copyRequestHeaders(HttpRequestParser.ParsedRequest request, HttpURLConnection connection) {
        boolean hasUserAgent = false;
        for (Map.Entry<String, List<String>> entry : request.headers().entrySet()) {
            String name = entry.getKey();
            if (name == null || isHopByHop(name) || "host".equalsIgnoreCase(name) || "content-length".equalsIgnoreCase(name)) {
                continue;
            }
            if ("user-agent".equalsIgnoreCase(name)) {
                hasUserAgent = true;
            }
            for (String value : entry.getValue()) {
                connection.addRequestProperty(name, value);
            }
        }
        if (!hasUserAgent) {
            connection.setRequestProperty("User-Agent", "Java-Http-Proxy/2.0");
        }
    }

    private static Map<String, List<String>> sanitizeResponseHeaders(Map<String, List<String>> raw) {
        Map<String, List<String>> clean = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (raw == null) {
            return Collections.emptyMap();
        }
        for (Map.Entry<String, List<String>> entry : raw.entrySet()) {
            String name = entry.getKey();
            if (name == null || isHopByHop(name) || "x-cache".equalsIgnoreCase(name)) {
                continue;
            }
            if (entry.getValue() != null) {
                clean.put(name, List.copyOf(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(clean);
    }

    private static boolean isHopByHop(String headerName) {
        return HOP_BY_HOP_HEADERS.contains(headerName.toLowerCase(Locale.ROOT));
    }

    private static long parseDeclaredContentLength(Map<String, List<String>> headers) {
        String raw = CachePolicy.firstHeaderValue(headers, "Content-Length");
        if (raw == null) {
            return -1L;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void writeCachedEntry(OutputStream out, HttpCache.CacheEntry entry, String xCache) throws IOException {
        writeResponseHead(out, entry.getStatusCode(), entry.getReasonPhrase(), entry.getHeaders(), xCache);
        byte[] body = entry.getBody();
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void writeResponseHead(
            OutputStream out,
            int statusCode,
            String reasonPhrase,
            Map<String, List<String>> headers,
            String xCache
    ) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(statusCode);
        if (reasonPhrase != null && !reasonPhrase.isBlank()) {
            sb.append(' ').append(reasonPhrase);
        }
        sb.append("\r\n");

        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String name = entry.getKey();
            for (String value : entry.getValue()) {
                sb.append(name).append(": ").append(value).append("\r\n");
            }
        }
        sb.append("X-Cache: ").append(xCache).append("\r\n");
        sb.append("Connection: close\r\n\r\n");

        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static long relayBytes(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            out.flush();
            total += read;
        }
        return total;
    }

    private static long copyFixedBytes(InputStream in, OutputStream out, long expectedBytes) throws IOException {
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];
        long remaining = expectedBytes;
        long total = 0L;
        while (remaining > 0) {
            int toRead = (int) Math.min(buffer.length, remaining);
            int read = in.read(buffer, 0, toRead);
            if (read == -1) {
                throw new IOException("Unexpected EOF while reading request body");
            }
            out.write(buffer, 0, read);
            remaining -= read;
            total += read;
        }
        return total;
    }

    private static void shutdownOutputQuietly(Socket socket) {
        try {
            if (!socket.isClosed() && !socket.isOutputShutdown()) {
                socket.shutdownOutput();
            }
        } catch (IOException ignored) {
        }
    }

    private static void sendStaticResponse(OutputStream out, String status, String contentType, String body) throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    private static void tryWriteErrorSafe(Socket socket, String status, String message) {
        try {
            if (!socket.isClosed()) {
                sendErrorResponse(socket.getOutputStream(), status, message);
            }
        } catch (IOException ignored) {
        }
    }

    private static void sendErrorResponse(OutputStream out, String status, String message) {
        try {
            String safeMessage = message != null ? message : "";
            String body = "<html><body><h1>" + status + "</h1><p>" + safeMessage + "</p></body></html>";
            sendStaticResponse(out, status, "text/html; charset=utf-8", body);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Failed to send error response {0}: {1}", new Object[]{status, e.getMessage()});
        }
    }
}
