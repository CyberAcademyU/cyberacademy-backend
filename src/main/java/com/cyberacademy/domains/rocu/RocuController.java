package com.cyberacademy.domains.rocu;

import com.cyberacademy.common.ApiResponse;
import com.cyberacademy.domains.auth.service.RateLimitService;
import com.cyberacademy.security.CurrentUserProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** Chat de Rocu. Requiere sesión (SecurityConfig): el límite y el coste se asignan por usuario. */
@RestController
@RequestMapping("/rocu")
public class RocuController {
    public record Turn(@NotBlank @Size(max = 1200) String question,
                       @NotBlank @Size(max = 4000) String answer) {}
    public record Chat(@NotBlank @Size(max = 1200) String message,
                       @NotNull @Size(max = 4) List<@NotNull @Valid Turn> history) {}

    private final GeminiService gemini;
    private final RateLimitService limits;
    private final AssessmentGuard assessments;
    private final CurrentUserProvider currentUser;

    public RocuController(GeminiService gemini, RateLimitService limits, AssessmentGuard assessments,
                          CurrentUserProvider currentUser) {
        this.gemini = gemini;
        this.limits = limits;
        this.assessments = assessments;
        this.currentUser = currentUser;
    }

    @PostMapping("/chat")
    public ApiResponse<String> chat(@Valid @RequestBody Chat chat) {
        limits.checkChat(currentUser.requireCurrentUser().getId());
        if (assessments.matches(chat.message())) return ApiResponse.ok("Respuesta de Rocu", AssessmentGuard.RESPONSE);
        return ApiResponse.ok("Respuesta de Rocu", gemini.reply(chat));
    }
}
