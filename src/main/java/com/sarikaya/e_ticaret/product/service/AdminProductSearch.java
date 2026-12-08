package com.sarikaya.e_ticaret.product.service;

import com.sarikaya.e_ticaret.product.entity.Product;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Yönetici ürün listesi süzgeçleri (veritabanında uygulanır). Test ürünleri dahil, yalnız silinmemiş ürünler.
 *
 * @param query metin ürün adında, marka adında ya da kategori adında geçer (büyük/küçük harf fark etmez)
 * @param stock "in" stokta, "low" az kalan (LOW_STOCK_LIMIT altı), "out" tükenen; başka değer süzmez
 */
public record AdminProductSearch(String query, String stock) {
    /** Yönetim panelindeki "az kalan" sınırı (admin-panel AdminPanel.tsx LOW_STOCK_LIMIT ile aynı). */
    public static final int LOW_STOCK_LIMIT = 5;

    Specification<Product> toSpecification() {
        return (root, criteria, cb) -> {
            List<Predicate> where = new ArrayList<>();
            where.add(cb.isTrue(root.get("active")));
            if (query != null && !query.isBlank()) {
                String pattern = "%" + escape(fold(query.trim())) + "%";
                // Ürün birden çok kategoride olabilir; aynı ürün iki kez sayılmasın.
                criteria.distinct(true);
                where.add(cb.or(
                        cb.like(fold(cb, root.get("name")), pattern, '!'),
                        cb.like(fold(cb, root.join("brand", JoinType.LEFT).get("name")), pattern, '!'),
                        cb.like(fold(cb, root.join("categories", JoinType.LEFT).get("name")), pattern, '!')));
            }
            Predicate stockPredicate = stockPredicate(root.get("stock"), cb);
            if (stockPredicate != null) {
                where.add(stockPredicate);
            }
            return cb.and(where.toArray(Predicate[]::new));
        };
    }

    private Predicate stockPredicate(jakarta.persistence.criteria.Path<Integer> stockPath,
                                     jakarta.persistence.criteria.CriteriaBuilder cb) {
        var quantity = cb.coalesce(stockPath, 0);
        return switch (stock == null ? "" : stock) {
            case "in" -> cb.greaterThan(quantity, 0);
            case "low" -> cb.lessThan(quantity, LOW_STOCK_LIMIT);
            case "out" -> cb.lessThanOrEqualTo(quantity, 0);
            default -> null;
        };
    }

    /**
     * Türkçe I/ı/İ/i aynı harf sayılır (veritabanının lower() fonksiyonu Türkçe kuralını bilmez):
     * "ışık" araması "IŞIK"ı, "istanbul" araması "İstanbul"u bulur. İki taraf da aynı biçimde sadeleşir.
     */
    static String fold(String text) {
        return text.replace('I', 'i').replace('ı', 'i').replace('İ', 'i').toLowerCase(Locale.ROOT);
    }

    private static jakarta.persistence.criteria.Expression<String> fold(
            jakarta.persistence.criteria.CriteriaBuilder cb, jakarta.persistence.criteria.Expression<String> column) {
        return cb.lower(cb.function("translate", String.class, column, cb.literal("Iıİ"), cb.literal("iii")));
    }

    /** LIKE özel karakterleri (%, _) düz metin aransın; kaçış karakteri "!". */
    private static String escape(String text) {
        return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    AdminProductSearch withStock(String other) {
        return new AdminProductSearch(query, other);
    }
}
