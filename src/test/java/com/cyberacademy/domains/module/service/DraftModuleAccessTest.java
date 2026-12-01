package com.cyberacademy.domains.module.service;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserRole;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.domains.module.model.CourseModule;
import com.cyberacademy.domains.module.model.StudentModuleProgress;
import com.cyberacademy.domains.module.repository.*;
import com.cyberacademy.exception.ResourceNotFoundException;
import com.cyberacademy.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DraftModuleAccessTest {
    private final CourseModuleRepository modules = mock(CourseModuleRepository.class);
    private final StudentModuleProgressRepository progress = mock(StudentModuleProgressRepository.class);
    private final CurrentUserProvider current = mock(CurrentUserProvider.class);
    private final ModuleService service = new ModuleService(modules, mock(ModuleSectionRepository.class), progress,
            mock(StudentSectionProgressRepository.class), mock(SectionQuestionRepository.class),
            mock(UserRepository.class), mock(SavedModuleRepository.class), current, mock(ApplicationEventPublisher.class));

    private final CourseModule draft = new CourseModule();
    private final User student = new User();

    DraftModuleAccessTest() {
        draft.setId(UUID.randomUUID());
        draft.setActive(false);
        student.setId(UUID.randomUUID());
        student.setRole(UserRole.STUDENT);
        when(modules.findById(draft.getId())).thenReturn(Optional.of(draft));
        when(current.requireCurrentUser()).thenReturn(student);
    }

    @Test void studentWithoutProgressCannotReadDraftModule() {
        assertThrows(ResourceNotFoundException.class, () -> service.getModule(draft.getId()));
        assertThrows(ResourceNotFoundException.class, () -> service.requireModuleAccess(student, draft));
    }

    @Test void studentKeepsHistoryOfModuleStartedBeforeUnpublishing() {
        when(progress.findByUserIdAndModuleId(student.getId(), draft.getId()))
                .thenReturn(Optional.of(new StudentModuleProgress()));
        assertDoesNotThrow(() -> service.requireModuleAccess(student, draft));
    }
}
