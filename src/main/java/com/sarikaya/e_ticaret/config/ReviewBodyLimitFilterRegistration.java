package com.sarikaya.e_ticaret.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ReviewBodyLimitFilter'ı sunucuya açık bir sırayla ekler ({@link ReviewBodyLimitFilter#ORDER}): gövdeyi
 * okuyabilecek FormContentFilter'dan ve Spring Security'den önce. Filtre bu kayıtla eklendiği için Spring
 * Boot onu ikinci kez (varsayılan, en son sırayla) eklemez.
 */
@Configuration(proxyBeanMethods = false)
public class ReviewBodyLimitFilterRegistration {

    @Bean
    FilterRegistrationBean<ReviewBodyLimitFilter> reviewBodyLimitFilterOrder(ReviewBodyLimitFilter filter) {
        FilterRegistrationBean<ReviewBodyLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setOrder(ReviewBodyLimitFilter.ORDER);
        return registration;
    }
}
