package com.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Parses HTTP/1.x requests directly from a raw {@link InputStream} without over-reading
 * past {@code \r\n\r\n}, keeping subsequent tunnel or body bytes intact.
 */
public final class HttpRequestParser {

    private static final int MAX_LINE_BYTES = 8192;
    private static final int MAX_HEADERS = 100;

    private HttpRequestParser() {
    }

    public static final class BadRequestException extends Exception {
        public BadRequestException(String message) {
            super(message);
        }

        public BadRequestException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record HostPort(String host, int port) {
    }

    public record ParsedRequest(
            String method,
            String rawTarget,
            String httpVersion,
            Map<String, List<String>> headers,
            String hostHeader,
            long contentLength
    ) {
        public boolean isOriginForm() {
            return rawTarget != null && rawTarget.startsWith("/");
        }
    }

    public static ParsedRequest parse(InputStream in) throws IOException, BadRequestException {
        String requestLine = readLine(in);
        if (requestLine == null || requestLine.isBlank()) {
            return null;
        }

        String[] parts = requestLine.trim().split("\\s+");
        if (parts.length != 3) {
            throw new BadRequestException("Malformed HTTP request line: " + requestLine);
        }

        String method = parts[0].toUpperCase(Locale.ROOT);
        String rawTarget = parts[1];
        String httpVersion = parts[2];

        if (!httpVersion.startsWith("HTTP/1.")) {
            throw new BadRequestException("Unsupported HTTP version: " + httpVersion);
        }

        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int headerCount = 0;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            if (++headerCount > MAX_HEADERS) {
                throw new BadRequestException("Too many HTTP headers");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new BadRequestException("Malformed HTTP header: " + line);
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }

        Map<String, List<String>> unmodifiableHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            unmodifiableHeaders.put(entry.getKey(), Collections.unmodifiableList(entry.getValue()));
        }

        String hostHeader = CachePolicy.firstHeaderValue(unmodifiableHeaders, "Host");
        long contentLength = parseContentLength(unmodifiableHeaders);

        return new ParsedRequest(
                method,
                rawTarget,
                httpVersion,
                Collections.unmodifiableMap(unmodifiableHeaders),
                hostHeader,
                contentLength
        );
    }

    /**
     * Resolves absolute-form or origin-form (+ Host header) targets per RFC 9112.
     */
    public static String resolveTargetUrl(ParsedRequest request) throws BadRequestException {
        if (request == null || request.rawTarget() == null || request.rawTarget().isBlank()) {
            throw new BadRequestException("Empty request target");
        }

        String target = request.rawTarget().trim();
        String resolved;

        if (target.startsWith("http://") || target.startsWith("https://")) {
            resolved = target;
        } else if (target.startsWith("/")) {
            String host = request.hostHeader();
            if (host == null || host.isBlank()) {
                throw new BadRequestException("Missing Host header for origin-form request");
            }
            if (host.contains("/") || host.contains(" ") || host.contains("@")) {
                throw new BadRequestException("Invalid Host header: " + host);
            }
            resolved = "http://" + host + target;
        } else {
            throw new BadRequestException("Unsupported request target format: " + target);
        }

        try {
            URI uri = new URI(resolved);
            String scheme = uri.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                throw new BadRequestException("Unsupported URI scheme: " + scheme);
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new BadRequestException("Target URI has no host: " + resolved);
            }
            return uri.toString();
        } catch (URISyntaxException e) {
            throw new BadRequestException("Invalid target URI: " + resolved, e);
        }
    }

    /**
     * Parses authority-form {@code host:port} (including IPv6 literals like {@code [::1]:443}) for CONNECT.
     */
    public static HostPort parseConnectAuthority(String rawTarget, String hostHeader) throws BadRequestException {
        String authority = (rawTarget != null && !rawTarget.isBlank()) ? rawTarget.trim() : hostHeader;
        if (authority == null || authority.isBlank()) {
            throw new BadRequestException("Missing authority in CONNECT request");
        }
        if (authority.contains("/") || authority.contains("://")) {
            throw new BadRequestException("Invalid CONNECT authority: " + authority);
        }

        String host;
        int port = 443;

        if (authority.startsWith("[")) {
            int closeBracket = authority.indexOf(']');
            if (closeBracket <= 1) {
                throw new BadRequestException("Invalid IPv6 CONNECT authority: " + authority);
            }
            host = authority.substring(1, closeBracket);
            String remainder = authority.substring(closeBracket + 1);
            if (!remainder.isEmpty()) {
                if (!remainder.startsWith(":")) {
                    throw new BadRequestException("Invalid port separator in CONNECT authority: " + authority);
                }
                port = parsePort(remainder.substring(1));
            }
        } else {
            int firstColon = authority.indexOf(':');
            int lastColon = authority.lastIndexOf(':');
            if (firstColon != lastColon) {
                throw new BadRequestException("Unbracketed IPv6 literal in CONNECT authority: " + authority);
            }
            if (firstColon > 0) {
                host = authority.substring(0, firstColon);
                port = parsePort(authority.substring(firstColon + 1));
            } else if (firstColon == 0) {
                throw new BadRequestException("Missing host in CONNECT authority: " + authority);
            } else {
                host = authority;
            }
        }

        if (host.isBlank()) {
            throw new BadRequestException("Empty host in CONNECT authority");
        }
        return new HostPort(host, port);
    }

    private static int parsePort(String rawPort) throws BadRequestException {
        try {
            int port = Integer.parseInt(rawPort.trim());
            if (port < 1 || port > 65535) {
                throw new BadRequestException("Port out of range: " + port);
            }
            return port;
        } catch (NumberFormatException e) {
            throw new BadRequestException("Invalid port number: " + rawPort, e);
        }
    }

    private static long parseContentLength(Map<String, List<String>> headers) throws BadRequestException {
        String raw = CachePolicy.firstHeaderValue(headers, "Content-Length");
        if (raw == null) {
            return 0L;
        }
        try {
            long len = Long.parseLong(raw);
            if (len < 0) {
                throw new BadRequestException("Negative Content-Length: " + raw);
            }
            return len;
        } catch (NumberFormatException e) {
            throw new BadRequestException("Invalid Content-Length: " + raw, e);
        }
    }

    private static String readLine(InputStream in) throws IOException, BadRequestException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buffer.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (buffer.size() >= MAX_LINE_BYTES) {
                throw new BadRequestException("HTTP header line exceeds maximum length of " + MAX_LINE_BYTES + " bytes");
            }
            buffer.write(b);
        }
        if (buffer.size() == 0) {
            return null;
        }
        return buffer.toString(StandardCharsets.ISO_8859_1);
    }
}
