package com.sarikaya.e_ticaret.returns;

import com.sarikaya.e_ticaret.order.service.OrderAccess;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * İade talepleri. Müşteri: hesaplı sipariş /api/orders/** (giriş gerekir), misafir siparişi /api/guest/** ve
 * X-Order-Token başlığı (sipariş takip anahtarı). Admin: /api/admin/** (yalnız ADMIN). Erişimi olmayana sipariş
 * "bulunamadı" denir.
 */
@RestController
public class ReturnController {
    static final String TOKEN_HEADER = "X-Order-Token";

    private final ReturnService returns;

    public ReturnController(ReturnService returns) {
        this.returns = returns;
    }

    public record CreateRequest(String reason, List<ReturnService.NewItem> items) {
    }

    public record DecisionRequest(String action, String note) {
    }

    @GetMapping("/api/orders/{orderId}/returns")
    public ReturnService.OrderReturns mine(Authentication auth, @PathVariable long orderId) {
        return returns.forOrder(OrderAccess.user(auth.getName()), orderId);
    }

    @PostMapping("/api/orders/{orderId}/returns")
    @ResponseStatus(HttpStatus.CREATED)
    public ReturnService.RequestView createMine(Authentication auth, @PathVariable long orderId,
                                                @RequestBody CreateRequest request) {
        return returns.create(OrderAccess.user(auth.getName()), orderId, request.reason(), request.items());
    }

    @GetMapping("/api/guest/orders/{orderId}/returns")
    public ReturnService.OrderReturns guest(@RequestHeader(TOKEN_HEADER) String token, @PathVariable long orderId) {
        return returns.forOrder(OrderAccess.guest(token), orderId);
    }

    @PostMapping("/api/guest/orders/{orderId}/returns")
    @ResponseStatus(HttpStatus.CREATED)
    public ReturnService.RequestView createGuest(@RequestHeader(TOKEN_HEADER) String token, @PathVariable long orderId,
                                                 @RequestBody CreateRequest request) {
        return returns.create(OrderAccess.guest(token), orderId, request.reason(), request.items());
    }

    @GetMapping("/api/admin/returns")
    public ReturnService.AdminPage list(@RequestParam(required = false) String status,
                                        @RequestParam(required = false) Integer page,
                                        @RequestParam(required = false) Integer size) {
        return returns.list(status, page, size);
    }

    @GetMapping("/api/admin/returns/pending-count")
    public Map<String, Long> pendingCount() {
        return Map.of("count", returns.pendingCount());
    }

    @PostMapping("/api/admin/returns/{requestId}")
    public ReturnService.RequestView decide(@PathVariable long requestId, @AuthenticationPrincipal User user,
                                            @RequestBody DecisionRequest request) {
        return returns.decide(user.getId(), requestId, request.action(), request.note());
    }
}
