package org.gestionpastelera.ms_venta.config;

import feign.RequestInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Configuration
public class FeignConfig {

    private static final String INTERNAL_KEY_HEADER = "X-Internal-Service-Key";

    @Value("${internal.service.secret:}")
    private String internalServiceSecret;

    @Bean
    public RequestInterceptor authorizationHeaderForwarder() {
        return requestTemplate -> {
            if (internalServiceSecret != null && !internalServiceSecret.isBlank()) {
                requestTemplate.header(INTERNAL_KEY_HEADER, internalServiceSecret.trim());
            }
            ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attributes != null) {
                HttpServletRequest request = attributes.getRequest();
                String authorizationHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
                if (authorizationHeader != null && !authorizationHeader.isBlank()) {
                    requestTemplate.header(HttpHeaders.AUTHORIZATION, authorizationHeader);
                }
            }
        };
    }
}
