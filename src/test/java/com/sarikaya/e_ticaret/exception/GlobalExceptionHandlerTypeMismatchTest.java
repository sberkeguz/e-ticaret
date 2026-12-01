package com.sarikaya.e_ticaret.exception;

import org.junit.jupiter.api.Test;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;
import org.springframework.web.method.annotation.MethodArgumentConversionNotSupportedException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Hangi istisna hangi işleyiciye gider (Spring'in kendi çözümleyicisiyle, en özel tür kazanır):
 * istemcinin yanlış tipte parametresi 400 INVALID_PARAMETER; dönüştürücü eksikliği (sunucu hatası,
 * ConversionNotSupportedException) 400'e yutulmaz, 500 INTERNAL_ERROR kalır.
 */
class GlobalExceptionHandlerTypeMismatchTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);

    @SuppressWarnings("unused")
    private void sample(Long id) {
        // yalnız MethodParameter üretmek için
    }

    private MethodParameter parameter() throws NoSuchMethodException {
        return new MethodParameter(getClass().getDeclaredMethod("sample", Long.class), 0);
    }

    private ApiError handle(Exception exception) throws Exception {
        Method method = resolver.resolveMethod(exception);
        assertNotNull(method, "işleyici bulunamadı: " + exception.getClass().getSimpleName());
        ResponseEntity<?> response = (ResponseEntity<?>) method.invoke(handler, exception);
        ApiError body = (ApiError) response.getBody();
        assertNotNull(body);
        assertEquals(response.getStatusCode().value(), body.status());
        return body;
    }

    @Test
    void clientTypeMismatchIsBadRequest() throws Exception {
        ApiError body = handle(new MethodArgumentTypeMismatchException("abc", Long.class, "id", parameter(), null));
        assertEquals(400, body.status());
        assertEquals("INVALID_PARAMETER", body.code());
        assertEquals("Geçersiz istek parametresi.", body.message());
    }

    @Test
    void conversionNotSupportedStaysServerError() throws Exception {
        ApiError plain = handle(new ConversionNotSupportedException("abc", Long.class, null));
        assertEquals(500, plain.status());
        assertEquals("INTERNAL_ERROR", plain.code());

        ApiError argument = handle(new MethodArgumentConversionNotSupportedException("abc", Long.class, "id", parameter(), null));
        assertEquals(500, argument.status());
        assertEquals("INTERNAL_ERROR", argument.code());
    }
}
