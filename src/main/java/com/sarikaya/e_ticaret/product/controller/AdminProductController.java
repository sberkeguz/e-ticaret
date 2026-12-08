package com.sarikaya.e_ticaret.product.controller;

import com.sarikaya.e_ticaret.product.dto.ProductRequest;
import com.sarikaya.e_ticaret.product.dto.ProductResponse;
import com.sarikaya.e_ticaret.product.service.AdminProductSearch;
import com.sarikaya.e_ticaret.product.service.ProductService;
import com.sarikaya.e_ticaret.product.dto.AdminProductPageResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/products")
public class AdminProductController {

    private final ProductService productService;

    public AdminProductController(ProductService productService) {
        this.productService = productService;
    }

    /** Ürün listesi, sayfa sayfa: /api/admin/products?page=0&size=20&q=elma&stock=low */
    @GetMapping
    public AdminProductPageResponse listProducts(@RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 @RequestParam(defaultValue = "") String q,
                                                 @RequestParam(defaultValue = "all") String stock) {
        return productService.adminSearch(new AdminProductSearch(q, stock), page, size);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ProductResponse createProduct(@Valid @RequestBody ProductRequest request) {
        return productService.create(request);
    }

    @PutMapping("/{id}")
    public ProductResponse updateProduct(@PathVariable Long id,
                                         @Valid @RequestBody ProductRequest request) {
        return productService.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteProduct(@PathVariable Long id) {
        productService.deactivate(id);
    }
}