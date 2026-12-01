package com.sarikaya.e_ticaret.auth.security;

import io.jsonwebtoken.JwtException;
import tools.jackson.databind.ObjectMapper;
import com.sarikaya.e_ticaret.exception.ApiError;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import com.sarikaya.e_ticaret.auth.service.JwtService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

// OncePerRequestFilter: Her istek için filtrenin sadece bir kez çalışmasını garanti eder.
@Component
@RequiredArgsConstructor
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    // UserDetailsService yerine doğrudan repository kullanıyoruz
    // Yoksa SecurityConfig <-> JwtAuthFilter arasında döngüsel bağımlılık oluşur
    private final UserRepository userRepository;
    private final ObjectMapper json;

    /** Giriş, kayıt, yenileme ve çıkış: başlıkta kalmış eski bir token bunları engellememeli. */
    private static final String AUTH_PATH_PREFIX = "/api/auth/";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String authHeader = request.getHeader("Authorization");

        // Token yoksa dokunma istek devam etsin (misafir; korumalı uç kodsuz 403 alır)
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            filterChain.doFilter(request, response);
            return;
        }

        // /api/auth/** token'a bakmaz: süresi dolmuş token'la da yenileme/giriş/çıkış çalışır.
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith(AUTH_PATH_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = authHeader.substring(7); // "Bearer " kısmını at

        if (!authenticate(token)) {
            // Süresi dolmuş / bozuk token ya da kullanıcısı yok/kapalı: istek misafire düşürülmez
            // (herkese açık uçlarda yönetici test ürünlerini "yok" görürdü). 401 + TOKEN_INVALID döner;
            // ön yüz token'ı yenileyip tekrar dener, yenileme olmazsa giriş sayfasına gider.
            SecurityContextHolder.clearContext();
            rejectInvalidToken(response);
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** Token geçerliyse kimliği tanıtır ve true döner; geçersizse false. */
    private boolean authenticate(String token) {
        try {
            String username = jwtService.extractUsername(token);
            if (username == null) {
                return false;
            }
            // Kimlik zaten tanıtılmışsa (aynı istekte ikinci geçiş) tekrar sorulmaz.
            if (SecurityContextHolder.getContext().getAuthentication() != null) {
                return true;
            }
            var user = userRepository.findByUsername(username).orElse(null);

            // Kullanıcı var, token geçerli ve hesap aktifse kimliği tanıt
            if (user != null && user.isEnabled() && jwtService.isTokenValid(token, user)) {
                var authToken = new UsernamePasswordAuthenticationToken(
                        user, null, user.getAuthorities());
                SecurityContextHolder.getContext().setAuthentication(authToken);
                return true;
            }
            return false;
        } catch (JwtException | IllegalArgumentException e) {
            // Yalnız JWT kütüphanesinin token hataları: süresi dolmuş, imzası/biçimi bozuk ya da boş token
            // (token içeriği loga yazılmaz). Veritabanı gibi diğer hatalar yakalanmaz, normal hata yoluna
            // (500) gider; kullanıcıya yanlışlıkla "oturumunuz düştü" denmez.
            return false;
        }
    }

    private void rejectInvalidToken(HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), new ApiError(HttpStatus.UNAUTHORIZED.value(), "TOKEN_INVALID",
                "Oturumunuzun süresi doldu. Lütfen tekrar giriş yapın.", Instant.now()));
    }
}
