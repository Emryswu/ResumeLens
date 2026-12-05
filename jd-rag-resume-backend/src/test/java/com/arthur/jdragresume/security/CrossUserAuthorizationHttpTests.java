package com.arthur.jdragresume.security;

import com.arthur.jdragresume.controller.AnalysisHistoryController;
import com.arthur.jdragresume.controller.JobDescriptionController;
import com.arthur.jdragresume.controller.ResumeController;
import com.arthur.jdragresume.entity.AnalysisHistory;
import com.arthur.jdragresume.entity.AnalysisStatus;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.CaptureDepth;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import com.arthur.jdragresume.rag.ResumeVectorStore;
import com.arthur.jdragresume.repository.AnalysisHistoryRepository;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.repository.ResumeChunkRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.service.AiAnalysisService;
import com.arthur.jdragresume.service.AnalysisHistoryService;
import com.arthur.jdragresume.service.ContentFingerprints;
import com.arthur.jdragresume.service.JobDescriptionService;
import com.arthur.jdragresume.service.JobSemanticMatchService;
import com.arthur.jdragresume.service.LocalResumeFileStorage;
import com.arthur.jdragresume.service.ResumeFileStorage;
import com.arthur.jdragresume.service.ResumeService;
import com.arthur.jdragresume.service.ResumeTextExtractor;
import com.arthur.jdragresume.service.ResumeTextQualityValidator;
import com.arthur.jdragresume.service.SemanticEmbeddingTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end HTTP authorization check through the real Spring Security JWT filter chain,
 * controllers, ownership-checking services and exception handler: User B with a valid JWT
 * receives 404 NOT_FOUND on every resource owned by User A.
 */
@WebMvcTest(controllers = {
        ResumeController.class,
        JobDescriptionController.class,
        AnalysisHistoryController.class
})
@Import({
        SecurityConfig.class,
        JwtAuthenticationFilter.class,
        SecurityProblemSupport.class,
        JwtService.class,
        GlobalExceptionHandler.class,
        UnauthorizedBusinessExceptionAdvice.class,
        CurrentUserService.class,
        ResumeService.class,
        JobDescriptionService.class,
        AnalysisHistoryService.class,
        CrossUserAuthorizationHttpTests.TestBeans.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-for-cross-user-authorization-0123456789",
        "app.jwt.expiration-minutes=15",
        "app.jwt.refresh-expiration-days=7",
        "app.security.trusted-origins=http://localhost:3000"
})
class CrossUserAuthorizationHttpTests {
    private static final AppUser USER_A = user(1L, "alice");
    private static final AppUser USER_B = user(2L, "bob");
    private static final Resume RESUME_A = resume(10L, USER_A);
    private static final JobDescription JOB_A = job(20L, USER_A);
    private static final AnalysisHistory HISTORY_A = history(30L, USER_A, RESUME_A, JOB_A);

    @Autowired private MockMvc mvc;
    @Autowired private JwtService jwtService;

