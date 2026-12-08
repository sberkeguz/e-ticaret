package com.sarikaya.e_ticaret.returns;

import com.sarikaya.e_ticaret.exception.ApiException;
import org.springframework.http.HttpStatus;

/** İade talebi uçlarının kodlu hataları. Mesajlar kullanıcıya gösterilecek Türkçe metinlerdir; kişisel veri içermez. */
public class ReturnException extends ApiException {

    public ReturnException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    public static ReturnException orderNotFound() {
        return new ReturnException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "Sipariş bulunamadı.");
    }

    public static ReturnException requestNotFound() {
        return new ReturnException(HttpStatus.NOT_FOUND, "RETURN_NOT_FOUND", "İade talebi bulunamadı.");
    }

    public static ReturnException badRequest(String code, String message) {
        return new ReturnException(HttpStatus.BAD_REQUEST, code, message);
    }

    public static ReturnException conflict(String code, String message) {
        return new ReturnException(HttpStatus.CONFLICT, code, message);
    }
}
