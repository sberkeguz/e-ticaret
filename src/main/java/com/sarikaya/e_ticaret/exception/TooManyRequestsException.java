package com.sarikaya.e_ticaret.exception;

import org.springframework.http.HttpStatus;

/** Kullanıcı kısa sürede çok fazla işlem yaptı (429, RATE_LIMITED). */
public class TooManyRequestsException extends ApiException {
    public static final String MESSAGE = "Çok fazla işlem yaptınız, lütfen biraz bekleyin.";

    public TooManyRequestsException() {
        super(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", MESSAGE);
    }

    public TooManyRequestsException(String message) {
        super(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", message);
    }
}
