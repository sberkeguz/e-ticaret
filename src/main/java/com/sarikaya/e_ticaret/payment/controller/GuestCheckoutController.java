package com.sarikaya.e_ticaret.payment.controller;

import com.sarikaya.e_ticaret.order.dto.OrderDetailResponse;
import com.sarikaya.e_ticaret.order.dto.OrderResponse;
import com.sarikaya.e_ticaret.order.service.OrderAccess;
import com.sarikaya.e_ticaret.order.service.OrderDetailService;
import com.sarikaya.e_ticaret.order.service.OrderService;
import com.sarikaya.e_ticaret.payment.dto.CheckoutRequest;
import com.sarikaya.e_ticaret.payment.dto.CheckoutResponse;
import com.sarikaya.e_ticaret.payment.dto.GuestCheckoutResponse;
import com.sarikaya.e_ticaret.payment.dto.PayOrderRequest;
import com.sarikaya.e_ticaret.payment.dto.PaymentStatusResponse;
import com.sarikaya.e_ticaret.payment.service.GuestCheckoutGuard;
import com.sarikaya.e_ticaret.payment.service.PaymentService;
import com.sarikaya.e_ticaret.payment.service.PaymentStatusLongPoll;
import com.sarikaya.e_ticaret.shipment.service.ShipmentViews;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.List;

/**
 * Misafir (hesapsız) alışveriş. Uçlar girişsiz çalışır; sipariş, ödeme başlatılınca bir kez verilen
 * gizli takip anahtarıyla (X-Order-Token başlığı) açılır. Anahtar adreste taşınmaz: ön yüz onu bağlantının
 * # kısmında tutar, böylece sunucu ve vekil sunucu loglarına girmez. Anahtarı tutmayan "bulunamadı" alır.
 */
@RestController
@RequestMapping("/api/guest")
public class GuestCheckoutController {
    static final String TOKEN_HEADER = "X-Order-Token";

    private final PaymentService paymentService;
    private final PaymentStatusLongPoll statusLongPoll;
    private final OrderService orderService;
    private final OrderDetailService orderDetailService;
    private final ShipmentViews shipmentViews;
    private final GuestCheckoutGuard guestGuard;

    public GuestCheckoutController(PaymentService paymentService, PaymentStatusLongPoll statusLongPoll,
                                   OrderService orderService, OrderDetailService orderDetailService,
                                   ShipmentViews shipmentViews, GuestCheckoutGuard guestGuard) {
        this.guestGuard = guestGuard;
        this.paymentService = paymentService;
        this.statusLongPoll = statusLongPoll;
        this.orderService = orderService;
        this.orderDetailService = orderDetailService;
        this.shipmentViews = shipmentViews;
    }

    @PostMapping("/checkout")
    public GuestCheckoutResponse checkout(@RequestHeader("Idempotency-Key") String idempotencyKey,
                                          @Valid @RequestBody CheckoutRequest request,
                                          HttpServletRequest servletRequest) {
        // Deneme sayacı ödeme işleminden önce, kendi kısa işleminde yazılır (aynı anda iki bağlantı tutulmaz).
        guestGuard.recordAttempt(servletRequest.getRemoteAddr(), request.email());
        return paymentService.initializeGuest(request, servletRequest.getRemoteAddr(), idempotencyKey);
    }

    @GetMapping("/orders/{orderId}")
    public OrderResponse order(@RequestHeader(TOKEN_HEADER) String token, @PathVariable Long orderId) {
        return shipmentViews.customer(List.of(orderService.findAccessible(OrderAccess.guest(token), orderId))).getFirst();
    }

    @GetMapping("/orders/{orderId}/details")
    public OrderDetailResponse details(@RequestHeader(TOKEN_HEADER) String token, @PathVariable Long orderId) {
        return orderDetailService.find(OrderAccess.guest(token), orderId);
    }

    @GetMapping("/orders/{orderId}/status")
    public DeferredResult<PaymentStatusResponse> status(@RequestHeader(TOKEN_HEADER) String token,
                                                        @PathVariable Long orderId,
                                                        @RequestParam(defaultValue = "0") long waitMs) {
        return statusLongPoll.status(OrderAccess.guest(token), orderId, waitMs);
    }

    @PostMapping("/orders/{orderId}/pay")
    public CheckoutResponse pay(@RequestHeader(TOKEN_HEADER) String token,
                                @PathVariable Long orderId,
                                @RequestHeader("Idempotency-Key") String idempotencyKey,
                                @Valid @RequestBody PayOrderRequest request,
                                HttpServletRequest servletRequest) {
        return paymentService.payGuestOrder(token, orderId, request, servletRequest.getRemoteAddr(), idempotencyKey);
    }

    @PostMapping("/orders/{orderId}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@RequestHeader(TOKEN_HEADER) String token, @PathVariable Long orderId) {
        paymentService.cancelPendingOrder(OrderAccess.guest(token), orderId);
    }
}
