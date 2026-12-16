package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.review.service.ProductTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Yapay zekânın ürün türü tahminini ürüne yazar (adım 15). Yok sayılan durumlar (ack edilir, DLQ'ya gitmez):
 * <ul>
 *   <li>ürün silinmiş;</li>
 *   <li>admin tür seçmiş (admin seçimi hiçbir zaman ezilmez);</li>
 *   <li>ürünün adı istekten sonra değişmiş (yeni ad için yeniden sorulur).</li>
 * </ul>
 * Model emin değilse (type null) ya da etiket bilinen türlerden birine çevrilemezse tür boş yazılır, ad yine
 * kaydedilir: aynı ad için tekrar sorulmaz, ürün "Türü belirsiz" listesinde kalır.
 */
@Component
public class ProductTypeHandler {
    private static final Logger log = LoggerFactory.getLogger(ProductTypeHandler.class);

    private final NamedParameterJdbcTemplate jdbc;

    public ProductTypeHandler(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void handle(ProductTypeEvents.Classified event) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, product_type_source FROM products WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", event.productId()));
        if (rows.isEmpty() || "ADMIN".equals(rows.get(0).get("product_type_source"))
                || !event.name().equals(rows.get(0).get("name"))) {
            return;
        }
        String key = null;
        if (event.type() != null) {
            Set<String> keys = ProductTypes.of(event.type());
            if (keys.size() == 1 && ProductTypes.isKey(keys.iterator().next())) {
                key = keys.iterator().next();
            } else {
                log.warn("Ürün türü etiketi bilinen bir türe çevrilemedi (ürün {}); tür boş bırakıldı", event.productId());
            }
        }
        jdbc.update("""
                UPDATE products SET product_type = :type, product_type_source = :source,
                       product_type_confidence = :confidence, product_type_name = :name
                 WHERE id = :id""", new MapSqlParameterSource("type", key)
                .addValue("source", key == null ? null : "AI")
                .addValue("confidence", (float) event.confidence())
                .addValue("name", event.name())
                .addValue("id", event.productId()));
    }
}
