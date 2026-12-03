package com.sarikaya.e_ticaret.product.dto;

import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import com.sarikaya.e_ticaret.review.service.ReviewQueryService;

import com.sarikaya.e_ticaret.product.entity.Product;

import com.sarikaya.e_ticaret.category.entity.Category;
import java.math.BigDecimal;
import java.util.List;

public record ProductResponse(
        Long id,
        String name,
        String description,
        BigDecimal price,
        Integer stock,
        String imageUrl,
        String origin,
        Long brandId,
        String brandName,
        List<Long> categoryIds,
        List<String> categoryNames,
        boolean testProduct,
        // Yayındaki yorumların ortalaması (tek ondalık, HALF_UP) ve puan sayısı; yorumsuz üründe null ve 0.
        BigDecimal averageRating,
        int ratingCount
) {
    /** Puan bilgisi olmadan (yeni oluşturulan ürün): averageRating null, ratingCount 0. */
    public static ProductResponse from(Product product) {
        return from(product, null);
    }

    /** @param stats ürünün yorum sayıları ya da yoksa null */
    public static ProductResponse from(Product product, ProductReviewStats stats) {
        int ratingCount = stats == null ? 0 : stats.getRatingCount();
        return new ProductResponse(
                product.getId(),
                product.getName(),
                product.getDescription(),
                product.getPrice(),
                product.getStock(),
                product.getImageUrl(),
                product.getOrigin(),
                product.getBrand() == null ? null : product.getBrand().getId(),
                product.getBrand() == null ? null : product.getBrand().getName(),
                product.getCategories().stream().map(Category::getId).sorted().toList(),
                product.getCategories().stream().map(Category::getName).sorted().toList(),
                product.isTestProduct(),
                stats == null ? null : ReviewQueryService.average(stats.getRatingSum(), ratingCount),
                ratingCount
        );
    }
}
