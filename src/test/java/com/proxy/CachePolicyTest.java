package com.proxy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CachePolicyTest {

    @Test
    void errorResponsesAreNeverCached() {
        for (int status : List.of(400, 403, 404, 500, 502, 503, 504)) {
            CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                    status,
                    Map.of("Cache-Control", List.of("public, max-age=3600")),
                    CachePolicy.RequestDirectives.none(),
                    60_000L,
                    1_000_000L
            );
            assertFalse(decision.cacheable(), "Status " + status + " should not be cacheable");
        }
    }

    @Test
    void noStoreAndPrivateAreNotCached() {
        for (String cc : List.of("no-store", "private, max-age=600", "public, no-store, max-age=60")) {
            CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                    200,
                    Map.of("Cache-Control", List.of(cc)),
                    CachePolicy.RequestDirectives.none(),
                    60_000L,
                    1_000_000L
            );
            assertFalse(decision.cacheable(), "Cache-Control '" + cc + "' should not be cacheable");
        }
    }

    @Test
    void sMaxAgeOverridesMaxAgeAndSubtractsAge() {
        CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                200,
                Map.of(
                        "Cache-Control", List.of("public, max-age=60, s-maxage=300"),
                        "Age", List.of("50")
                ),
                CachePolicy.RequestDirectives.none(),
                60_000L,
                1_000_000L
        );
        assertTrue(decision.cacheable());
        assertEquals(250_000L, decision.ttlMillis());
    }

    @Test
    void expiresHeaderDerivesTtlRelativeToDateHeader() {
        CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                200,
                Map.of(
                        "Date", List.of("Wed, 21 Oct 2015 07:28:00 GMT"),
                        "Expires", List.of("Wed, 21 Oct 2015 07:30:00 GMT")
                ),
                CachePolicy.RequestDirectives.none(),
                60_000L,
                1_000_000L
        );
        assertTrue(decision.cacheable());
        assertEquals(120_000L, decision.ttlMillis());
    }

    @Test
    void noCacheWithETagStoresWithZeroTtlForRevalidation() {
        CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                200,
                Map.of(
                        "Cache-Control", List.of("no-cache"),
                        "ETag", List.of("\"abc123\"")
                ),
                CachePolicy.RequestDirectives.none(),
                60_000L,
                1_000_000L
        );
        assertTrue(decision.cacheable());
        assertEquals(0L, decision.ttlMillis());
        assertTrue(decision.mustRevalidate());
        assertEquals("\"abc123\"", decision.eTag());
    }

    @Test
    void varyStarPreventsCaching() {
        CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                200,
                Map.of("Cache-Control", List.of("max-age=300"), "Vary", List.of("*")),
                CachePolicy.RequestDirectives.none(),
                60_000L,
                1_000_000L
        );
        assertFalse(decision.cacheable());
    }

    @Test
    void fallsBackToDefaultTtlWhenNoFreshnessHeadersPresent() {
        CachePolicy.ResponseDecision decision = CachePolicy.evaluateResponse(
                200,
                Map.of("Content-Type", List.of("text/plain")),
                CachePolicy.RequestDirectives.none(),
                45_000L,
                1_000_000L
        );
        assertTrue(decision.cacheable());
        assertEquals(45_000L, decision.ttlMillis());
    }
}
