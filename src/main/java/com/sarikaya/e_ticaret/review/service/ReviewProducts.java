package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.review.ReviewException;
import org.springframework.stereotype.Component;

/**
 * Yorum uçlarında ürün görünürlüğü, ürün uçlarındaki kuralın aynısı: ürün yoksa ya da pasifse 404; test
 * ürünü yalnızca admin'e görünür, diğerlerine 404.
 */
@Component
public class ReviewProducts {
    private final ProductRepository products;

    public ReviewProducts(ProductRepository products) {
        this.products = products;
    }

    public Product requireVisible(long productId, boolean admin) {
        Product product = products.findByIdAndActiveTrue(productId).orElseThrow(ReviewException::productNotFound);
        if (product.isTestProduct() && !admin) {
            throw ReviewException.productNotFound();
        }
        return product;
    }
}
