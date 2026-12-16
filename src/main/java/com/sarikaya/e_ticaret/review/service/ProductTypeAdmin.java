package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.ResourceNotFoundException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin: ürün ve kategori türü seçimi, türü belirsiz ürünler (mutlak plan adım 15). Admin seçimi hiçbir otomatik
 * adımla ezilmez; seçimi kaldırmak ürünü otomatiğe (kategori, sonra yapay zekâ) döndürür.
 */
@Service
public class ProductTypeAdmin {
    static final int MAX_PAGE_SIZE = 100;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductTypes productTypes;
    private final AdminAudit audit;

    public ProductTypeAdmin(NamedParameterJdbcTemplate jdbc, ProductTypes productTypes, AdminAudit audit) {
        this.jdbc = jdbc;
        this.productTypes = productTypes;
        this.audit = audit;
    }

    /** Ürünün türü: types boşsa "Türü belirsiz". adminType: admin'in seçimi (yoksa null). */
    public record ProductType(long productId, String name, List<String> types, ProductTypes.Source source,
                              Float confidence, String adminType) {
    }

    public record CategoryType(long categoryId, String name, String adminType, List<String> fromName) {
    }

    public record UnknownProduct(long productId, String name, boolean active, List<String> categories) {
    }

    public record UnknownPage(List<UnknownProduct> items, int total, int page, int size) {
    }

    public List<ProductTypes.TypeOption> options() {
        return ProductTypes.OPTIONS;
    }

    @Transactional(readOnly = true)
    public ProductType productType(long productId) {
        Map<String, Object> row = product(productId, false);
        return toProductType(productId, row);
    }

    @Transactional
    public ProductType setProductType(long adminId, long productId, String type) {
        requireKeyOrNull(type);
        Map<String, Object> row = product(productId, true);
        String previousSource = (String) row.get("product_type_source");
        String previous = "ADMIN".equals(previousSource) ? (String) row.get("product_type") : null;
        if (type != null) {
            jdbc.update("""
                    UPDATE products SET product_type = :type, product_type_source = 'ADMIN',
                           product_type_confidence = NULL, product_type_name = NULL
                    WHERE id = :id""", new MapSqlParameterSource("type", type).addValue("id", productId));
        } else if (previous != null) {
            // Seçim kalkar: tür kategoriden ya da (ad yeniden sorulunca) yapay zekâdan gelir.
            jdbc.update("""
                    UPDATE products SET product_type = NULL, product_type_source = NULL,
                           product_type_confidence = NULL, product_type_name = NULL,
                           product_type_requested_name = NULL, product_type_requested_at = NULL
                    WHERE id = :id""", new MapSqlParameterSource("id", productId));
        }
        Map<String, Object> details = new HashMap<>();
        details.put("type", type);
        details.put("previous", previous);
        audit.record(adminId, "PRODUCT_TYPE_SET", "PRODUCT", String.valueOf(productId), details);
        return toProductType(productId, product(productId, false));
    }

    @Transactional
    public CategoryType setCategoryType(long adminId, long categoryId, String type) {
        requireKeyOrNull(type);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, product_type FROM categories WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", categoryId));
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Kategori bulunamadı.");
        }
        jdbc.update("UPDATE categories SET product_type = :type WHERE id = :id",
                new MapSqlParameterSource("type", type).addValue("id", categoryId));
        Map<String, Object> details = new HashMap<>();
        details.put("type", type);
        details.put("previous", rows.get(0).get("product_type"));
        audit.record(adminId, "CATEGORY_TYPE_SET", "CATEGORY", String.valueOf(categoryId), details);
        String name = (String) rows.get(0).get("name");
        return new CategoryType(categoryId, name, type, List.copyOf(ProductTypes.of(name)));
    }

    /** Kategoriler ve türleri (admin seçimi ve addan çıkan). */
    @Transactional(readOnly = true)
    public List<CategoryType> categories() {
        return jdbc.query("SELECT id, name, product_type FROM categories ORDER BY name, id", Map.of(),
                (rs, i) -> new CategoryType(rs.getLong("id"), rs.getString("name"), rs.getString("product_type"),
                        List.copyOf(ProductTypes.of(rs.getString("name")))));
    }

    /**
     * Türü belirsiz ürünler (admin seçimi yok, kategoriler ve yapay zekâ tür vermedi), ada göre. Tür Java'da
     * hesaplandığı için admin seçimi olmayan bütün ürünler taranır; sitedeki ürün sayısı (onlarca-yüzlerce) için
     * yeterli. Binlerce ürün olursa tür sütuna yazılarak SQL'e taşınmalı.
     */
    @Transactional(readOnly = true)
    public UnknownPage unknown(Integer page, Integer size) {
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null || size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        List<Map<String, Object>> candidates = jdbc.queryForList("""
                SELECT p.id, p.name, p.active FROM products p
                WHERE p.product_type_source IS DISTINCT FROM 'ADMIN'
                ORDER BY lower(p.name), p.id""", Map.of());
        List<Map<String, Object>> unknown = candidates.stream()
                .filter(r -> productTypes.resolve(((Number) r.get("id")).longValue()).source() == ProductTypes.Source.NONE)
                .toList();
        List<UnknownProduct> items = unknown.stream().skip((long) p * s).limit(s).map(r -> {
            long id = ((Number) r.get("id")).longValue();
            List<String> categories = jdbc.queryForList("""
                    SELECT c.name FROM categories c JOIN product_categories pc ON pc.category_id = c.id
                    WHERE pc.product_id = :id ORDER BY c.name""", new MapSqlParameterSource("id", id), String.class);
            return new UnknownProduct(id, (String) r.get("name"), Boolean.TRUE.equals(r.get("active")), categories);
        }).toList();
        return new UnknownPage(items, unknown.size(), p, s);
    }

    private ProductType toProductType(long productId, Map<String, Object> row) {
        ProductTypes.Resolution resolution = productTypes.resolve(productId);
        String adminType = "ADMIN".equals(row.get("product_type_source")) ? (String) row.get("product_type") : null;
        return new ProductType(productId, (String) row.get("name"), resolution.types().stream().sorted().toList(),
                resolution.source(), resolution.confidence(), adminType);
    }

    private Map<String, Object> product(long productId, boolean lock) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, product_type, product_type_source FROM products WHERE id = :id" + (lock ? " FOR UPDATE" : ""),
                new MapSqlParameterSource("id", productId));
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Ürün bulunamadı.");
        }
        return rows.get(0);
    }

    private static void requireKeyOrNull(String type) {
        if (type != null && !ProductTypes.isKey(type)) {
            throw new BadRequestException("Geçersiz ürün türü.");
        }
    }
}