    @Test
    void userBWithValidJwtGets404OnAllUserAResourcesWhileUserAGets200() throws Exception {
        String tokenA = jwtService.generateToken(USER_A);
        String tokenB = jwtService.generateToken(USER_B);

        mvc.perform(get("/api/resumes/10").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(10));
        mvc.perform(get("/api/job-descriptions/20").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(20));
        mvc.perform(get("/api/analysis-histories/30").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(30));

        mvc.perform(get("/api/resumes/10").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/api/job-descriptions/20").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/api/analysis-histories/30").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(delete("/api/resumes/10").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/job-descriptions/20").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/analysis-histories/30").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isNotFound());
    }

    @Test
    void unauthenticatedRequestsReceive401() throws Exception {
        mvc.perform(get("/api/resumes/10")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/job-descriptions/20")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/analysis-histories/30")).andExpect(status().isUnauthorized());
    }

    private static AppUser user(long id, String username) {
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", id);
        user.setUsername(username);
        user.setPasswordHash("unused");
        return user;
    }

    private static Resume resume(long id, AppUser owner) {
        Resume resume = new Resume();
        ReflectionTestUtils.setField(resume, "id", id);
        resume.setUser(owner);
        resume.setTitle("Alice Resume");
        resume.setCandidateName("Alice");
        resume.setRawText("Java Spring Boot MySQL Redis");
        return resume;
    }

    private static JobDescription job(long id, AppUser owner) {
        JobDescription job = new JobDescription();
        ReflectionTestUtils.setField(job, "id", id);
        job.setUser(owner);
        job.setTitle("Java Engineer");
        job.setCompanyName("Acme");
        job.setLocation("深圳·南山区");
        job.setEmploymentType("全职");
        job.setDescription("Build Java services");
        job.setRequirements("Java, Spring Boot");
        job.setCaptureDepth(CaptureDepth.FULL);
        job.setContentFingerprint(ContentFingerprints.job(job));
        return job;
    }

    private static AnalysisHistory history(long id, AppUser owner, Resume resume, JobDescription job) {
        AnalysisHistory history = new AnalysisHistory();
        ReflectionTestUtils.setField(history, "id", id);
        history.setUser(owner);
        history.setResume(resume);
        history.setJobDescription(job);
        history.setStatus(AnalysisStatus.COMPLETED);
        history.setMatchScore(new BigDecimal("88.50"));
        history.setSummary("Strong fit");
        history.setResumeFingerprint(ContentFingerprints.resume(resume));
        history.setJobFingerprint(ContentFingerprints.job(job));
        return history;
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-05T12:00:00Z"), ZoneOffset.UTC);
        }

        @Bean
        AppUserRepository appUserRepository() {
            Map<Long, AppUser> users = Map.of(USER_A.getId(), USER_A, USER_B.getId(), USER_B);
            return proxy(AppUserRepository.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "findById", "findByIdForUpdate" -> Optional.ofNullable(users.get((Long) args[0]));
                case "toString" -> "FakeAppUserRepository";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        ResumeRepository resumeRepository() {
            return proxy(ResumeRepository.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "findByIdAndUserId" -> RESUME_A.getId().equals(args[0])
                        && RESUME_A.getUser().getId().equals(args[1])
                        ? Optional.of(RESUME_A) : Optional.empty();
                case "toString" -> "FakeResumeRepository";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        ResumeChunkRepository resumeChunkRepository() {
            return proxy(ResumeChunkRepository.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "toString" -> "FakeResumeChunkRepository";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        JobDescriptionRepository jobDescriptionRepository() {
            return proxy(JobDescriptionRepository.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "findByIdAndUserId" -> JOB_A.getId().equals(args[0])
                        && JOB_A.getUser().getId().equals(args[1])
                        ? Optional.of(JOB_A) : Optional.empty();
                case "toString" -> "FakeJobDescriptionRepository";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        AnalysisHistoryRepository analysisHistoryRepository() {
            return proxy(AnalysisHistoryRepository.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "findByIdAndUserId" -> HISTORY_A.getId().equals(args[0])
                        && HISTORY_A.getUser().getId().equals(args[1])
                        ? Optional.of(HISTORY_A) : Optional.empty();
                case "existsByResume_IdAndStatus", "existsByJobDescription_IdAndStatus" -> false;
                case "toString" -> "FakeAnalysisHistoryRepository";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @Bean
        ResumeFileStorage resumeFileStorage() {
            return new LocalResumeFileStorage("uploads/resumes");
        }

        @Bean
        ResumeVectorStore resumeVectorStore() {
            return proxy(ResumeVectorStore.class, (proxyObj, method, args) -> switch (method.getName()) {
                case "toString" -> "FakeResumeVectorStore";
                case "hashCode" -> System.identityHashCode(proxyObj);
                case "equals" -> proxyObj == args[0];
                default -> null;
            });
        }

        @Bean
        PlatformTransactionManager platformTransactionManager() {
            return new PlatformTransactionManager() {
                @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                    return new SimpleTransactionStatus();
                }
                @Override public void commit(TransactionStatus status) { }
                @Override public void rollback(TransactionStatus status) { }
            };
        }

        @Bean
        ResumeTextExtractor resumeTextExtractor() {
            return new ResumeTextExtractor(new ResumeTextQualityValidator());
        }

        @Bean
        com.arthur.jdragresume.service.SemanticEmbeddingService semanticEmbeddingService() {
            return SemanticEmbeddingTestSupport.service();
        }

        @Bean
        JobSemanticMatchService jobSemanticMatchService() {
            return org.mockito.Mockito.mock(JobSemanticMatchService.class);
        }

        @Bean
        AiAnalysisService aiAnalysisService() {
            return org.mockito.Mockito.mock(AiAnalysisService.class);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
