package com.arthur.jdragresume.service;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.repository.AnalysisHistoryRepository;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.repository.ResumeChunkRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaginationSortTests {
    private static final Sort EXPECTED_SORT = Sort.by(Sort.Direction.DESC, "createdAt", "id");

    @Test
    void paginatedListingsUseDeterministicIdDescTieBreaker() {
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 1L);
        CurrentUserService currentUser = new CurrentUserService(null) {
            @Override
            public AppUser getCurrentUser() {
                return user;
            }
        };

        AtomicReference<Sort> resumeSort = new AtomicReference<>();
        ResumeRepository resumeRepository = proxy(ResumeRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByUserIdAndTitleContainingIgnoreCaseOrUserIdAndCandidateNameContainingIgnoreCase" -> {
                Pageable pageable = (Pageable) args[4];
                resumeSort.set(pageable.getSort());
                yield new PageImpl<>(List.of(), pageable, 0);
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
        ResumeService resumeService = new ResumeService(
                resumeRepository,
                proxy(ResumeChunkRepository.class, (ignored, method, args) -> null),
                currentUser,
                proxy(AppUserRepository.class, (ignored, method, args) -> null),
                null,
                "unused",
                null,
                null,
                null
        );
        resumeService.findAll(0, 10, "");
        assertEquals(EXPECTED_SORT, resumeSort.get());

        AtomicReference<Sort> jobSort = new AtomicReference<>();
        JobDescriptionRepository jobRepository = proxy(JobDescriptionRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByUserIdAndTitleContainingIgnoreCaseOrUserIdAndCompanyNameContainingIgnoreCase" -> {
                Pageable pageable = (Pageable) args[4];
                jobSort.set(pageable.getSort());
                yield new PageImpl<>(List.of(), pageable, 0);
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
        JobDescriptionService jobService = new JobDescriptionService(
                jobRepository, currentUser,
                proxy(AppUserRepository.class, (ignored, method, args) -> null),
                null, null, 200, Clock.systemUTC());
        jobService.findAll(0, 10, "");
        assertEquals(EXPECTED_SORT, jobSort.get());

        AtomicReference<Sort> historySort = new AtomicReference<>();
        AnalysisHistoryRepository historyRepository = proxy(AnalysisHistoryRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "searchByUserId" -> {
                Pageable pageable = (Pageable) args[2];
                historySort.set(pageable.getSort());
                yield new PageImpl<>(List.of(), pageable, 0);
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
        AnalysisHistoryService historyService = new AnalysisHistoryService(
                historyRepository, currentUser, resumeService, jobService);
        historyService.findAll(0, 10, "");
        assertEquals(EXPECTED_SORT, historySort.get());
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
