package com.sarikaya.e_ticaret.order.service;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.ResourceNotFoundException;
import com.sarikaya.e_ticaret.order.dto.OrderResponse;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.dto.OrderPageResponse;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.payment.repository.PaymentRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class OrderService {
    private final OrderRepository orders;
    private final PaymentRepository payments;

    public OrderService(OrderRepository orders, PaymentRepository payments) {
        this.orders = orders;
        this.payments = payments;
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> findAll() {
        return orders.findAllByOrderByCreatedAtDesc().stream().map(this::toResponse).toList();
    }

    /** Admin sipariş listesi, sayfa sayfa (en fazla 100'er). */
    @Transactional(readOnly = true)
    public OrderPageResponse findPage(int page, int size, String query, String username) {
        int safeSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        String like = "%" + (query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT)) + "%";
        Page<Order> found = orders.searchForAdmin(username == null ? "" : username.trim(), like,
                PageRequest.of(Math.max(page, 0), safeSize));
        return new OrderPageResponse(found.getContent().stream().map(this::toResponse).toList(),
                found.getNumber(), found.getSize(), found.getTotalElements(), found.getTotalPages());
    }

    private static final int MAX_PAGE_SIZE = 100;

    /** Tek sipariş (yönetici cevapları için); yoksa 404 "Sipariş bulunamadı.". */
    @Transactional(readOnly = true)
    public OrderResponse findOne(Long id) {
        return toResponse(orders.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Sipariş bulunamadı.")));
    }

    private OrderResponse toResponse(Order o) {
        return toResponse(o, false);
    }

    private OrderResponse toResponse(Order o, boolean paymentProcessing) {
        return new OrderResponse(o.getId(), o.getUser() == null ? null : o.getUser().getUsername(),
                o.getFirstName(), o.getLastName(),
                o.getPhone(), o.getCity(), o.getDistrict(), o.getNeighborhood(), o.getAddress(), o.getTotal(), o.getStatus(),
                o.getCreatedAt(),
                o.getItems().stream()
                        .map(i -> new OrderResponse.Item(i.getProductId(), i.getProductName(), i.getPrice(), i.getQuantity()))
                        .toList(),
                paymentProcessing, null, o.getGuestEmail());
    }


    /** Erişimi olan (ör. takip anahtarlı misafir) için tek sipariş; yoksa 404 "Sipariş bulunamadı.". */
    @Transactional(readOnly = true)
    public OrderResponse findAccessible(OrderAccess access, Long id) {
        Order order = orders.findById(id).filter(access::allows)
                .orElseThrow(() -> new ResourceNotFoundException("Sipariş bulunamadı."));
        return toResponse(order, !payments.findOrderIdsWithChargeInFlight(List.of(id)).isEmpty());
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> findMine(String username) {
        List<Order> myOrders = orders.findAllByUserUsernameOrderByCreatedAtDesc(username);

        Set<Long> processing = myOrders.isEmpty() ? Set.of()
                : new HashSet<>(payments.findOrderIdsWithChargeInFlight(myOrders.stream().map(Order::getId).toList()));
        List<OrderResponse> responses = new ArrayList<>();
        for (Order order : myOrders) {
            responses.add(toResponse(order, processing.contains(order.getId())));
        }
        return responses;
    }

    @Transactional
    public OrderResponse updateStatus(Long id, OrderStatus newStatus) {
        boolean isValid = newStatus != null && OrderStatus.ADMIN_SELECTABLE.contains(newStatus);
        if (!isValid) {
            throw new BadRequestException("Geçersiz sipariş durumu.");
        }

        Order order = orders.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Sipariş bulunamadı."));

        order.setStatus(newStatus);

        return toResponse(order);
    }
}