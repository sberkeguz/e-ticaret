package com.sarikaya.e_ticaret.product.service;

import com.sarikaya.e_ticaret.brand.repository.BrandRepository;
import com.sarikaya.e_ticaret.cart.repository.CartItemRepository;
import com.sarikaya.e_ticaret.category.repository.CategoryRepository;
import com.sarikaya.e_ticaret.exception.ResourceNotFoundException;
import com.sarikaya.e_ticaret.product.dto.ProductRequest;
import com.sarikaya.e_ticaret.product.dto.ProductResponse;
import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import com.sarikaya.e_ticaret.review.repository.ProductReviewStatsRepository;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import com.sarikaya.e_ticaret.product.dto.ProductPageResponse;
import com.sarikaya.e_ticaret.product.dto.AdminProductPageResponse;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.stream.Collectors;
import java.util.function.Function;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;

@Service
public class ProductService {

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final BrandRepository brandRepository;
    private final CartItemRepository cartItems;
    private final ProductReviewStatsRepository reviewStats;

    public ProductService(ProductRepository productRepository, CategoryRepository categoryRepository,
                          BrandRepository brandRepository, CartItemRepository cartItems,
                          ProductReviewStatsRepository reviewStats) {
        this.productRepository = productRepository;
        this.categoryRepository = categoryRepository;
        this.brandRepository = brandRepository;
        this.cartItems = cartItems;
        this.reviewStats = reviewStats;
    }

    @Transactional(readOnly = true)
    public List<ProductResponse> listActive(boolean includeTestProducts) {
        List<Product> products;
        if (includeTestProducts) {
            products = productRepository.findAllByActiveTrue();
        } else {
            products = productRepository.findAllByActiveTrueAndTestProductFalse();
        }

        return withRatings(products);
    }

    /** Mağaza listesi: filtreler veritabanında uygulanır, sonuç sayfa sayfa döner (en fazla 60'ar). */
    @Transactional(readOnly = true)
    public ProductPageResponse search(ProductSearch search, int page, int size) {
        var found = productRepository.findAll(search.toSpecification(),
                PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE), Sort.by("id")));
        return new ProductPageResponse(withRatings(found.getContent()),
                found.getNumber(), found.getSize(), found.getTotalElements(), found.getTotalPages());
    }

    private static final int MAX_PAGE_SIZE = 60;
    /** Çok büyük sayfa numarası (ör. 2147483647) veritabanı sınırını aşmasın; 60 × 100000 ürün yeter. */
    private static final int MAX_ADMIN_PAGE = 100_000;

    /** Yönetici listesi: arama ve stok süzgeci veritabanında, sayfa sayfa (en fazla 60'ar), en yeni ürün önce. */
    @Transactional(readOnly = true)
    public AdminProductPageResponse adminSearch(AdminProductSearch search, int page, int size) {
        var found = productRepository.findAll(search.toSpecification(),
                PageRequest.of(Math.clamp(page, 0, MAX_ADMIN_PAGE), Math.clamp(size, 1, MAX_PAGE_SIZE),
                        Sort.by(Sort.Direction.DESC, "id")));
        var counts = new AdminProductPageResponse.Counts(
                productRepository.count(search.withStock(null).toSpecification()),
                productRepository.count(search.withStock("in").toSpecification()),
                productRepository.count(search.withStock("low").toSpecification()),
                productRepository.count(search.withStock("out").toSpecification()));
        return new AdminProductPageResponse(withRatings(found.getContent()),
                found.getNumber(), found.getSize(), found.getTotalElements(), found.getTotalPages(), counts);
    }

    @Transactional(readOnly = true)
    public ProductResponse getActive(Long id, boolean includeTestProducts) {
        Product product = findActive(id);

        boolean hiddenFromThisUser = product.isTestProduct() && !includeTestProducts;
        if (hiddenFromThisUser) {
            throw new ResourceNotFoundException("Ürün bulunamadı.");
        }

        return withRatings(List.of(product)).getFirst();
    }

    /** Ürünlerin yorum sayılarını tek sorguda okur (ürün başına sorgu yok); yorumsuz ürün null/0 alır. */
    private List<ProductResponse> withRatings(List<Product> products) {
        if (products.isEmpty()) {
            return List.of();
        }
        Map<Long, ProductReviewStats> stats = reviewStats
                .findAllByProductIdIn(products.stream().map(Product::getId).toList()).stream()
                .collect(Collectors.toMap(ProductReviewStats::getProductId, Function.identity()));
        return products.stream().map(p -> ProductResponse.from(p, stats.get(p.getId()))).toList();
    }

    @Transactional
    public ProductResponse create(ProductRequest request) {
        Product product = new Product();
        copyRequest(request, product);
        return ProductResponse.from(productRepository.save(product));
    }

    @Transactional
    public ProductResponse update(Long id, ProductRequest request) {
        Product product = findActive(id);
        copyRequest(request, product);
        Product saved = productRepository.save(product);
        // Stok düşürüldüyse sepetler yeni stoğa uydurulur (tükendiyse ürün sepetlerden çıkar).
        cartItems.fitToStock(saved.getId(), saved.getStock() == null ? 0 : saved.getStock(), null);
        return withRatings(List.of(saved)).getFirst();
    }

    /** Satıştan kalkan ürün bütün sepetlerden de çıkar. */
    @Transactional
    public void deactivate(Long id) {
        Product product = findActive(id);
        product.setActive(false);
        productRepository.save(product);
        cartItems.fitToStock(product.getId(), 0, null);
    }

    private Product findActive(Long id) {
        return productRepository.findByIdAndActiveTrue(id)
                .orElseThrow(() -> new ResourceNotFoundException("Ürün bulunamadı."));
    }

    private void copyRequest(ProductRequest request, Product product) {
        product.setName(request.name());
        product.setDescription(request.description());
        product.setPrice(request.price());
        product.setStock(request.stock());
        product.setImageUrl(request.imageUrl());
        product.setOrigin(request.origin());
        product.setBrand(request.brandId() == null
                ? null
                : brandRepository.findById(request.brandId()).orElse(null));
        product.setCategories(request.categoryIds() == null
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(categoryRepository.findAllById(request.categoryIds())));

        if (request.testProduct() != null) {
            product.setTestProduct(request.testProduct());
        }
    }
}
