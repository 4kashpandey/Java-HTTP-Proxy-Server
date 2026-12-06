package com.proxy;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Evaluates HTTP/1.1 caching semantics (Cache-Control, Expires, Date, Age, Vary, ETag, Last-Modified)
 * per RFC 9111 for a shared forward proxy cache.
 */
public final class CachePolicy {

    private CachePolicy() {
    }

    public record RequestDirectives(boolean noStore, boolean noCache, Long maxAgeSeconds, boolean onlyIfCached) {
        public static RequestDirectives none() {
            return new RequestDirectives(false, false, null, false);
        }

        public boolean requiresRevalidation() {
            return noCache || (maxAgeSeconds != null && maxAgeSeconds <= 0);
        }
    }

    public record ResponseDecision(
            boolean cacheable,
            long ttlMillis,
            boolean mustRevalidate,
            String eTag,
            String lastModified
    ) {
        public static ResponseDecision uncacheable() {
            return new ResponseDecision(false, 0L, false, null, null);
        }
    }

    public static boolean isCacheableStatus(int statusCode) {
        return statusCode == 200
                || statusCode == 203
                || statusCode == 204
                || statusCode == 206
                || statusCode == 300
                || statusCode == 301;
    }

    public static RequestDirectives parseRequestDirectives(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return RequestDirectives.none();
        }
        Map<String, String> directives = parseCacheControlDirectives(getHeaderValues(headers, "Cache-Control"));
        boolean noStore = directives.containsKey("no-store");
        boolean noCache = directives.containsKey("no-cache");
        boolean onlyIfCached = directives.containsKey("only-if-cached");
        Long maxAge = parseNonNegativeSeconds(directives.get("max-age"));

        if (directives.isEmpty()) {
            for (String pragma : getHeaderValues(headers, "Pragma")) {
                if (pragma != null && pragma.toLowerCase(Locale.ROOT).contains("no-cache")) {
                    noCache = true;
                }
            }
        }
        return new RequestDirectives(noStore, noCache, maxAge, onlyIfCached);
    }

    public static ResponseDecision evaluateResponse(
            int statusCode,
            Map<String, List<String>> responseHeaders,
            RequestDirectives requestDirectives,
            long defaultTtlMillis,
            long nowMillis
    ) {
        if (!isCacheableStatus(statusCode)) {
            return ResponseDecision.uncacheable();
        }
        if (requestDirectives != null && requestDirectives.noStore()) {
            return ResponseDecision.uncacheable();
        }
        if (responseHeaders == null) {
            return new ResponseDecision(defaultTtlMillis > 0, defaultTtlMillis, false, null, null);
        }

        for (String vary : getHeaderValues(responseHeaders, "Vary")) {
            if (vary != null && vary.trim().equals("*")) {
                return ResponseDecision.uncacheable();
            }
        }

        Map<String, String> cc = parseCacheControlDirectives(getHeaderValues(responseHeaders, "Cache-Control"));
        if (cc.containsKey("no-store") || cc.containsKey("private")) {
            return ResponseDecision.uncacheable();
        }

        String eTag = firstHeaderValue(responseHeaders, "ETag");
        String lastModified = firstHeaderValue(responseHeaders, "Last-Modified");
        boolean hasValidator = (eTag != null && !eTag.isBlank()) || (lastModified != null && !lastModified.isBlank());

        boolean pragmaNoCache = cc.isEmpty() && getHeaderValues(responseHeaders, "Pragma").stream()
                .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains("no-cache"));

        if (cc.containsKey("no-cache") || pragmaNoCache) {
            // Store with TTL=0 only if we have an ETag or Last-Modified validator for 304 revalidation
            if (hasValidator) {
                return new ResponseDecision(true, 0L, true, eTag, lastModified);
            }
            return ResponseDecision.uncacheable();
        }

        long ageSeconds = parseAgeSeconds(firstHeaderValue(responseHeaders, "Age"));
        boolean mustRevalidate = cc.containsKey("must-revalidate") || cc.containsKey("proxy-revalidate");

        Long sMaxAge = parseNonNegativeSeconds(cc.get("s-maxage"));
        Long maxAge = parseNonNegativeSeconds(cc.get("max-age"));
        Long effectiveMaxAge = sMaxAge != null ? sMaxAge : maxAge;

        long ttlMillis;
        if (effectiveMaxAge != null) {
            long remainingSeconds = Math.max(0L, effectiveMaxAge - ageSeconds);
            ttlMillis = remainingSeconds * 1000L;
        } else {
            String expiresRaw = firstHeaderValue(responseHeaders, "Expires");
            if (expiresRaw != null) {
                Long expiresMillis = parseHttpDateMillis(expiresRaw);
                if (expiresMillis == null) {
                    ttlMillis = 0L;
                } else {
                    Long dateMillis = parseHttpDateMillis(firstHeaderValue(responseHeaders, "Date"));
                    long baselineMillis = dateMillis != null ? dateMillis : nowMillis;
                    ttlMillis = Math.max(0L, expiresMillis - baselineMillis - (ageSeconds * 1000L));
                }
            } else {
                ttlMillis = defaultTtlMillis;
            }
        }

        if (ttlMillis <= 0L && !hasValidator) {
            return ResponseDecision.uncacheable();
        }

        return new ResponseDecision(true, ttlMillis, mustRevalidate, eTag, lastModified);
    }

    static Map<String, String> parseCacheControlDirectives(List<String> values) {
        Map<String, String> directives = new HashMap<>();
        if (values == null) {
            return directives;
        }
        for (String header : values) {
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String token : header.split(",")) {
                String trimmed = token.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq < 0) {
                    directives.put(trimmed.toLowerCase(Locale.ROOT), "");
                } else {
                    String name = trimmed.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                    String val = trimmed.substring(eq + 1).trim();
                    if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                        val = val.substring(1, val.length() - 1);
                    }
                    directives.put(name, val);
                }
            }
        }
        return directives;
    }

    static Long parseHttpDateMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    public static String firstHeaderValue(Map<String, List<String>> headers, String targetName) {
        List<String> values = getHeaderValues(headers, targetName);
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    public static List<String> getHeaderValues(Map<String, List<String>> headers, String targetName) {
        if (headers == null || targetName == null) {
            return List.of();
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(targetName)) {
                return entry.getValue() != null ? entry.getValue() : List.of();
            }
        }
        return List.of();
    }

    private static Long parseNonNegativeSeconds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            return seconds >= 0 ? seconds : 0L;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseAgeSeconds(String raw) {
        Long parsed = parseNonNegativeSeconds(raw);
        return parsed != null ? parsed : 0L;
    }
}
