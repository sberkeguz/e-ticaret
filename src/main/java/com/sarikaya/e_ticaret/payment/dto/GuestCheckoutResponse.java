package com.sarikaya.e_ticaret.payment.dto;

/**
 * Misafir ödeme başlatmanın cevabı. payment: hesaplı ödemedeki cevabın aynısı.
 * orderId ve trackingToken her zaman döner: misafir siparişini yalnız bu anahtarla görebilir, ödeyebilir
 * veya iptal edebilir. Anahtar yalnız bu cevapta bir kez verilir; sunucuda özeti saklanır.
 */
public record GuestCheckoutResponse(CheckoutResponse payment, Long orderId, String trackingToken) {
    @Override
    public String toString() {
        return "GuestCheckoutResponse[payment=" + payment.result() + ", orderId=" + orderId + "]";
    }
}
