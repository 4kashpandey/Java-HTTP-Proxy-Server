package com.proxy;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class HttpRequestParserTest {

    @Test
    void parsesAbsoluteFormProxyRequest() throws Exception {
        String raw = "GET http://example.com:8080/api/items?page=2 HTTP/1.1\r\n"
                + "Host: example.com:8080\r\n"
                + "User-Agent: TestClient\r\n\r\n";
        HttpRequestParser.ParsedRequest req = HttpRequestParser.parse(
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));

        assertNotNull(req);
        assertEquals("GET", req.method());
        assertEquals("http://example.com:8080/api/items?page=2", HttpRequestParser.resolveTargetUrl(req));
    }

    @Test
    void resolvesOriginFormWithHostHeaderWithoutTripleSlash() throws Exception {
        String raw = "GET /foo/bar?x=1 HTTP/1.1\r\n"
                + "Host: example.org:9000\r\n\r\n";
        HttpRequestParser.ParsedRequest req = HttpRequestParser.parse(
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));

        assertNotNull(req);
        assertEquals("http://example.org:9000/foo/bar?x=1", HttpRequestParser.resolveTargetUrl(req));
    }

    @Test
    void rejectsOriginFormWithoutHostHeader() throws Exception {
        String raw = "GET /foo HTTP/1.1\r\nUser-Agent: Test\r\n\r\n";
        HttpRequestParser.ParsedRequest req = HttpRequestParser.parse(
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));

        assertNotNull(req);
        assertThrows(HttpRequestParser.BadRequestException.class, () -> HttpRequestParser.resolveTargetUrl(req));
    }

    @Test
    void parsesConnectAuthorityForms() throws Exception {
        HttpRequestParser.HostPort hp1 = HttpRequestParser.parseConnectAuthority("example.com:443", null);
        assertEquals("example.com", hp1.host());
        assertEquals(443, hp1.port());

        HttpRequestParser.HostPort hp2 = HttpRequestParser.parseConnectAuthority("example.com", null);
        assertEquals("example.com", hp2.host());
        assertEquals(443, hp2.port());

        HttpRequestParser.HostPort hp3 = HttpRequestParser.parseConnectAuthority("[::1]:8443", null);
        assertEquals("::1", hp3.host());
        assertEquals(8443, hp3.port());
    }

    @Test
    void doesNotConsumeBodyBytesPastHeaderTerminator() throws Exception {
        String raw = "POST http://example.com/submit HTTP/1.1\r\n"
                + "Host: example.com\r\n"
                + "Content-Length: 11\r\n\r\n"
                + "hello=world";
        ByteArrayInputStream in = new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1));
        HttpRequestParser.ParsedRequest req = HttpRequestParser.parse(in);

        assertNotNull(req);
        assertEquals(11L, req.contentLength());
        byte[] remaining = in.readAllBytes();
        assertEquals("hello=world", new String(remaining, StandardCharsets.ISO_8859_1));
    }
}
