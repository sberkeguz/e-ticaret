package com.sarikaya.e_ticaret.product.service;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.brand.entity.Brand;
import com.sarikaya.e_ticaret.brand.repository.BrandRepository;
import com.sarikaya.e_ticaret.category.entity.Category;
import com.sarikaya.e_ticaret.category.repository.CategoryRepository;
import com.sarikaya.e_ticaret.product.dto.AdminProductPageResponse;
import com.sarikaya.e_ticaret.product.dto.ProductResponse;
import com.sarikaya.e_ticaret.product.entity.Product;
import com.sarikaya.e_ticaret.product.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Yönetici ürün listesi gerçek veritabanında: arama (ad/marka/kategori), stok süzgeci, sayılar, sayfalama.
 * Test kendi ürünlerini oluşturur ve sonda geri alır (@Transactional).
 */
@IntegrationTest
@Transactional
class AdminProductSearchTest {
    @Autowired private ProductService service;
    @Autowired private ProductRepository products;
    @Autowired private CategoryRepository categories;
    @Autowired private BrandRepository brands;

    private final String tag = "adm" + UUID.randomUUID().toString().substring(0, 8);
    private Category fruit;
    private Category winter;
    private Brand brand;

    @BeforeEach
    void createProducts() {
        fruit = category(tag + "-meyve");
        winter = category(tag + "-kis");
        brand = new Brand();
        brand.setName(tag + "-Marka");
        brand = brands.save(brand);

        product("elma", 5, Set.of(fruit, winter), brand, false, true);
        product("armut", 0, Set.of(fruit), null, false, true);
        product("kiraz", 3, Set.of(), brand, false, true);
        product("test", 12, Set.of(fruit), null, true, true);
        product("silinmiş", 1, Set.of(fruit), null, false, false);
    }

    @Test
    void searchMatchesNameBrandOrCategoryAndCountsEachProductOnce() {
        // Kategori adı: elma iki kategoride ama bir kez gelir; test ürünü de görünür, silinen görünmez.
        AdminProductPageResponse byCategory = search(tag + "-meyve", "all", 0, 50);
        assertEquals(List.of("test", "armut", "elma"), names(byCategory));
        assertEquals(3, byCategory.totalItems());

        // Marka adı, büyük/küçük harf fark etmez.
        assertEquals(List.of("kiraz", "elma"), names(search(tag + "-marka", "all", 0, 50)));
        // Ürün adı.
        assertEquals(List.of("kiraz"), names(search(tag + "-kiraz", "all", 0, 50)));
        // Etiketin tamamı: hepsi (kategori/marka adında geçer).
        assertEquals(4, search(tag, "all", 0, 50).totalItems());
    }

    @Test
    void stockFilterAndCounts() {
        AdminProductPageResponse low = search(tag, "low", 0, 50);
        assertEquals(List.of("kiraz", "armut"), names(low));
        assertEquals(List.of("test", "kiraz", "elma"), names(search(tag, "in", 0, 50)));
        assertEquals(List.of("armut"), names(search(tag, "out", 0, 50)));

        // Sayılar stok süzgecinden bağımsızdır, arama metnine uyar.
        assertEquals(new AdminProductPageResponse.Counts(4, 3, 2, 1), low.counts());
        assertEquals(new AdminProductPageResponse.Counts(1, 0, 1, 1), search(tag + "-armut", "all", 0, 50).counts());
    }

    @Test
    void resultIsPagedNewestFirst() {
        AdminProductPageResponse first = search(tag, "all", 0, 3);
        AdminProductPageResponse second = search(tag, "all", 1, 3);
        assertEquals(List.of("test", "kiraz", "armut"), names(first));
        assertEquals(List.of("elma"), names(second));
        assertEquals(4, first.totalItems());
        assertEquals(2, first.totalPages());
    }

    @Test
    void turkishDottedAndDotlessIMatchEachOther() {
        product("IŞIKLI LAMBA", 4, Set.of(), null, false, true);
        product("İstanbul çayı", 4, Set.of(), null, false, true);
        assertEquals(List.of("IŞIKLI LAMBA"), names(search(tag + "-ışıklı", "all", 0, 50)));
        assertEquals(List.of("IŞIKLI LAMBA"), names(search(tag + "-Işıklı lamba", "all", 0, 50)));
        assertEquals(List.of("İstanbul çayı"), names(search(tag + "-istanbul", "all", 0, 50)));
        assertEquals(List.of("İstanbul çayı"), names(search(tag + "-İSTANBUL ÇAYI", "all", 0, 50)));
    }

    @Test
    void hugePageNumberIsAnEmptyPageNotAnError() {
        AdminProductPageResponse page = search(tag, "all", Integer.MAX_VALUE, 60);
        assertEquals(List.of(), page.items());
        assertEquals(4, page.totalItems());
    }

    @Test
    void likeWildcardsAreSearchedAsText() {
        assertEquals(0, search(tag + "%", "all", 0, 50).totalItems());
        assertEquals(0, search("_" + tag.substring(1), "all", 0, 50).totalItems());
    }

    private AdminProductPageResponse search(String q, String stock, int page, int size) {
        return service.adminSearch(new AdminProductSearch(q, stock), page, size);
    }

    private List<String> names(AdminProductPageResponse page) {
        return page.items().stream().map(ProductResponse::name).map(name -> name.substring(tag.length() + 1)).toList();
    }

    private Category category(String name) {
        Category category = new Category();
        category.setName(name);
        return categories.save(category);
    }

    private void product(String name, int stock, Set<Category> cats, Brand productBrand, boolean test, boolean active) {
        Product product = new Product();
        product.setName(tag + "-" + name);
        product.setPrice(new BigDecimal("10.00"));
        product.setStock(stock);
        product.setCategories(new java.util.LinkedHashSet<>(cats));
        product.setBrand(productBrand);
        product.setTestProduct(test);
        product.setActive(active);
        products.save(product);
    }
}
