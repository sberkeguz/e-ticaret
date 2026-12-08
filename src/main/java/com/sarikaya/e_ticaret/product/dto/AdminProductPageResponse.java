package com.sarikaya.e_ticaret.product.dto;

import java.util.List;

/**
 * Yönetici ürün listesi, sayfa sayfa. Sayılar arama metnine uyan ürünlerdir (stok süzgecinden bağımsız):
 * kartlar "toplam / stokta / az kalan / tükenen" gösterir.
 */
public record AdminProductPageResponse(List<ProductResponse> items, int page, int size, long totalItems, int totalPages,
                                       Counts counts) {
    public record Counts(long all, long inStock, long lowStock, long outOfStock) {
    }
}
