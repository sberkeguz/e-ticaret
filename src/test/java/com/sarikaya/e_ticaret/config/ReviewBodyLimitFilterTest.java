package com.sarikaya.e_ticaret.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Yorum yollarında istek gövdesi en çok 16 KB; aşan istek kibar bir 400 alır ve uygulamaya ulaşmaz. */
class ReviewBodyLimitFilterTest {
    private static final int LIMIT = 16 * 1024;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final ReviewBodyLimitFilter filter = new ReviewBodyLimitFilter(json);

    @Test
    void bodyAtTheLimitPassesAndIsReadableDownstream() throws Exception {
        byte[] body = bytes(LIMIT);
        AtomicReference<byte[]> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(req.getInputStream().readAllBytes());

        MockHttpServletResponse response = run(request("POST", "/api/products/7/reviews", body), chain);

        assertEquals(200, response.getStatus());
        assertArrayEquals(body, seen.get());
    }

    @Test
    void readerAlsoSeesTheBody() throws Exception {
        byte[] body = "{\"rating\":5,\"text\":\"Çok güzel ürün.\"}".getBytes(StandardCharsets.UTF_8);
        AtomicReference<String> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(req.getReader().readLine());

        MockHttpServletRequest request = request("PUT", "/api/reviews/3", body);
        request.setCharacterEncoding("UTF-8");
        run(request, chain);

        assertEquals("{\"rating\":5,\"text\":\"Çok güzel ürün.\"}", seen.get());
    }

    @Test
    void declaredLengthOverTheLimitIsRejectedWithoutReading() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(request("POST", "/api/products/7/reviews", bytes(LIMIT + 1)), chain);

        assertRejected(response);
        assertNull(chain.getRequest(), "istek uygulamaya ulaşmamalı");
    }

    @Test
    void chunkedBodyWithoutLengthIsCountedWhileReading() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = run(chunked("PUT", "/api/reviews/3", bytes(LIMIT + 1)), chain);

        assertRejected(response);
        assertNull(chain.getRequest());
    }

    @Test
    void chunkedBodyUnderTheLimitPasses() throws Exception {
        byte[] body = bytes(100);
        AtomicReference<byte[]> seen = new AtomicReference<>();

        MockHttpServletResponse response = run(chunked("PUT", "/api/reviews/3", body),
                (req, res) -> seen.set(req.getInputStream().readAllBytes()));

        assertEquals(200, response.getStatus());
        assertArrayEquals(body, seen.get());
    }

    @Test
    void lyingSmallContentLengthDoesNotLetALargeBodyThrough() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/products/7/reviews") {
            @Override
            public int getContentLength() {
                return 10;
            }

            @Override
            public long getContentLengthLong() {
                return 10;
            }
        };
        request.setContent(bytes(LIMIT * 2));
        MockFilterChain chain = new MockFilterChain();

        assertRejected(run(request, chain));
        assertNull(chain.getRequest());
    }

    @Test
    void allReviewPathsAreCovered() throws Exception {
        for (String path : new String[]{"/api/products/7/reviews", "/api/products/7/reviews/me",
                "/api/reviews/3", "/api/reviews/3/vote", "/api/reviews/mine",
                "/api/admin/reviews/3/hide", "/api/admin/review-filter-terms"}) {
            assertRejected(run(request("POST", path, bytes(LIMIT + 1)), new MockFilterChain()));
        }
    }

    @Test
    void otherPathsAreNotLimited() throws Exception {
        for (String path : new String[]{"/api/products/7", "/api/admin/products", "/api/orders",
                "/api/reviewsx", "/api/products/7/reviewsx"}) {
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = run(request("POST", path, bytes(LIMIT + 1)), chain);
            assertEquals(200, response.getStatus(), path);
            assertTrue(chain.getRequest() != null, path);
        }
    }

    private void assertRejected(MockHttpServletResponse response) throws Exception {
        assertEquals(400, response.getStatus());
        assertTrue(response.getContentType().startsWith("application/json"));
        JsonNode error = json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(400, error.get("status").asInt());
        assertEquals("MALFORMED_REQUEST", error.get("code").asString());
        assertFalse(error.get("message").asString().isBlank());
    }

    private MockHttpServletResponse run(HttpServletRequest request, FilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private static MockHttpServletRequest request(String method, String path, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContentType("application/json");
        request.setContent(body);
        return request;
    }

    /** Content-Length başlığı olmayan (chunked) istek. */
    private static MockHttpServletRequest chunked(String method, String path, byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path) {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.addHeader("Transfer-Encoding", "chunked");
        request.setContentType("application/json");
        request.setContent(body);
        return request;
    }

    private static byte[] bytes(int length) {
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) 'a');
        return body;
    }
}
