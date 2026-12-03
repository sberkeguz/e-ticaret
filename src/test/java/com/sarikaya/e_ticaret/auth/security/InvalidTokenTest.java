package com.sarikaya.e_ticaret.auth.security;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.auth.service.JwtService;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.Date;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Authorization: Bearer başlığı var ama token geçersizse (süresi dolmuş, bozuk, kullanıcısı yok) istek
 * misafire düşürülmez: 401 + ApiError (code TOKEN_INVALID) döner, ön yüz token'ı yenileyip tekrar dener.
 * Başlık hiç yoksa davranış aynıdır (misafir; korumalı uçta kodsuz 403). Giriş/yenileme/çıkış uçları
 * (/api/auth/**) eski bir başlık yüzünden kırılmaz.
 */
@IntegrationTest
class InvalidTokenTest {
    private static final String PASSWORD = "Token-test-Password1!";

    @Autowired private WebApplicationContext context;
    @Autowired private UserRepository users;
    @Autowired private JwtService jwtService;

    @Value("${jwt.secret}")
    private String jwtSecret;

    private MockMvc mvc;
    private String username;
    private String credentials;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        username = "token_" + UUID.randomUUID().toString().substring(0, 8);
        credentials = "{\"username\":\"" + username + "\",\"password\":\"" + PASSWORD + "\"}";
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk());
    }

    private String expiredToken() {
        return Jwts.builder()
                .subject(username)
                .issuedAt(new Date(System.currentTimeMillis() - 3_600_000))
                .expiration(new Date(System.currentTimeMillis() - 60_000))
                .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(jwtSecret)), Jwts.SIG.HS256)
                .compact();
    }

    private ResultActions expectTokenInvalid(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("TOKEN_INVALID"))
                .andExpect(jsonPath("$.message").value("Oturumunuzun süresi doldu. Lütfen tekrar giriş yapın."));
    }

    @Test
    void expiredTokenOnPublicProductEndpointsIsRejectedNotTreatedAsGuest() throws Exception {
        String bearer = "Bearer " + expiredToken();
        expectTokenInvalid(get("/api/products").header("Authorization", bearer));
        expectTokenInvalid(get("/api/products/search").header("Authorization", bearer));
        expectTokenInvalid(get("/api/products/1").header("Authorization", bearer));
        expectTokenInvalid(get("/api/user/categories").header("Authorization", bearer));
    }

    /** Eskiden: geçersiz token → kodsuz 403 → ön yüz yenilemeden çıkış yapardı. Şimdi 401 → yenileme. */
    @Test
    void invalidTokenOnProtectedEndpointsIsUnauthorizedWithCode() throws Exception {
        expectTokenInvalid(get("/api/cart").header("Authorization", "Bearer " + expiredToken()));
        expectTokenInvalid(put("/api/cart").header("Authorization", "Bearer bozuk.token.degeri")
                .contentType(MediaType.APPLICATION_JSON).content("{\"items\":[]}"));
        expectTokenInvalid(get("/api/orders").header("Authorization", "Bearer bozuk"));
        expectTokenInvalid(get("/api/admin/orders").header("Authorization", "Bearer " + expiredToken()));
    }

    @Test
    void tokenOfDeletedUserIsUnauthorized() throws Exception {
        User ghost = users.saveAndFlush(User.builder()
                .username("ghost-" + UUID.randomUUID().toString().substring(0, 8)).password("x").role(Role.USER).build());
        String token = jwtService.generateToken(ghost);
        users.deleteById(ghost.getId());

        expectTokenInvalid(get("/api/products").header("Authorization", "Bearer " + token));
    }

    /** Kapatılmış hesabın imzası ve süresi geçerli token'ı da reddedilir (misafire düşürülmez). */
    @Test
    void validlySignedTokenOfDisabledAccountIsUnauthorized() throws Exception {
        User disabled = users.saveAndFlush(User.builder()
                .username("kapali-" + UUID.randomUUID().toString().substring(0, 8)).password("x").role(Role.USER)
                .isActive(false).build());
        try {
            String token = jwtService.generateToken(disabled);
            expectTokenInvalid(get("/api/products").header("Authorization", "Bearer " + token));
            expectTokenInvalid(get("/api/cart").header("Authorization", "Bearer " + token));
        } finally {
            users.deleteById(disabled.getId());
        }
    }

    @Test
    void missingHeaderKeepsTodaysBehaviour() throws Exception {
        mvc.perform(get("/api/products")).andExpect(status().isOk());
        mvc.perform(get("/api/cart")).andExpect(status().isForbidden());
        // "Bearer " ile başlamayan başlık token sayılmaz (eskisi gibi yok sayılır).
        mvc.perform(get("/api/products").header("Authorization", "Basic abc")).andExpect(status().isOk());
    }

    @Test
    void validTokenStillWorks() throws Exception {
        String bearer = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader("Authorization");
        assertNotNull(bearer);
        mvc.perform(get("/api/cart").header("Authorization", bearer)).andExpect(status().isOk());
        mvc.perform(get("/api/products").header("Authorization", bearer)).andExpect(status().isOk());
    }

    /** Süresi dolmuş token başlıkta kalsa da giriş, yenileme ve çıkış çalışır. */
    @Test
    void authEndpointsIgnoreAStaleToken() throws Exception {
        String stale = "Bearer " + expiredToken();
        MvcResult login = mvc.perform(post("/api/auth/login").header("Authorization", stale)
                        .contentType(MediaType.APPLICATION_JSON).content(credentials))
                .andExpect(status().isOk())
                .andReturn();
        Cookie refresh = login.getResponse().getCookie("refresh_token");
        Cookie csrf = login.getResponse().getCookie("XSRF-TOKEN");
        assertNotNull(refresh);
        assertNotNull(csrf);

        MvcResult refreshed = mvc.perform(post("/api/auth/refresh").header("Authorization", stale)
                        .cookie(refresh, csrf).header("X-XSRF-TOKEN", csrf.getValue()))
                .andExpect(status().isOk())
                .andExpect(header().exists("Authorization"))
                .andReturn();
        Cookie rotated = refreshed.getResponse().getCookie("refresh_token");
        assertNotNull(rotated);

        mvc.perform(post("/api/auth/logout").header("Authorization", stale)
                        .cookie(rotated, csrf).header("X-XSRF-TOKEN", csrf.getValue()))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/auth/register").header("Authorization", "Bearer bozuk")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "x\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk());
    }
}
