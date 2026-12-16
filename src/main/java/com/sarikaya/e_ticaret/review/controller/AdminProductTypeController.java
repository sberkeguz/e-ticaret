package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.review.service.ProductTypeAdmin;
import com.sarikaya.e_ticaret.review.service.ProductTypes;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Admin: ürün türü (adım 15). Yetki SecurityConfig'teki "/api/admin/**" kuralından gelir. */
@RestController
public class AdminProductTypeController {
    private final ProductTypeAdmin admin;

    public AdminProductTypeController(ProductTypeAdmin admin) {
        this.admin = admin;
    }

    /** type null: admin seçimini kaldır (otomatiğe dön). */
    public record TypeRequest(String type) {
    }

    @GetMapping("/api/admin/product-types")
    public List<ProductTypes.TypeOption> options() {
        return admin.options();
    }

    @GetMapping("/api/admin/product-types/unknown")
    public ProductTypeAdmin.UnknownPage unknown(@RequestParam(required = false) Integer page,
                                                @RequestParam(required = false) Integer size) {
        return admin.unknown(page, size);
    }

    @GetMapping("/api/admin/product-types/categories")
    public List<ProductTypeAdmin.CategoryType> categories() {
        return admin.categories();
    }

    @GetMapping("/api/admin/products/{id}/type")
    public ProductTypeAdmin.ProductType productType(@PathVariable long id) {
        return admin.productType(id);
    }

    @PutMapping("/api/admin/products/{id}/type")
    public ProductTypeAdmin.ProductType setProductType(@AuthenticationPrincipal User user, @PathVariable long id,
                                                       @RequestBody(required = false) TypeRequest request) {
        return admin.setProductType(user.getId(), id, request == null ? null : request.type());
    }

    @PutMapping("/api/admin/categories/{id}/type")
    public ProductTypeAdmin.CategoryType setCategoryType(@AuthenticationPrincipal User user, @PathVariable long id,
                                                         @RequestBody(required = false) TypeRequest request) {
        return admin.setCategoryType(user.getId(), id, request == null ? null : request.type());
    }
}
