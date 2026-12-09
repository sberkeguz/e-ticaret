package com.sarikaya.e_ticaret.review;

import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/** Yorum API testleri için küçük MockMvc yardımcısı. userId null ise istek misafir olarak gider. */
public class ReviewApiClient {
    private final MockMvc mvc;
    private final UserRepository users;
    private final JsonMapper json = JsonMapper.builder().build();

    public ReviewApiClient(MockMvc mvc, UserRepository users) {
        this.mvc = mvc;
        this.users = users;
    }

    public record Response(int status, String raw, JsonNode body) {
        public String code() {
            return body.path("code").asString();
        }
    }

    public Response get(String url, Long userId) throws Exception {
        return perform(MockMvcRequestBuildersAccess.get(url), userId);
    }

    public Response post(String url, String body, Long userId) throws Exception {
        return perform(MockMvcRequestBuildersAccess.post(url).contentType(MediaType.APPLICATION_JSON).content(body), userId);
    }

    public Response put(String url, String body, Long userId) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuildersAccess.put(url);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return perform(request, userId);
    }

    public Response patch(String url, String body, Long userId) throws Exception {
        return perform(MockMvcRequestBuildersAccess.patch(url).contentType(MediaType.APPLICATION_JSON).content(body), userId);
    }

    public Response delete(String url, Long userId) throws Exception {
        return perform(MockMvcRequestBuildersAccess.delete(url), userId);
    }

    /** İsteği atar ve durum kodunu doğrular. */
    public JsonNode expect(Response response, int status) {
        assertEquals(status, response.status(), response.raw());
        return response.body();
    }

    public Response perform(MockHttpServletRequestBuilder request, Long userId) throws Exception {
        if (userId != null) {
            request.with(user(users.findById(userId).orElseThrow()));
        }
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = raw.isEmpty() ? json.nullNode() : json.readTree(raw);
        return new Response(response.getStatus(), raw, body);
    }

    /** {"rating":…, "text":…, "nameDisplay":…} gövdesi; text null ise JSON null yazılır. */
    public String body(int rating, String text, String nameDisplay) {
        var node = json.createObjectNode();
        node.put("rating", rating);
        if (text == null) {
            node.putNull("text");
        } else {
            node.put("text", text);
        }
        node.put("nameDisplay", nameDisplay);
        return node.toString();
    }

    /** MockMvcRequestBuilders'ın statik metotlarına isim çakışmasız erişim. */
    private static final class MockMvcRequestBuildersAccess {
        static MockHttpServletRequestBuilder get(String url) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url);
        }

        static MockHttpServletRequestBuilder post(String url) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url);
        }

        static MockHttpServletRequestBuilder put(String url) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(url);
        }

        static MockHttpServletRequestBuilder patch(String url) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(url);
        }

        static MockHttpServletRequestBuilder delete(String url) {
            return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url);
        }
    }
}
