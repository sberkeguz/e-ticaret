package com.sarikaya.e_ticaret.auth.security;

import com.sarikaya.e_ticaret.auth.service.JwtService;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.security.SignatureException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * JwtAuthFilter yalnızca JWT kütüphanesinin token istisnalarını (süre, imza, biçim) "token geçersiz"
 * (401 TOKEN_INVALID) sayar. Veritabanı gibi başka bir hata token'ın suçu değildir: istisna filtreden
 * dışarı çıkar ve normal hata yoluna (500) gider; kullanıcıya "oturumunuz düştü" denmez.
 */
class JwtAuthFilterErrorTest {

    private final JwtService jwtService = mock(JwtService.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final JwtAuthFilter filter = new JwtAuthFilter(jwtService, userRepository, JsonMapper.builder().build());

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/products");
        request.addHeader("Authorization", "Bearer token-degeri");
        return request;
    }

    @Test
    void databaseErrorIsNotReportedAsInvalidToken() {
        when(jwtService.extractUsername(anyString())).thenReturn("musteri");
        when(userRepository.findByUsername("musteri")).thenThrow(new DataAccessResourceFailureException("veritabanı yok"));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        assertThrows(DataAccessResourceFailureException.class, () -> filter.doFilter(request(), response, chain));
        assertEquals(200, response.getStatus(), "401 yazılmamalı; hata normal yoldan 500'e gider");
        assertNull(chain.getRequest(), "istek misafir olarak da devam etmemeli");
    }

    @Test
    void jwtLibraryErrorsAreInvalidToken() throws Exception {
        for (RuntimeException failure : new RuntimeException[]{
                new ExpiredJwtException(null, null, "süresi doldu"),
                new SignatureException("imza"),
                new MalformedJwtException("biçim"),
                new IllegalArgumentException("boş token")}) {
            doThrow(failure).when(jwtService).extractUsername(anyString());
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(request(), response, chain);

            assertEquals(401, response.getStatus(), failure.getClass().getSimpleName());
            assertTrue(response.getContentAsString().contains("TOKEN_INVALID"), failure.getClass().getSimpleName());
            assertNull(chain.getRequest());
        }
    }
}
