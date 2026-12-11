package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.payment.entity.PaymentStatus;
import com.sarikaya.e_ticaret.user.entity.Role;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Yorum yazma hakkı. Hak hiçbir yerde saklanmaz, her istekte siparişlerden okunarak hesaplanır; bu yüzden
 * sipariş iptal ya da iade edilince hak ve "Satın aldı" rozeti kendiliğinden kalkar.
 * <p>
 * Sipariş ve ödeme tablolarına yalnızca kilitsiz okuma yapılır (yazma ve satır kilidi yok).
 * <ul>
 *   <li>CAN_REVIEW: kullanıcının bu ürünü içeren bir siparişi DELIVERED ve ödemesi alınmış (PAID/REVIEW).</li>
 *   <li>NOT_DELIVERED: böyle sipariş yok ama ödemesi alınmış PREPARING/SHIPPED bir sipariş var.</li>
 *   <li>NOT_PURCHASED: kalan her durum (iptal, süresi dolmuş, ödeme bekleyen, iade edilmiş...).</li>
 *   <li>ADMIN: admin mağazada yorum yazamaz; siparişe bakılmaz.</li>
 * </ul>
 * "Zaten yorum yazdı" durumu burada değil, yorum servisinde ayrıca bakılır.
 */
@Service
public class ReviewEligibility {
    public enum Result { CAN_REVIEW, NOT_DELIVERED, NOT_PURCHASED, ADMIN }

    private static final List<String> COLLECTED =
            PaymentStatus.COLLECTED.stream().map(Enum::name).sorted().toList();
    private static final List<String> AWAITING_DELIVERY =
            List.of(OrderStatus.PREPARING.name(), OrderStatus.SHIPPED.name());

    /** Kullanıcının bu ürünü içeren, ödemesi alınmış ve durumu verilen listede olan siparişi var mı. */
    private static final String PURCHASE_EXISTS = """
            EXISTS (SELECT 1
                      FROM orders o
                      JOIN order_items oi ON oi.order_id = o.id
                      JOIN payments p ON p.order_id = o.id
                     WHERE o.user_id = :userId
                       AND oi.product_id = :productId
                       AND p.status IN (:collected)
                       AND o.status IN (%s))""";

    private static final String EVALUATE_SQL = "SELECT "
            + PURCHASE_EXISTS.formatted(":delivered") + " AS delivered, "
            + PURCHASE_EXISTS.formatted(":awaiting") + " AS awaiting";

    private final NamedParameterJdbcTemplate jdbc;

    public ReviewEligibility(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Result evaluate(long userId, Role role, long productId) {
        if (role == Role.ADMIN) {
            return Result.ADMIN;
        }
        // SATIN ALMA ŞARTI KAPALI (sahip kararı 2026-12-11, ikinci kez): sipariş vermeden de yorum yazılır.
        // "Satın aldı" rozeti (verifiedPurchase) değişmedi. GERİ AÇMAK İÇİN: aşağıdaki satırları yorumdan çıkar,
        // "return Result.CAN_REVIEW;" satırını sil (ayrıca bkz. "SINIRSIZ YORUM" notları).
        //
        // Map<String, Object> row = jdbc.queryForMap(EVALUATE_SQL, params(userId, productId)
        //         .addValue("awaiting", AWAITING_DELIVERY));
        // if (Boolean.TRUE.equals(row.get("delivered"))) {
        //     return Result.CAN_REVIEW;
        // }
        // return Boolean.TRUE.equals(row.get("awaiting")) ? Result.NOT_DELIVERED : Result.NOT_PURCHASED;
        return Result.CAN_REVIEW;
    }

    /** "Satın aldı" rozeti ve admin ekranındaki "satın alma geçerli mi" bayrağı: yorum hakkıyla aynı koşul. */
    public boolean verifiedPurchase(long userId, long productId) {
        Boolean result = jdbc.queryForObject("SELECT " + PURCHASE_EXISTS.formatted(":delivered"),
                params(userId, productId), Boolean.class);
        return Boolean.TRUE.equals(result);
    }

    /**
     * "Satın aldı" rozetinin liste sorgularında satır başına kullanılan hali; {@link #verifiedPurchase} ile aynı
     * koşul. Sütun adları çağırandan gelir (ör. "r.user_id", "r.product_id"); durum adları enum sabitleridir,
     * kullanıcı girdisi SQL'e girmez.
     */
    public static String verifiedPurchaseSql(String userIdColumn, String productIdColumn) {
        return """
                EXISTS (SELECT 1
                          FROM orders o
                          JOIN order_items oi ON oi.order_id = o.id
                          JOIN payments p ON p.order_id = o.id
                         WHERE o.user_id = %s
                           AND oi.product_id = %s
                           AND p.status IN (%s)
                           AND o.status = '%s')""".formatted(userIdColumn, productIdColumn,
                String.join(", ", COLLECTED.stream().map(s -> "'" + s + "'").toList()), OrderStatus.DELIVERED.name());
    }

    private static MapSqlParameterSource params(long userId, long productId) {
        return new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("productId", productId)
                .addValue("collected", COLLECTED)
                .addValue("delivered", List.of(OrderStatus.DELIVERED.name()));
    }
}
