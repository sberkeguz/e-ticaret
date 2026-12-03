package com.sarikaya.e_ticaret.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** JSON bekleyen uca başka Content-Type ile gelen istek 500 değil, kodlu 415 alır. */
class GlobalExceptionHandlerMediaTypeTest {

    @Test
    void unsupportedContentTypeIs415WithCodeAndAcceptHeader() {
        var error = new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON));

        ResponseEntity<ApiError> response = new GlobalExceptionHandler().handleUnsupportedMediaType(error);

        assertEquals(415, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", response.getBody().code());
        assertEquals("İstek gövdesinin biçimi bu adres için desteklenmiyor.", response.getBody().message());
        assertEquals(List.of(MediaType.APPLICATION_JSON), response.getHeaders().getAccept());
    }
}
