package com.sarikaya.e_ticaret.config;

import com.sarikaya.e_ticaret.exception.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Yorum uçlarında istek gövdesini en çok 16 KB ile sınırlar; aşan istek 400 MALFORMED_REQUEST alır ve
 * uygulamaya hiç ulaşmaz.
 * <p>
 * Content-Length sınırı aşıyorsa gövde okunmadan reddedilir. Content-Length yoksa (chunked) ya da yanlışsa
 * gövde en çok sınır + 1 bayt okunarak sayılır; sınır aşılırsa reddedilir, aşılmazsa okunan gövde bellekte
 * tutulup uygulamaya aynen verilir (getInputStream / getReader).
 * <p>
 * Kapsanan yollar: /api/products/{id}/reviews[/...], /api/reviews[/...], /api/admin/reviews[/...],
 * /api/admin/review-filter-terms[/...], soru-cevap: /api/products/{id}/questions[/...], /api/admin/questions[/...]. Yol, Spring MVC'nin eşleştirdiği gibi çözülmüş (yüzde kodlaması
 * açılmış, ";..." parçası atılmış, çift eğik çizgi sadeleşmiş) halde denetlenir: "/api/products/7/r%65views"
 * de sınıra takılır. Bu uçlar JSON gövde alır; form gövdesi (getParameter ile okunan) beklenmez.
 * <p>
 * Sıra: {@link #ORDER} (-10000), ReviewBodyLimitFilterRegistration ile açıkça verilir. Gövdeyi okuyabilen
 * Spring Boot FormContentFilter'ından (-9900) ve Spring Security zincirinden (-100) önce çalışır; yoksa
 * PUT/PATCH/DELETE form gövdesi sınırsız belleğe okunurdu. Sonuç olarak girişsiz istek de bu uçlarda en çok
 * 16 KB okunup ardından güvenlik zincirinde reddedilir.
 */
@Component
public class ReviewBodyLimitFilter extends OncePerRequestFilter {
    public static final int MAX_BODY_BYTES = 16 * 1024;
    /** FormContentFilter'dan (OrderedFormContentFilter.DEFAULT_ORDER = -9900) önce. */
    public static final int ORDER = -10_000;

    private static final Pattern REVIEW_PATHS = Pattern.compile(
            "^/api/(products/[^/]+/(reviews|questions)|reviews|admin/reviews|admin/review-filter-terms|admin/questions)(/.*)?$");

    private final ObjectMapper json;
    private final UrlPathHelper paths = new UrlPathHelper();

    public ReviewBodyLimitFilter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Çözülmüş, uygulama içi yol (UrlPathHelper varsayılanı: yüzde kodlamasını açar, ";" parçasını atar).
        String path = paths.getPathWithinApplication(request);
        return !REVIEW_PATHS.matcher(path).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            reject(response);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            reject(response);
            return;
        }
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), new ApiError(HttpStatus.BAD_REQUEST.value(),
                "MALFORMED_REQUEST", "İstek çok büyük.", Instant.now()));
    }

    /** Okunmuş gövdeyi uygulamaya yeniden okutan istek sarmalayıcısı. */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) {
                    return in.read(buffer, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("Eşzamansız okuma desteklenmiyor");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
