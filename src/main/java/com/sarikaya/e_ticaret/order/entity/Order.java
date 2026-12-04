package com.sarikaya.e_ticaret.order.entity;

import com.sarikaya.e_ticaret.user.entity.User;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "orders")
@Getter @Setter @NoArgsConstructor
public class Order {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Hesaplı siparişte sahibi; misafir siparişinde boş (o zaman guest* alanları dolu, bkz. V30). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    private User user;

    /** Misafirin e-postası (yalnız misafir siparişinde). */
    @Column(length = 254)
    private String guestEmail;

    /** Gizli takip anahtarının SHA-256 özeti (hex); anahtarın kendisi saklanmaz. */
    @Column(length = 64)
    private String guestTokenHash;

    /** Siparişi açan isteğin anahtarının SHA-256 özeti (aynı anahtarla tekrar deneme aynı siparişi bulur). */
    @Column(length = 64)
    private String guestRequestKeyHash;

    /** Siparişi veren misafirin IP adresi (kötüye kullanım sınırı için). */
    @Column(length = 45)
    private String guestIp;

    public boolean isGuest() {
        return user == null;
    }

    private String firstName;
    private String lastName;
    private String phone;
    private String city;
    private String district;
    private String neighborhood;
    @Column(length = 300)
    private String address;

    @Column(precision = 12, scale = 2)
    private BigDecimal total;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private OrderStatus status = OrderStatus.PAYMENT_PENDING;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderItem> items = new ArrayList<>();
}