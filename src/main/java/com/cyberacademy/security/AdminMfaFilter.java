package com.cyberacademy.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/** Protect every admin-authenticated request, irrespective of the method used to create the session. */
final class AdminMfaFilter extends OncePerRequestFilter {
    private static final Set<String> PENDING_GET = Set.of("/auth/admin-mfa/status", "/auth/me", "/session");
    private static final Set<String> PENDING_POST = Set.of("/auth/admin-mfa/verify",
            "/auth/logout", "/auth/refresh", "/session/activity");

    private final AdminMfaService mfa;
    private final SessionService sessions;

    AdminMfaFilter(AdminMfaService mfa, SessionService sessions) {
        this.mfa = mfa;
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (!mfa.enforced() || auth == null || auth.getAuthorities().stream()
                .noneMatch(role -> role.getAuthority().equals("ROLE_ADMIN"))) {
            chain.doFilter(request, response);
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean permitted = switch (request.getMethod()) {
            case "GET" -> PENDING_GET.contains(path);
            case "POST" -> PENDING_POST.contains(path);
            default -> false;
        };
        if (permitted || mfa.verified(sessions.status(SessionCookies.read(request, SessionCookies.ACCESS)))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("""
            {"success":false,"code":"ADMIN_MFA_REQUIRED","message":"Verifica el segundo factor para continuar."}
            """);
    }
}
