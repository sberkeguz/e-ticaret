package com.sarikaya.e_ticaret.config;

import com.sarikaya.e_ticaret.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.web.filter.FormContentFilter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QA: gövde sınırı, gövdeyi okuyabilen ilk filtreden (Spring Boot'un FormContentFilter'ı, -9900) ve Spring
 * Security zincirinden (-100) önce çalışmalı; yoksa PUT/PATCH/DELETE form gövdesi sınırsız belleğe okunur.
 * Önceki sürüm bu testte hatalı sırayı (önce FormContentFilter) önkoşul olarak doğruluyordu; düzeltmeden
 * sonra sıra burada sabitlenir. ReviewBodyLimitFilterQaTest#formBodyOnPutIsNotReadPastTheLimitBeforeThisFilter
 * zinciri bu sırayla kurar.
 */
@IntegrationTest
class ReviewBodyLimitFilterOrderQaTest {
    @Autowired private ApplicationContext context;

    @Test
    void reviewBodyLimitRunsBeforeFormContentFilterAndSecurity() {
        var forms = context.getBeansOfType(FormContentFilter.class);
        assertEquals(1, forms.size(), "uygulamada FormContentFilter var");
        FormContentFilter form = forms.values().iterator().next();
        assertTrue(form instanceof Ordered, "Spring Boot'un sıralı FormContentFilter'ı");
        int formOrder = ((Ordered) form).getOrder();

        // Sunucuya gerçekten kaydedilen sıra: filtre yalnızca bu kayıt nesnesiyle eklenir.
        List<FilterRegistrationBean<?>> registrations = context.getBeansOfType(FilterRegistrationBean.class).values()
                .stream()
                .<FilterRegistrationBean<?>>map(r -> r)
                .filter(r -> r.getFilter() instanceof ReviewBodyLimitFilter)
                .toList();
        assertEquals(1, registrations.size(), "ReviewBodyLimitFilter tek bir kayıtla eklenmeli");
        int registeredOrder = registrations.getFirst().getOrder();

        assertTrue(registeredOrder < formOrder,
                "ReviewBodyLimitFilter " + registeredOrder + " < FormContentFilter " + formOrder);
        assertTrue(registeredOrder < -100, "Spring Security zincirinden (-100) önce: " + registeredOrder);
        assertEquals(ReviewBodyLimitFilter.ORDER, registeredOrder);
    }
}
