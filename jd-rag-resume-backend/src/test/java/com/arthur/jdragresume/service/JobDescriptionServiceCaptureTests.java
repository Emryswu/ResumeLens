package com.arthur.jdragresume.service;

import com.arthur.jdragresume.dto.job.JobCaptureRequest;
import com.arthur.jdragresume.dto.job.JobCaptureResponse;
import com.arthur.jdragresume.dto.job.ListingCaptureResult;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.CaptureDepth;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobDescriptionServiceCaptureTests {
    private final AtomicReference<JobDescription> stored = new AtomicReference<>();
    private final AtomicLong ids = new AtomicLong();
    private JobDescriptionService service;

    @BeforeEach
    void setUp() {
        stored.set(null);
        ids.set(0L);
        AppUser user = new AppUser();
        user.setUsername("arthur");
        ReflectionTestUtils.setField(user, "id", 1L);

        JobDescriptionRepository jobRepository = proxy(
                JobDescriptionRepository.class,
                (ignored, method, args) -> switch (method.getName()) {
                    case "findByUserIdAndSourcePlatformAndSourceJobId" -> Optional.ofNullable(stored.get());
                    case "countByUserId" -> 0L;
                    case "save" -> {
                        JobDescription job = (JobDescription) args[0];
                        if (job.getId() == null) {
                            ReflectionTestUtils.setField(job, "id", ids.incrementAndGet());
                        }
                        stored.set(job);
                        yield job;
                    }
                    case "toString" -> "JobDescriptionRepositoryCaptureDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        AppUserRepository userRepository = proxy(
                AppUserRepository.class,
                (ignored, method, args) -> switch (method.getName()) {
                    case "findByIdForUpdate" -> Optional.of(user);
                    case "toString" -> "AppUserRepositoryCaptureDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );

        service = new JobDescriptionService(
                jobRepository,
                fixedCurrentUser(user),
                userRepository,
                SemanticEmbeddingTestSupport.service(),
                null,
                200,
                java.time.Clock.systemDefaultZone()
        );
    }

    @Test
    void createsOneSourcedJobThenRecognizesTheSameCapture() {
        JobCaptureResponse created = service.capture(request("负责 Spring Boot 服务开发"));
        JobCaptureResponse duplicate = service.capture(request("负责  Spring Boot\n服务开发"));

        assertFalse(created.existingJob());
        assertFalse(created.contentChanged());
        assertTrue(duplicate.existingJob());
        assertFalse(duplicate.contentChanged());
        assertEquals(created.job().id(), duplicate.job().id());
        assertEquals("BOSS", duplicate.job().sourcePlatform());
        assertEquals("boss-key-1", duplicate.job().sourceJobId());
        assertNotNull(duplicate.job().contentFingerprint());
        assertNotNull(duplicate.job().lastSeenAt());
    }

    @Test
    void updatesTheExistingLibraryEntryWhenCapturedContentChanges() {
        JobCaptureResponse created = service.capture(request("旧 JD"));
        JobCaptureResponse changed = service.capture(request("新 JD：需要 Java 21"));

        assertTrue(changed.existingJob());
        assertTrue(changed.contentChanged());
        assertEquals(created.job().id(), changed.job().id());
        assertEquals("新 JD：需要 Java 21", changed.job().description());
    }

    @Test
    void rejectsInvalidSourceIdentifiersAsBusinessValidationErrors() {
        for (String sourcePlatform : java.util.List.of("", " ", "B".repeat(33))) {
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.findBySource(sourcePlatform, "job-1"));
            assertEquals("VALIDATION_ERROR", ex.getCode());
        }
        for (String sourceJobId : java.util.List.of("", " ", "J".repeat(161))) {
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.findBySource("BOSS", sourceJobId));
            assertEquals("VALIDATION_ERROR", ex.getCode());
        }
    }

    @Test
    void captureListingsComputesEmbeddingsOutsideTransactionAndUsesBatchLookupAndSaveAll() {
        AppUser user = new AppUser();
        user.setUsername("arthur");
        ReflectionTestUtils.setField(user, "id", 1L);

        Map<String, JobDescription> store = new LinkedHashMap<>();
        JobDescription existing1 = new JobDescription();
        ReflectionTestUtils.setField(existing1, "id", 101L);
        existing1.setUser(user);
        existing1.setTitle("Existing 1");
        existing1.setCompanyName("Acme");
        existing1.setDescription("Existing JD 1");
        existing1.setSourcePlatform("BOSS");
        existing1.setSourceJobId("exist-1");
        existing1.setCaptureDepth(CaptureDepth.LISTING);
        store.put("exist-1", existing1);

        JobDescription existing2 = new JobDescription();
        ReflectionTestUtils.setField(existing2, "id", 102L);
        existing2.setUser(user);
        existing2.setTitle("Existing 2");
        existing2.setCompanyName("Acme");
        existing2.setDescription("Existing JD 2");
        existing2.setSourcePlatform("BOSS");
        existing2.setSourceJobId("exist-2");
        existing2.setCaptureDepth(CaptureDepth.FULL);
        store.put("exist-2", existing2);

        List<String> events = new ArrayList<>();
        AtomicInteger singleLookups = new AtomicInteger();
        AtomicInteger singleSaves = new AtomicInteger();
        AtomicInteger batchLookups = new AtomicInteger();
        AtomicInteger batchSaves = new AtomicInteger();
        AtomicLong seq = new AtomicLong(200L);

        JobDescriptionRepository batchRepo = proxy(JobDescriptionRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByUserIdAndSourcePlatformAndSourceJobId" -> {
                singleLookups.incrementAndGet();
                yield Optional.ofNullable(store.get((String) args[2]));
            }
            case "findByUserIdAndSourcePlatformAndSourceJobIdIn" -> {
                batchLookups.incrementAndGet();
                events.add("batchLookup");
                @SuppressWarnings("unchecked")
                Collection<String> keys = (Collection<String>) args[2];
                yield keys.stream().map(store::get).filter(java.util.Objects::nonNull).toList();
            }
            case "countByUserId" -> (long) store.size();
            case "save" -> {
                singleSaves.incrementAndGet();
                yield args[0];
            }
            case "saveAll" -> {
                batchSaves.incrementAndGet();
                events.add("saveAll");
                @SuppressWarnings("unchecked")
                Iterable<JobDescription> items = (Iterable<JobDescription>) args[0];
                List<JobDescription> saved = new ArrayList<>();
                for (JobDescription job : items) {
                    if (job.getId() == null) ReflectionTestUtils.setField(job, "id", seq.incrementAndGet());
                    store.put(job.getSourceJobId(), job);
                    saved.add(job);
                }
                yield saved;
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });

        AppUserRepository userRepo = proxy(AppUserRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByIdForUpdate" -> {
                events.add("lockUser");
                yield Optional.of(user);
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                events.add("txBegin");
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) {
                events.add("txCommit");
            }
            @Override public void rollback(TransactionStatus status) {
                events.add("txRollback");
            }
        };

        SemanticEmbeddingService embeddingService = new SemanticEmbeddingService(
                SemanticEmbeddingTestSupport.model(text -> new float[]{1.0f, 0.0f, 0.0f}),
                SemanticEmbeddingTestSupport.properties(3)) {
            @Override
            public void refreshJobs(List<JobDescription> jobs) {
                events.add("embed:" + jobs.size());
                super.refreshJobs(jobs);
            }
        };

        JobDescriptionService batchService = new JobDescriptionService(
                batchRepo, fixedCurrentUser(user), userRepo, embeddingService, null, 200,
                java.time.Clock.systemUTC(), txManager);

        List<JobCaptureRequest> batch = List.of(
                requestFor("exist-1"),
                requestFor("new-1"),
                requestFor("exist-2"),
                requestFor("new-2"),
                requestFor("new-3")
        );
        ListingCaptureResult result = batchService.captureListings(batch, "在校生");

        assertEquals(5, result.saved().size());
        assertEquals(0, singleLookups.get(), "must not perform N+1 per-item lookups");
        assertEquals(0, singleSaves.get(), "must not perform N+1 per-item saves");
        assertEquals(1, batchSaves.get(), "all refreshed and created rows save in one saveAll call");
        assertEquals(2, batchLookups.get(), "one batch precheck lookup + one locked batch lookup");

        int embedIndex = events.indexOf("embed:3");
        int txBeginIndex = events.indexOf("txBegin");
        int lockIndex = events.indexOf("lockUser");
        assertTrue(embedIndex >= 0 && txBeginIndex > embedIndex && lockIndex > txBeginIndex,
                "ONNX embeddings for the 3 new jobs must run before txBegin/lockUser: " + events);
    }

    @Test
    void captureListingsNeverComputesEmbeddingsInsideTransactionEvenWhenConcurrentDeleteFreesQuota() {
        AppUser user = new AppUser();
        user.setUsername("arthur");
        ReflectionTestUtils.setField(user, "id", 1L);

        Map<String, JobDescription> store = new LinkedHashMap<>();
        JobDescription existing1 = new JobDescription();
        ReflectionTestUtils.setField(existing1, "id", 101L);
        existing1.setUser(user);
        existing1.setTitle("Existing 1");
        existing1.setCompanyName("Acme");
        existing1.setDescription("Existing JD 1");
        existing1.setSourcePlatform("BOSS");
        existing1.setSourceJobId("exist-1");
        existing1.setCaptureDepth(CaptureDepth.LISTING);
        store.put("exist-1", existing1);

        JobDescription other = new JobDescription();
        ReflectionTestUtils.setField(other, "id", 102L);
        other.setUser(user);
        other.setTitle("Other");
        other.setCompanyName("Acme");
        other.setDescription("Other JD");
        other.setSourcePlatform("BOSS");
        other.setSourceJobId("other-1");
        other.setCaptureDepth(CaptureDepth.LISTING);
        store.put("other-1", other);

        List<String> events = new ArrayList<>();
        AtomicInteger lockCalls = new AtomicInteger();
        AtomicInteger saveAllCalls = new AtomicInteger();
        AtomicInteger singleRefreshCalls = new AtomicInteger();
        AtomicInteger inTxDepth = new AtomicInteger();
        AtomicInteger inTxEmbeddings = new AtomicInteger();
        AtomicLong seq = new AtomicLong(200L);

        JobDescriptionRepository batchRepo = proxy(JobDescriptionRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByUserIdAndSourcePlatformAndSourceJobIdIn" -> {
                @SuppressWarnings("unchecked")
                Collection<String> keys = (Collection<String>) args[2];
                yield keys.stream().map(store::get).filter(java.util.Objects::nonNull).toList();
            }
            case "countByUserId" -> (long) store.size();
            case "saveAll" -> {
                saveAllCalls.incrementAndGet();
                events.add("saveAll");
                @SuppressWarnings("unchecked")
                Iterable<JobDescription> items = (Iterable<JobDescription>) args[0];
                List<JobDescription> saved = new ArrayList<>();
                for (JobDescription job : items) {
                    if (job.getId() == null) ReflectionTestUtils.setField(job, "id", seq.incrementAndGet());
                    store.put(job.getSourceJobId(), job);
                    saved.add(job);
                }
                yield saved;
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });

        AppUserRepository userRepo = proxy(AppUserRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByIdForUpdate" -> {
                if (lockCalls.incrementAndGet() == 1) {
                    // Simulate another request deleting a job right before the lock is acquired, freeing 1 quota slot.
                    store.remove("other-1");
                }
                events.add("lockUser");
                yield Optional.of(user);
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                inTxDepth.incrementAndGet();
                events.add("txBegin");
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) {
                inTxDepth.decrementAndGet();
                events.add("txCommit");
            }
            @Override public void rollback(TransactionStatus status) {
                inTxDepth.decrementAndGet();
                events.add("txRollback");
            }
        };

        SemanticEmbeddingService embeddingService = new SemanticEmbeddingService(
                SemanticEmbeddingTestSupport.model(text -> new float[]{1.0f, 0.0f, 0.0f}),
                SemanticEmbeddingTestSupport.properties(3)) {
            @Override
            public void refresh(JobDescription job) {
                singleRefreshCalls.incrementAndGet();
                if (inTxDepth.get() > 0) {
                    inTxEmbeddings.incrementAndGet();
                }
                super.refresh(job);
            }

            @Override
            public void refreshJobs(List<JobDescription> jobs) {
                if (inTxDepth.get() > 0) {
                    inTxEmbeddings.incrementAndGet();
                }
                events.add("embed:" + jobs.size());
                super.refreshJobs(jobs);
            }
        };

        JobDescriptionService quotaService = new JobDescriptionService(
                batchRepo, fixedCurrentUser(user), userRepo, embeddingService, null, 2,
                java.time.Clock.systemUTC(), txManager);

        ListingCaptureResult result = quotaService.captureListings(
                List.of(requestFor("exist-1"), requestFor("new-1"), requestFor("new-2")), "在校生");

        assertEquals(0, inTxEmbeddings.get(), "ONNX inference must never run inside a DB transaction: " + events);
        assertEquals(0, singleRefreshCalls.get(), "must not fall back to single-row in-tx refresh");
        assertEquals(1, saveAllCalls.get(), "only the final commit writes to the database");
        assertEquals(2, result.saved().size());
        assertEquals(1, result.notSaved());
        assertTrue(result.quotaReached());
        assertNotNull(store.get("new-1").getSemanticEmbedding(), "newly admitted listing must carry its embedding");
        assertEquals(List.of("txBegin", "lockUser", "txCommit", "embed:1", "txBegin", "lockUser", "saveAll", "txCommit"),
                events);
    }

    private JobCaptureRequest requestFor(String sourceJobId) {
        return new JobCaptureRequest(
                "Java 后端工程师",
                "示例科技",
                "杭州",
                "全职",
                "负责后端开发 " + sourceJobId,
                "Java、Spring Boot",
                "boss",
                "https://www.zhipin.com/job_detail/" + sourceJobId + ".html",
                sourceJobId
        );
    }

    private JobCaptureRequest request(String description) {
        return new JobCaptureRequest(
                "Java 后端工程师",
                "示例科技",
                "杭州",
                "全职",
                description,
                "Java、Spring Boot",
                "boss",
                "https://www.zhipin.com/job_detail/boss-key-1.html",
                "boss-key-1"
        );
    }

    private static CurrentUserService fixedCurrentUser(AppUser user) {
        return new CurrentUserService(proxy(
                AppUserRepository.class,
                (ignored, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }
        )) {
            @Override
            public Long getCurrentUserId() {
                return user.getId();
            }

            @Override
            public AppUser getCurrentUser() {
                return user;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
