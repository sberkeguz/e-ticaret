package com.sarikaya.e_ticaret.config;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.firewall.StrictHttpFirewall;
import org.springframework.web.filter.FormContentFilter;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: 16 KB gövde sınırını (kriter 52) atlatma denemeleri.
 * <p>
 * Kabul edilebilir: gzip Content-Encoding sıkıştırılmış bayt olarak sayılır; uygulama istek gövdesini açmaz
 * (Spring/Tomcat istek gövdesini açmaz), bu yüzden "gzip bombası" yolu yok.
 */
class ReviewBodyLimitFilterQaTest {
    private static final int LIMIT = ReviewBodyLimitFilter.MAX_BODY_BYTES;

    private final ReviewBodyLimitFilter filter = new ReviewBodyLimitFilter(JsonMapper.builder().build());

    @Test
    void multipartBodyOverTheLimitIsRejected() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/products/7/reviews");
        request.setContentType("multipart/form-data; boundary=x");
        request.setContent(bytes(LIMIT + 1));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        assertEquals(400, response.getStatus());
    }

    @Test
    void gzipBodyIsCountedAsSentAndNeverInflated() throws Exception {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(bytes(1_000_000)); // 1 MB açılmış, birkaç KB sıkıştırılmış
        }
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/products/7/reviews");
        request.setContentType("application/json");
        request.addHeader("Content-Encoding", "gzip");
        request.setContent(compressed.toByteArray());
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        HttpServletRequest passed = (HttpServletRequest) chain.getRequest();
        assertEquals(compressed.size(), passed.getInputStream().readAllBytes().length, "gövde aynen, açılmadan geçmeli");
    }

    /**
     * QA-HATA: yol, çözülmemiş getRequestURI ile eşleştiriliyor. "/api/products/7/r%65views" Spring
     * Security güvenlik duvarından geçiyor ve Spring MVC onu çözerek "/api/products/{id}/reviews" ucuna
     * eşliyor; ama filtre yolu tanımadığı için gövde sınırı hiç uygulanmıyor.
     */
    @Test
    void percentEncodedReviewPathIsStillLimited() throws Exception {
        String uri = "/api/products/7/r%65views";
        // Önkoşullar: güvenlik duvarı reddetmiyor, MVC eşleştirmesi bu yolu yorum ucuna bağlıyor.
        MockHttpServletRequest probe = new MockHttpServletRequest("POST", uri);
        assertDoesNotThrow(() -> new StrictHttpFirewall().getFirewalledRequest(probe));
        assertTrue(PathPatternParser.defaultInstance.parse("/api/products/{id}/reviews")
                .matches(PathContainer.parsePath(uri)));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContentType("application/json");
        request.setContent(bytes(LIMIT + 1));
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        assertEquals(400, response.getStatus(), "kodlanmış yol gövde sınırını atlatmamalı");
    }

    /**
     * QA-HATA: Spring Boot'un FormContentFilter'ı (sıra -9900) bu filtreden (sıra yok = en son) önce çalışıyor.
     * PUT/PATCH/DELETE + application/x-www-form-urlencoded gövdesini sınır olmadan tamamen belleğe okuyor;
     * Content-Length yoksa (chunked) bu filtre boş akış görüp isteği geçiriyor. Gövde "uygulamaya hiç
     * ulaşmaz" sözü tutmuyor (1 MB burada; sınır yok).
     */
    @Test
    void formBodyOnPutIsNotReadPastTheLimitBeforeThisFilter() throws Exception {
        byte[] form = ("text=" + "a".repeat(1_000_000)).getBytes();
        CountingRequest request = new CountingRequest("PUT", "/api/reviews/3", form);
        request.setContentType("application/x-www-form-urlencoded");
        MockHttpServletResponse response = new MockHttpServletResponse();
        HttpServlet servlet = new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) {
                resp.setStatus(200);
            }
        };
        // Uygulamadaki sıra (ReviewBodyLimitFilterOrderQaTest sabitler): ReviewBodyLimitFilter
        // (ReviewBodyLimitFilter.ORDER) → FormContentFilter (OrderedFormContentFilter, -9900).
        // Hata bulunduğunda sıra tersti (önce FormContentFilter) ve 1 MB belleğe okunuyordu.
        new MockFilterChain(servlet, filter, new FormContentFilter()).doFilter(request, response);

        assertTrue(request.bytesRead <= LIMIT + 1,
                "sınırdan önce " + request.bytesRead + " bayt belleğe okundu");
        assertEquals(400, response.getStatus());
    }

    /** Content-Length başlığı olmayan, okunan baytı sayan istek. */
    private static final class CountingRequest extends MockHttpServletRequest {
        private final InputStream source;
        long bytesRead;

        CountingRequest(String method, String uri, byte[] body) {
            super(method, uri);
            this.source = new ByteArrayInputStream(body);
            addHeader("Transfer-Encoding", "chunked");
        }

        @Override
        public int getContentLength() {
            return -1;
        }

        @Override
        public long getContentLengthLong() {
            return -1;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new ServletInputStream() {
                @Override
                public int read() throws IOException {
                    int b = source.read();
                    if (b >= 0) {
                        bytesRead++;
                    }
                    return b;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int n = source.read(buffer, offset, length);
                    if (n > 0) {
                        bytesRead += n;
                    }
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return source.markSupported() && bytesRead > 0 && n() == 0;
                }

                private int n() {
                    try {
                        return source.available();
                    } catch (IOException e) {
                        return 0;
                    }
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }
            };
        }
    }

    private static byte[] bytes(int length) {
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) 'a');
        return body;
    }
}
