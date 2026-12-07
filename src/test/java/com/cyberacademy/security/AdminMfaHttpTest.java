package com.cyberacademy.security;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserRole;
import com.cyberacademy.domains.auth.service.RateLimitService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {AdminMfaController.class, AdminMfaHttpTest.TestRoutes.class},
        properties = "security.cors.allowed-origins=https://test.example")
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, AdminMfaHttpTest.TestRoutes.class})
class AdminMfaHttpTest {
    @RestController public static class TestRoutes {
        @GetMapping("/admin/test") public String admin() { return "admin"; }
        @GetMapping("/test-authenticated") public String authenticated() { return "authenticated"; }
    }

    @Autowired MockMvc mvc;
    @MockitoBean SessionService sessions;
    @MockitoBean CurrentUserProvider users;
    @MockitoBean AdminMfaService mfa;
    @MockitoBean RateLimitService limits;
    @MockitoBean PasswordTransportService transport;
    @MockitoBean PasswordService passwords;
    private final User admin = user(UserRole.ADMIN);
    private final User student = user(UserRole.STUDENT);
    private final SessionService.Status family = new SessionService.Status(UUID.randomUUID(), admin.getId(), 5000);

    @BeforeEach void setup() {
        when(sessions.authenticate("admin-cookie")).thenReturn(admin);
        when(sessions.authenticate("student-cookie")).thenReturn(student);
        when(sessions.status("admin-cookie")).thenReturn(family);
        when(users.requireCurrentUser()).thenReturn(admin);
        when(mfa.enforced()).thenReturn(true);
    }

    @Test void enforcementBlocksUnverifiedAdminButNeverStudent() throws Exception {
        mvc.perform(get("/admin/test").cookie(cookie("admin-cookie")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ADMIN_MFA_REQUIRED"));
        mvc.perform(get("/test-authenticated").cookie(cookie("admin-cookie")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/test-authenticated").cookie(cookie("student-cookie"))).andExpect(status().isOk());
        mvc.perform(get("/auth/admin-mfa/status").cookie(cookie("student-cookie"))).andExpect(status().isForbidden());
        mvc.perform(get("/auth/admin-mfa/status")).andExpect(status().isUnauthorized());
        verify(sessions, never()).status("student-cookie");
    }

    @Test void verificationUsesCurrentFamilyAndCsrfAndGrantsAreNotShared() throws Exception {
        var other = new SessionService.Status(UUID.randomUUID(), admin.getId(), 5000);
        when(sessions.authenticate("another-admin-cookie")).thenReturn(admin);
        when(sessions.status("another-admin-cookie")).thenReturn(other);
        mvc.perform(post("/auth/admin-mfa/verify").cookie(cookie("admin-cookie"))
                .contentType("application/json").content("{\"code\":\"000111\"}")).andExpect(status().isForbidden());
        verify(mfa, never()).verify(any(), any(), any());
        mvc.perform(post("/auth/admin-mfa/verify").cookie(cookie("admin-cookie"))
                .header("Origin", "https://test.example").header("X-Requested-With", "CyberAcademy")
                .contentType("application/json").content("{\"code\":\"000111\"}")).andExpect(status().isOk());
        verify(mfa).verify(admin, family, "000111");
        when(mfa.verified(family)).thenReturn(true);
        mvc.perform(get("/admin/test").cookie(cookie("admin-cookie"))).andExpect(status().isOk());
        mvc.perform(get("/admin/test").cookie(cookie("another-admin-cookie"))).andExpect(status().isForbidden());
    }

    @Test void disablingEnforcementPreservesPriorAccessAndDoesNotCheckGrant() throws Exception {
        when(mfa.enforced()).thenReturn(false);
        mvc.perform(get("/admin/test").cookie(cookie("admin-cookie"))).andExpect(status().isOk());
        verify(mfa, never()).verified(any());
    }

    private static Cookie cookie(String value) { return new Cookie(SessionCookies.ACCESS, value); }
    private static User user(UserRole role) {
        User u = new User(); u.setId(UUID.randomUUID()); u.setEmail(role.name()+"@example.com"); u.setRole(role); return u;
    }
}
