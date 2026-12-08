package com.sarikaya.e_ticaret.returns;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.order.entity.Order;
import com.sarikaya.e_ticaret.order.entity.OrderItem;
import com.sarikaya.e_ticaret.order.entity.OrderStatus;
import com.sarikaya.e_ticaret.order.repository.OrderRepository;
import com.sarikaya.e_ticaret.order.service.OrderAccess;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * İade talepleri (sahip kararı 2026-12-07, V36).
 * <ul>
 *   <li>Müşteri (hesap sahibi ya da takip anahtarlı misafir) teslim edilmiş ve ödemesi alınmış siparişte, teslimden
 *   sonra {@link #WINDOW} içinde ürün ürün talep açar. Bir ürün için toplam talep, alınan adedi geçemez (reddedilen
 *   talepler sayılmaz). Sipariş satırı kilitlenir; aynı anda iki talep fazla adet ayıramaz.</li>
 *   <li>Admin talebi onaylar ya da reddeder; onaylanan talebin parasını iyzico panelinden kendisi iade eder ve
 *   "para iade edildi" diye işaretler. Site iyzico'ya iade isteği göndermez, stok değişmez.</li>
 * </ul>
 * Sebep ve admin notu loglanmaz, denetim kaydına yazılmaz.
 */
@Service
public class ReturnService {
    public static final Duration WINDOW = Duration.ofDays(14);
    public static final int MAX_PAGE_SIZE = 50;
    private static final int MAX_ITEMS = 50;
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n]]");
    private static final Set<String> STATUSES = Set.of("REQUESTED", "APPROVED", "REJECTED", "REFUNDED");
    private static final String TARGET_TYPE = "RETURN_REQUEST";

    private final OrderRepository orders;
    private final NamedParameterJdbcTemplate jdbc;
    private final AdminAudit audit;
    private final EntityManager entityManager;

    public ReturnService(OrderRepository orders, NamedParameterJdbcTemplate jdbc, AdminAudit audit,
                         EntityManager entityManager) {
        this.orders = orders;
        this.jdbc = jdbc;
        this.audit = audit;
        this.entityManager = entityManager;
    }

    // ---- yanıtlar

    public record ItemView(long orderItemId, Long productId, String productName, BigDecimal price, int quantity) {
    }

    public record Returnable(long orderItemId, Long productId, String productName, BigDecimal price, int quantity,
                             int returnableQuantity) {
    }

    public record RequestView(long id, long orderId, String status, String reason, BigDecimal amount,
                              String adminNote, Instant createdAt, Instant decidedAt, Instant refundedAt,
                              List<ItemView> items) {
    }

    /**
     * @param canRequest     şu an talep açılabilir mi
     * @param blockedReason  açılamıyorsa kullanıcıya gösterilecek sebep (yoksa null)
     * @param deadline       son gün (teslim tarihi biliniyorsa)
     */
    public record OrderReturns(boolean canRequest, String blockedReason, Instant deliveredAt, Instant deadline,
                               List<Returnable> items, List<RequestView> requests) {
    }

    public record NewItem(Long orderItemId, Integer quantity) {
    }

    public record AdminPage(List<RequestView> items, long total) {
    }

    // ---- müşteri

    @Transactional(readOnly = true)
    public OrderReturns forOrder(OrderAccess access, long orderId) {
        Order order = orders.findById(orderId).filter(access::allows).orElseThrow(ReturnException::orderNotFound);
        return view(order);
    }

    @Transactional
    public RequestView create(OrderAccess access, long orderId, String reasonParam, List<NewItem> itemsParam) {
        String reason = clean(reasonParam);
        if (reason == null || reason.length() < 5 || reason.length() > 500) {
            throw ReturnException.badRequest("INVALID_REASON", "İade sebebi 5 ile 500 karakter arasında olmalıdır.");
        }
        if (itemsParam == null || itemsParam.isEmpty()) {
            throw ReturnException.badRequest("INVALID_ITEMS", "İade edilecek en az bir ürün seçin.");
        }
        if (itemsParam.size() > MAX_ITEMS) {
            throw ReturnException.badRequest("INVALID_ITEMS", "Tek talepte en çok " + MAX_ITEMS + " ürün seçilebilir.");
        }
        // Önce kilitsiz erişim kontrolü: yetkisiz istek siparişi kilitleyemez.
        Order order = orders.findById(orderId).filter(access::allows).orElseThrow(ReturnException::orderNotFound);
        // Sonra sipariş satırı kilitlenip yeniden okunur: aynı siparişe eşzamanlı iki talep sırayla işlenir,
        // adet iki kez ayrılmaz; durum kilitten sonraki güncel hâlidir.
        entityManager.refresh(order, LockModeType.PESSIMISTIC_WRITE);
        OrderReturns current = view(order);
        if (!current.canRequest()) {
            throw ReturnException.conflict("RETURN_NOT_ALLOWED", current.blockedReason());
        }
        Map<Long, Returnable> returnable = new HashMap<>();
        current.items().forEach(i -> returnable.put(i.orderItemId(), i));
        Set<Long> seen = new HashSet<>();
        BigDecimal amount = BigDecimal.ZERO;
        for (NewItem item : itemsParam) {
            if (item == null || item.orderItemId() == null || item.quantity() == null || !seen.add(item.orderItemId())) {
                throw ReturnException.badRequest("INVALID_ITEMS", "İade edilecek ürünler geçersiz.");
            }
            Returnable r = returnable.get(item.orderItemId());
            if (r == null) {
                throw ReturnException.badRequest("INVALID_ITEMS", "İade edilecek ürünler geçersiz.");
            }
            if (item.quantity() < 1) {
                throw ReturnException.badRequest("INVALID_ITEMS", "İade adedi en az 1 olmalıdır.");
            }
            if (item.quantity() > r.returnableQuantity()) {
                throw ReturnException.conflict("QUANTITY_EXCEEDED",
                        "\"" + r.productName() + "\" için en çok " + r.returnableQuantity() + " adet iade edilebilir.");
            }
            amount = amount.add(r.price().multiply(BigDecimal.valueOf(item.quantity())));
        }
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO return_requests (order_id, status, reason, amount)
                VALUES (:order, 'REQUESTED', :reason, :amount)""",
                new MapSqlParameterSource("order", orderId).addValue("reason", reason).addValue("amount", amount),
                key, new String[]{"id"});
        long id = key.getKey().longValue();
        for (NewItem item : itemsParam) {
            jdbc.update("""
                    INSERT INTO return_request_items (return_request_id, order_item_id, quantity)
                    VALUES (:id, :item, :qty)""",
                    new MapSqlParameterSource("id", id).addValue("item", item.orderItemId())
                            .addValue("qty", item.quantity()));
        }
        return requests("r.id = :id", new MapSqlParameterSource("id", id)).getFirst();
    }

    private OrderReturns view(Order order) {
        MapSqlParameterSource p = new MapSqlParameterSource("order", order.getId());
        List<RequestView> requests = requests("r.order_id = :order", p);
        Map<Long, Integer> reserved = new HashMap<>();
        for (RequestView r : requests) {
            if (!"REJECTED".equals(r.status())) {
                r.items().forEach(i -> reserved.merge(i.orderItemId(), i.quantity(), Integer::sum));
            }
        }
        List<Returnable> items = new ArrayList<>();
        int open = 0;
        for (OrderItem i : order.getItems()) {
            int left = Math.max(0, i.getQuantity() - reserved.getOrDefault(i.getId(), 0));
            open += left;
            items.add(new Returnable(i.getId(), i.getProductId(), i.getProductName(), i.getPrice(), i.getQuantity(), left));
        }
        items.sort((a, b) -> Long.compare(a.orderItemId(), b.orderItemId()));

        List<Instant> delivered = jdbc.query("""
                SELECT status_at FROM order_shipments WHERE order_id = :order AND status = 'DELIVERED'""", p,
                (rs, n) -> rs.getTimestamp("status_at").toInstant());
        Instant deliveredAt = delivered.isEmpty() ? null : delivered.getFirst();
        Instant deadline = deliveredAt == null ? null : deliveredAt.plus(WINDOW);
        Boolean paid = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM payments WHERE order_id = :order AND status IN ('PAID', 'REVIEW'))""",
                p, Boolean.class);

        String blocked = null;
        if (order.getStatus() != OrderStatus.DELIVERED) {
            blocked = "İade talebi yalnız teslim edilmiş siparişler için açılabilir.";
        } else if (!Boolean.TRUE.equals(paid)) {
            blocked = "Bu siparişin ödemesi alınmamış.";
        } else if (deliveredAt == null) {
            blocked = "Teslim tarihi bilinmediği için iade talebi açılamıyor. Lütfen bizimle iletişime geçin.";
        } else if (Instant.now().isAfter(deadline)) {
            blocked = "İade süresi (teslimden sonra 14 gün) doldu.";
        } else if (open == 0) {
            blocked = "Bu siparişteki tüm ürünler için zaten iade talebi var.";
        }
        return new OrderReturns(blocked == null, blocked, deliveredAt, deadline, items, requests);
    }

    // ---- admin

    @Transactional(readOnly = true)
    public AdminPage list(String statusParam, Integer pageParam, Integer sizeParam) {
        String status = statusParam == null || statusParam.isBlank() ? "REQUESTED" : statusParam;
        if (!"ALL".equals(status) && !STATUSES.contains(status)) {
            throw ReturnException.badRequest("INVALID_PARAMETER",
                    "Durum REQUESTED, APPROVED, REJECTED, REFUNDED ya da ALL olmalıdır.");
        }
        int size = Math.clamp(sizeParam == null ? 20 : sizeParam, 1, MAX_PAGE_SIZE);
        int page = Math.max(pageParam == null ? 0 : pageParam, 0);
        String where = "ALL".equals(status) ? "TRUE" : "r.status = :status";
        MapSqlParameterSource p = new MapSqlParameterSource("status", status).addValue("limit", size)
                .addValue("offset", (long) page * size);
        Long total = jdbc.queryForObject("SELECT count(*) FROM return_requests r WHERE " + where, p, Long.class);
        List<Long> ids = jdbc.queryForList("SELECT r.id FROM return_requests r WHERE " + where
                + " ORDER BY r.created_at, r.id LIMIT :limit OFFSET :offset", p, Long.class);
        List<RequestView> items = ids.isEmpty() ? List.of()
                : requests("r.id IN (:ids)", new MapSqlParameterSource("ids", ids));
        return new AdminPage(items, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public long pendingCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM return_requests WHERE status = 'REQUESTED'",
                new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    /** action: APPROVE (REQUESTED → APPROVED), REJECT (REQUESTED → REJECTED, not zorunlu), REFUNDED (APPROVED → REFUNDED). */
    @Transactional
    public RequestView decide(long adminId, long requestId, String action, String noteParam) {
        String note = clean(noteParam);
        if (note != null && note.length() > 500) {
            throw ReturnException.badRequest("INVALID_NOTE", "Not en çok 500 karakter olabilir.");
        }
        record Step(String from, String to, String audit) {
        }
        Step step = switch (action == null ? "" : action) {
            case "APPROVE" -> new Step("REQUESTED", "APPROVED", "RETURN_APPROVE");
            case "REJECT" -> new Step("REQUESTED", "REJECTED", "RETURN_REJECT");
            case "REFUNDED" -> new Step("APPROVED", "REFUNDED", "RETURN_REFUNDED");
            default -> throw ReturnException.badRequest("INVALID_PARAMETER", "İşlem geçersiz.");
        };
        if ("REJECT".equals(action) && note == null) {
            throw ReturnException.badRequest("INVALID_NOTE", "Ret için müşteriye gösterilecek bir sebep yazın.");
        }
        MapSqlParameterSource p = new MapSqlParameterSource("id", requestId);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, order_id, amount FROM return_requests WHERE id = :id FOR UPDATE", p);
        if (rows.isEmpty()) {
            throw ReturnException.requestNotFound();
        }
        Map<String, Object> row = rows.getFirst();
        if (!step.from().equals(row.get("status"))) {
            throw ReturnException.conflict("RETURN_STATE_CHANGED", switch (step.to()) {
                case "REFUNDED" -> "Yalnız onaylanmış talep \"para iade edildi\" diye işaretlenebilir.";
                default -> "Bu talep zaten karara bağlanmış.";
            });
        }
        p.addValue("status", step.to()).addValue("admin", adminId).addValue("note", note);
        if ("REFUNDED".equals(step.to())) {
            jdbc.update("""
                    UPDATE return_requests SET status = :status, refunded_at = now(), refunded_by = :admin,
                           admin_note = coalesce(:note, admin_note)
                     WHERE id = :id""", p);
        } else {
            jdbc.update("""
                    UPDATE return_requests SET status = :status, decided_at = now(), decided_by = :admin,
                           admin_note = :note
                     WHERE id = :id""", p);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("orderId", ((Number) row.get("order_id")).longValue());
        details.put("amount", row.get("amount").toString());
        audit.record(adminId, step.audit(), TARGET_TYPE, String.valueOf(requestId), details);
        return requests("r.id = :id", new MapSqlParameterSource("id", requestId)).getFirst();
    }

    // ---- ortak

    private List<RequestView> requests(String where, MapSqlParameterSource p) {
        Map<Long, List<ItemView>> items = new HashMap<>();
        jdbc.query("""
                SELECT i.return_request_id, i.order_item_id, oi.product_id, oi.product_name, oi.price, i.quantity
                  FROM return_request_items i
                  JOIN order_items oi ON oi.id = i.order_item_id
                  JOIN return_requests r ON r.id = i.return_request_id
                 WHERE """ + " " + where + " ORDER BY i.id", p, rs -> {
            items.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new ItemView(rs.getLong(2),
                    rs.getObject(3, Long.class), rs.getString(4), rs.getBigDecimal(5), rs.getInt(6)));
        });
        return jdbc.query("""
                SELECT r.id, r.order_id, r.status, r.reason, r.amount, r.admin_note, r.created_at, r.decided_at,
                       r.refunded_at
                  FROM return_requests r
                 WHERE """ + " " + where + " ORDER BY r.created_at, r.id", p, (rs, n) -> new RequestView(
                rs.getLong("id"), rs.getLong("order_id"), rs.getString("status"), rs.getString("reason"),
                rs.getBigDecimal("amount"), rs.getString("admin_note"), instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("decided_at")), instant(rs.getTimestamp("refunded_at")),
                items.getOrDefault(rs.getLong("id"), List.of())));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** Baş/son boşluk ve görünmez denetim karakterleri atılır (satır sonu kalır); boş metin null olur. */
    static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = CONTROL.matcher(s.replace("\r\n", "\n")).replaceAll("").strip();
        return t.isEmpty() ? null : t;
    }
}
