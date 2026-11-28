package com.crmji.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-Correlation-Id";
    public static String current() { return MDC.get("cid"); }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String cid = req.getHeader(HEADER);
        if (cid == null || !cid.matches("[A-Za-z0-9._-]{8,64}")) cid = UUID.randomUUID().toString();
        MDC.put("cid", cid);
        res.setHeader(HEADER, cid);
        try { chain.doFilter(req, res); } finally { MDC.remove("cid"); }
    }
}
