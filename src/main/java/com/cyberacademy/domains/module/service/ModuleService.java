package com.cyberacademy.domains.module.service;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.exception.BadRequestException;
import com.cyberacademy.exception.ConflictException;
import com.cyberacademy.exception.ResourceNotFoundException;
import com.cyberacademy.domains.module.dto.*;
import com.cyberacademy.domains.module.model.*;
import com.cyberacademy.domains.module.repository.CourseModuleRepository;
import com.cyberacademy.domains.module.repository.ModuleSectionRepository;
import com.cyberacademy.domains.module.repository.SavedModuleRepository;
import com.cyberacademy.domains.module.repository.SectionQuestionRepository;
import com.cyberacademy.domains.module.repository.StudentModuleProgressRepository;
import com.cyberacademy.domains.module.repository.StudentSectionProgressRepository;
import com.cyberacademy.security.CurrentUserProvider;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ModuleService {

    /** Intentos de la práctica antes de que el módulo quede cerrado sin aprobar. */
    public static final int MAX_PRACTICE_ATTEMPTS = 1;

    private static final BigDecimal TOTAL_WEIGHT = new BigDecimal("100.00");

    /** Orden de presentación: teoría 1..3 y después la práctica. */
    private static final Comparator<ModuleSection> SECTION_ORDER = Comparator
            .comparingInt((ModuleSection s) -> s.getSectionType() == SectionType.THEORY ? 0 : 1)
            .thenComparingInt(ModuleSection::getSectionOrder);

    private final CourseModuleRepository moduleRepository;
    private final ModuleSectionRepository sectionRepository;
    private final StudentModuleProgressRepository moduleProgressRepository;
    private final StudentSectionProgressRepository sectionProgressRepository;
    private final SectionQuestionRepository questionRepository;
    private final UserRepository userRepository;
    private final SavedModuleRepository savedModuleRepository;
    private final CurrentUserProvider currentUserProvider;
    private final ApplicationEventPublisher events;

    public ModuleService(CourseModuleRepository moduleRepository,
                         ModuleSectionRepository sectionRepository,
                         StudentModuleProgressRepository moduleProgressRepository,
                         StudentSectionProgressRepository sectionProgressRepository,
                         SectionQuestionRepository questionRepository,
                         UserRepository userRepository,
                         SavedModuleRepository savedModuleRepository,
                         CurrentUserProvider currentUserProvider,
                         ApplicationEventPublisher events) {
        this.moduleRepository = moduleRepository;
        this.sectionRepository = sectionRepository;
        this.moduleProgressRepository = moduleProgressRepository;
        this.sectionProgressRepository = sectionProgressRepository;
        this.questionRepository = questionRepository;
        this.userRepository = userRepository;
        this.savedModuleRepository = savedModuleRepository;
        this.currentUserProvider = currentUserProvider;
        this.events = events;
    }

    // =========================================================================
    // Catálogo de módulos
    // =========================================================================

    @Transactional(readOnly = true)
    public List<ModuleResponse> listModules(boolean includeInactive) {
        List<CourseModule> modules = includeInactive
                ? moduleRepository.findAllByOrderByOrderIndexAsc()
                : moduleRepository.findByActiveTrueOrderByOrderIndexAsc();

        if (modules.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<ModuleSection>> sectionsByModule =
                loadSections(modules.stream().map(CourseModule::getId).toList());

        return modules.stream()
                .map(module -> toModuleResponse(module, sectionsByModule.getOrDefault(module.getId(), List.of())))
                .toList();
    }

    @Transactional(readOnly = true)
    public ModuleResponse getModule(UUID moduleId) {
        CourseModule module = findModule(moduleId);
        if (!module.isActive()) {
            User user = currentUserProvider.requireCurrentUser();
            if (user.getRole() != com.cyberacademy.domains.auth.model.UserRole.ADMIN) requireInactiveModuleHistory(user, module);
        }
        return toModuleResponse(module, sortedSections(moduleId));
    }

    @Transactional
    public ModuleResponse createModule(CreateModuleRequest request) {
        String code = request.getCode().trim().toUpperCase(Locale.ROOT);

        if (moduleRepository.existsByCodeIgnoreCase(code)) {
            throw new ConflictException("Ya existe un módulo con el código " + code);
        }

        CourseModule module = new CourseModule();
        module.setCode(code);
        module.setTitle(request.getTitle().trim());
        module.setDescription(request.getDescription());
        module.setCover(ModuleCover.normalize(request.getCover()));
        if (request.getOrderIndex() != null) {
            module.setOrderIndex(request.getOrderIndex());
        }
        if (request.getPassingScore() != null) {
            module.setPassingScore(request.getPassingScore());
        }

        // El trigger trg_modules_default_sections crea las 3 teorías + 1 práctica
        moduleRepository.saveAndFlush(module);
        if (module.isActive()) events.publishEvent(new ModuleCreatedEvent(module.getId(), module.getTitle()));
        events.publishEvent(new PublicCatalogChangedEvent());

        return toModuleResponse(module, sortedSections(module.getId()));
    }

    @Transactional
    public ModuleResponse updateModule(UUID moduleId, UpdateModuleRequest request) {
        CourseModule module = findModule(moduleId);

        if (request.getTitle() != null) {
            module.setTitle(request.getTitle().trim());
        }
        if (request.getDescription() != null) {
            module.setDescription(request.getDescription());
        }
        if (request.getCover() != null) {
            module.setCover(ModuleCover.normalize(request.getCover()));
        }
        if (request.getOrderIndex() != null) {
            module.setOrderIndex(request.getOrderIndex());
        }
        if (request.getPassingScore() != null) {
            module.setPassingScore(request.getPassingScore());
        }
        if (request.getActive() != null) {
            module.setActive(request.getActive());
        }
        module.setUpdatedAt(OffsetDateTime.now());

        moduleRepository.save(module);
        events.publishEvent(new PublicCatalogChangedEvent());
        return toModuleResponse(module, sortedSections(moduleId));
    }

    @Transactional
    public SectionResponse updateSection(UUID moduleId, UUID sectionId, UpdateSectionRequest request) {
        findModule(moduleId);

        if (request.getTitle() == null && request.getWeightPercent() == null) {
            throw new BadRequestException("Debes enviar al menos el título o el peso de la sección");
        }

        ModuleSection section = sectionRepository.findByIdAndModuleId(sectionId, moduleId)
                .orElseThrow(() -> new ResourceNotFoundException("La sección no pertenece a este módulo"));

        if (request.getTitle() != null && !request.getTitle().isBlank()) {
            section.setTitle(request.getTitle().trim());
        }

        if (request.getWeightPercent() != null) {
            section.setWeightPercent(request.getWeightPercent());

            BigDecimal total = sectionRepository.findByModuleId(moduleId).stream()
                    .map(ModuleSection::getWeightPercent)
                    .filter(Objects::nonNull)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            if (total.compareTo(TOTAL_WEIGHT) != 0) {
                throw new BadRequestException(
                        "Los pesos de las 4 secciones deben sumar 100. Suma resultante: "
                                + total.stripTrailingZeros().toPlainString());
            }
        }

        section.setUpdatedAt(OffsetDateTime.now());
        sectionRepository.save(section);
        events.publishEvent(new PublicCatalogChangedEvent());

        return toSectionResponse(section);
    }

    /**
     * Actualiza los pesos de todas las secciones de un módulo en una sola operación.
     * La base de datos recalcula automáticamente las notas ya registradas (V4).
     */
    @Transactional
    public List<SectionResponse> updateSectionWeights(UUID moduleId, UpdateWeightsRequest request) {
        findModule(moduleId);

        List<ModuleSection> sections = sectionRepository.findByModuleId(moduleId);
        Map<UUID, ModuleSection> byId = sections.stream()
                .collect(Collectors.toMap(ModuleSection::getId, section -> section));

        if (request.getWeights().size() != sections.size()) {
            throw new BadRequestException(
                    "Debes enviar el peso de las " + sections.size() + " secciones del módulo");
        }

        Set<UUID> received = new HashSet<>();
        BigDecimal total = BigDecimal.ZERO;

        for (UpdateWeightsRequest.SectionWeight item : request.getWeights()) {
            ModuleSection section = byId.get(item.getSectionId());
            if (section == null) {
                throw new BadRequestException(
                        "La sección " + item.getSectionId() + " no pertenece a este módulo");
            }
            if (!received.add(item.getSectionId())) {
                throw new BadRequestException("La sección " + item.getSectionId() + " está repetida");
            }

            section.setWeightPercent(item.getWeightPercent());
            section.setUpdatedAt(OffsetDateTime.now());
            total = total.add(item.getWeightPercent());
        }

        if (total.compareTo(TOTAL_WEIGHT) != 0) {
            throw new BadRequestException("Los pesos deben sumar 100. Suma enviada: "
                    + total.stripTrailingZeros().toPlainString());
        }

        sectionRepository.saveAll(sections);

        return sections.stream().sorted(SECTION_ORDER).map(this::toSectionResponse).toList();
    }

    // =========================================================================
    // Progreso
    // =========================================================================

    @Transactional(readOnly = true)
    public List<ModuleSummaryResponse> listMyProgress() {
        return listProgressFor(currentUserProvider.requireCurrentUser());
    }

    @Transactional(readOnly = true)
    public List<ModuleSummaryResponse> listStudentProgress(UUID userId) {
        User student = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("Estudiante no encontrado"));
        return listProgressFor(student);
    }

    /** Conserva el endpoint anterior sin permitir borrar intentos ya realizados. */
    @Transactional
    public List<ModuleSummaryResponse> resetPracticeAttempts(UUID userId, UUID moduleId) {
        throw new ConflictException("La práctica tiene un único intento y no se puede reanudar.");
    }

    @Transactional(readOnly = true)
    public ModuleProgressResponse getMyProgress(UUID moduleId) {
        User student = currentUserProvider.requireCurrentUser();
        requireModuleAccess(student, findModule(moduleId));
        return buildProgress(moduleId, student);
    }

    // =========================================================================
    // Módulos guardados
    // =========================================================================

    /** Guardar es idempotente. Solo se pueden guardar módulos publicados. */
    @Transactional
    public void saveModule(UUID moduleId) {
        CourseModule module = findModule(moduleId);
        if (!module.isActive()) {
            throw new ResourceNotFoundException("Módulo no encontrado");
        }
        UUID userId = currentUserProvider.requireCurrentUser().getId();
        if (!savedModuleRepository.existsByUserIdAndModuleId(userId, moduleId)) {
            savedModuleRepository.save(new SavedModule(userId, moduleId));
        }
    }

    @Transactional
    public void unsaveModule(UUID moduleId) {
        savedModuleRepository.deleteByUserIdAndModuleId(currentUserProvider.requireCurrentUser().getId(), moduleId);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private List<ModuleSummaryResponse> listProgressFor(User student) {
        List<StudentModuleProgress> progresses = moduleProgressRepository.findByUserId(student.getId());
        Map<UUID, StudentModuleProgress> progressByModule = progresses.stream()
                .collect(Collectors.toMap(p -> p.getModule().getId(), p -> p));

        // Se muestran los módulos activos y también los inactivos donde el estudiante
        // ya tiene historial, para no ocultarle notas pasadas.
        List<CourseModule> modules = moduleRepository.findAllByOrderByOrderIndexAsc().stream()
                .sorted(Comparator.comparingInt(CourseModule::getOrderIndex).thenComparing(CourseModule::getId))
                .filter(module -> module.isActive() || progressByModule.containsKey(module.getId()))
                .toList();

        if (modules.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<ModuleSection>> sectionsByModule =
                loadSections(modules.stream().map(CourseModule::getId).toList());
        Set<UUID> saved = savedModuleRepository.findByUserId(student.getId()).stream()
                .map(SavedModule::getModuleId)
                .collect(Collectors.toSet());

        Map<UUID, List<StudentSectionProgress>> itemsByProgress = progresses.isEmpty()
                ? Map.of()
                : sectionProgressRepository
                    .findByModuleProgressIdIn(progresses.stream().map(StudentModuleProgress::getId).toList())
                    .stream()
                    .collect(Collectors.groupingBy(sp -> sp.getModuleProgress().getId()));

        Set<UUID> lockedModules = lockedModules(modules, progressByModule);
        return modules.stream()
                .map(module -> {
                    StudentModuleProgress progress = progressByModule.get(module.getId());
                    List<StudentSectionProgress> items = progress == null
                            ? List.of()
                            : itemsByProgress.getOrDefault(progress.getId(), List.of());
                    return toSummary(module, sectionsByModule.getOrDefault(module.getId(), List.of()), progress, items,
                            saved.contains(module.getId()), lockedModules.contains(module.getId()));
                })
                .toList();
    }

    private ModuleProgressResponse buildProgress(UUID moduleId, User student) {
        CourseModule module = findModule(moduleId);
        List<ModuleSection> sections = sortedSections(moduleId);

        StudentModuleProgress progress = moduleProgressRepository
                .findByUserIdAndModuleId(student.getId(), moduleId)
                .orElse(null);

        List<StudentSectionProgress> items = progress == null
                ? List.of()
                : sectionProgressRepository.findByModuleProgressId(progress.getId());

        boolean saved = savedModuleRepository.existsByUserIdAndModuleId(student.getId(), moduleId);
        return new ModuleProgressResponse(toSummary(module, sections, progress, items, saved, false),
                toSectionProgress(sections, items, module.getPassingScore()));
    }

    private ModuleSummaryResponse toSummary(CourseModule module,
                                            List<ModuleSection> sections,
                                            StudentModuleProgress progress,
                                            List<StudentSectionProgress> items,
                                            boolean saved, boolean locked) {
        Map<UUID, StudentSectionProgress> bySection = items.stream()
                .collect(Collectors.toMap(sp -> sp.getSection().getId(), sp -> sp, (a, b) -> a));

        long completedSections = 0;
        int practiceAttempts = 0;

        for (ModuleSection section : sections) {
            StudentSectionProgress item = bySection.get(section.getId());
            if (item != null && item.getStatus() == ProgressStatus.COMPLETED) {
                completedSections++;
            }
            if (item != null && section.getSectionType() == SectionType.PRACTICE) {
                practiceAttempts = item.getAttempts();
            }
        }

        // Cada sesión cuenta igual: 3 teorías = 75% y la práctica = 100%.
        BigDecimal progressPercent = sections.isEmpty()
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(completedSections)
                    .multiply(BigDecimal.valueOf(100))
                    .divide(BigDecimal.valueOf(sections.size()), 2, RoundingMode.HALF_UP);

        ProgressStatus status = progress == null ? ProgressStatus.NOT_STARTED : progress.getStatus();
        BigDecimal score = progress == null ? null : progress.getScore();

        return new ModuleSummaryResponse(
                module.getId(),
                module.getCode(),
                module.getTitle(),
                module.getDescription(),
                module.getCover(),
                module.getOrderIndex(),
                status,
                score,
                module.getPassingScore(),
                sections.size(),
                completedSections,
                progressPercent,
                status == ProgressStatus.COMPLETED,
                progress == null ? null : progress.getStartedAt(),
                progress == null ? null : progress.getCompletedAt(),
                progress == null || progress.getStartedAt() == null ? null : progress.getUpdatedAt(),
                saved,
                locked,
                practiceAttempts,
                MAX_PRACTICE_ATTEMPTS);
    }

    static Set<UUID> lockedModules(List<CourseModule> modules, Map<UUID, StudentModuleProgress> progressByModule) {
        Set<UUID> locked = new HashSet<>();
        boolean previousFinished = true;
        for (CourseModule module : modules) {
            if (!module.isActive()) continue;
            if (!previousFinished) locked.add(module.getId());
            StudentModuleProgress progress = progressByModule.get(module.getId());
            previousFinished = previousFinished && progress != null
                    && (progress.getStatus() == ProgressStatus.COMPLETED || progress.getStatus() == ProgressStatus.FAILED);
        }
        return locked;
    }

    /**
     * Un módulo inactivo (borrador o despublicado) solo lo ve el estudiante que ya lo empezó,
     * para conservar su historial. Para el resto no existe: se responde 404, igual que con un id
     * desconocido, para no revelar borradores.
     */
    private void requireInactiveModuleHistory(User student, CourseModule target) {
        if (moduleProgressRepository.findByUserIdAndModuleId(student.getId(), target.getId()).isEmpty()) {
            throw new ResourceNotFoundException("Módulo no encontrado");
        }
    }

    public void requireModuleAccess(User student, CourseModule target) {
        if (!target.isActive()) {
            requireInactiveModuleHistory(student, target);
            return;
        }
        List<CourseModule> modules = moduleRepository.findByActiveTrueOrderByOrderIndexAsc().stream()
                .sorted(Comparator.comparingInt(CourseModule::getOrderIndex).thenComparing(CourseModule::getId)).toList();
        Map<UUID, StudentModuleProgress> progress = moduleProgressRepository.findByUserId(student.getId()).stream()
                .collect(Collectors.toMap(p -> p.getModule().getId(), p -> p));
        if (lockedModules(modules, progress).contains(target.getId())) {
            throw new ConflictException("Debes terminar los módulos anteriores para acceder a este módulo.");
        }
    }

    private List<SectionProgressResponse> toSectionProgress(List<ModuleSection> sections,
                                                            List<StudentSectionProgress> items,
                                                            BigDecimal passingScore) {
        Map<UUID, StudentSectionProgress> bySection = items.stream()
                .collect(Collectors.toMap(sp -> sp.getSection().getId(), sp -> sp, (a, b) -> a));

        // El módulo termina al aprobar la práctica o al agotar sus intentos.
        boolean moduleFinished = sections.stream()
                .filter(section -> section.getSectionType() == SectionType.PRACTICE)
                .map(section -> bySection.get(section.getId()))
                .anyMatch(item -> isClosed(item, passingScore));

        List<SectionProgressResponse> result = new ArrayList<>();
        boolean allPreviousCompleted = true;

        for (ModuleSection section : sections) {
            StudentSectionProgress item = bySection.get(section.getId());
            ProgressStatus status = item == null ? ProgressStatus.NOT_STARTED : item.getStatus();
            boolean completed = status == ProgressStatus.COMPLETED;

            // Solo la primera sesión pendiente está abierta (orden estricto). La práctica
            // enviada sigue abierta mientras no esté aprobada y le queden intentos.
            boolean retryable = completed && section.getSectionType() == SectionType.PRACTICE;
            boolean accessible = !moduleFinished && (!completed || retryable) && allPreviousCompleted;
            boolean locked = !accessible && !completed;

            result.add(new SectionProgressResponse(
                    section.getId(),
                    section.getSectionType(),
                    section.getSectionOrder(),
                    section.getTitle(),
                    section.getWeightPercent(),
                    status,
                    item == null ? null : item.getScore(),
                    item == null ? 0 : item.getAttempts(),
                    item == null ? null : item.getCompletedAt(),
                    accessible,
                    locked,
                    (int) questionRepository.countBySectionId(section.getId())));

            allPreviousCompleted = allPreviousCompleted && completed;
        }

        return result;
    }

    /** Práctica cerrada: aprobada o sin intentos restantes. */
    static boolean isClosed(StudentSectionProgress practice, BigDecimal passingScore) {
        return isPassed(practice, passingScore)
                || (practice != null && practice.getStatus() == ProgressStatus.COMPLETED
                    && practice.getAttempts() >= MAX_PRACTICE_ATTEMPTS);
    }

    static boolean isPassed(StudentSectionProgress practice, BigDecimal passingScore) {
        return practice != null
                && practice.getStatus() == ProgressStatus.COMPLETED
                && practice.getScore() != null
                && practice.getScore().compareTo(passingScore) >= 0;
    }

    private ModuleResponse toModuleResponse(CourseModule module, List<ModuleSection> sections) {
        return new ModuleResponse(
                module.getId(),
                module.getCode(),
                module.getTitle(),
                module.getDescription(),
                module.getCover(),
                module.getOrderIndex(),
                module.getPassingScore(),
                module.isActive(),
                sections.stream().map(this::toSectionResponse).toList());
    }

    private SectionResponse toSectionResponse(ModuleSection section) {
        return new SectionResponse(
                section.getId(),
                section.getSectionType(),
                section.getSectionOrder(),
                section.getTitle(),
                section.getWeightPercent());
    }

    private CourseModule findModule(UUID moduleId) {
        return moduleRepository.findById(moduleId)
                .orElseThrow(() -> new ResourceNotFoundException("Módulo no encontrado"));
    }

    private List<ModuleSection> sortedSections(UUID moduleId) {
        return sectionRepository.findByModuleId(moduleId).stream()
                .sorted(SECTION_ORDER)
                .toList();
    }

    private Map<UUID, List<ModuleSection>> loadSections(List<UUID> moduleIds) {
        Map<UUID, List<ModuleSection>> grouped = sectionRepository.findByModuleIdIn(moduleIds).stream()
                .collect(Collectors.groupingBy(section -> section.getModule().getId()));

        Map<UUID, List<ModuleSection>> sorted = new HashMap<>();
        grouped.forEach((moduleId, sections) ->
                sorted.put(moduleId, sections.stream().sorted(SECTION_ORDER).toList()));
        return sorted;
    }
}
