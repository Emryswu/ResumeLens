package com.arthur.jdragresume.service;

import com.arthur.jdragresume.agent.tool.AgentToolContext;
import com.arthur.jdragresume.agent.tool.RankJobsForResumeTool;
import com.arthur.jdragresume.dto.job.JobSemanticMatchResponse;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class JobSemanticMatchServiceTests {
    @Test
    void rankReadsCurrentVectorsWithoutRepositoryWrites() {
        Fixture fixture = fixture(null, null);

        var result = fixture.service.rank(11L, 1);

        assertEquals(1, result.size());
        assertEquals(22L, result.getFirst().job().id());
        assertEquals(0.8, result.getFirst().similarity());
        verify(fixture.embeddings, never()).refresh(fixture.resume);
        verify(fixture.embeddings, never()).refreshJobs(anyList());
        assertNull(fixture.savedResume.get());
        assertNull(fixture.savedJobs.get());
    }

    @Test
    void freshRankingValidatesEachDocumentOnceAndKeepsExactCosines() {
        Fixture fixture = fixture(null, null);

        var result = fixture.service.rank(11L, 5);

        assertEquals(List.of(JobSemanticMatchResponse.from(fixture.higher, 0.8),
                JobSemanticMatchResponse.from(fixture.lower, 0.6)), result);
        verify(fixture.embeddings).isCurrent(fixture.resume);
        verify(fixture.embeddings).isCurrent(fixture.lower);
        verify(fixture.embeddings).isCurrent(fixture.higher);
    }

    @Test
    void rankCanBeLimitedToGivenJobsAndIgnoresStaleVectorsOutsideThem() {
        // 21 is stale, but only 22 is asked for: the collected batch ranks without a refresh.
        Fixture fixture = fixture(null, 21L);

        var result = fixture.service.rank(11L, 5, List.of(22L, 999L));

        assertEquals(List.of(22L), result.stream().map(match -> match.job().id()).toList());
        assertEquals(List.of(List.of(22L, 999L)), fixture.jobQueries);
    }

    @Test
    void staleRetryReadsAndRefreshesOnlyRequestedJobsOfCurrentUser() throws Exception {
        Fixture fixture = fixture(11L, 21L);
        fixture.higher.setSemanticEmbedding(null);
        var tool = new RankJobsForResumeTool(fixture.service);

        var result = (Map<?, ?>) tool.execute(
                new ObjectMapper().readTree("{\"resumeId\":11,\"jobIds\":[22,999,22]}"),
                new AgentToolContext(fixture.resume.getUser()));

        assertEquals(List.of(999L), result.get("notInLibrary"));
        assertEquals(1, ((List<?>) result.get("matches")).size());
        assertSame(fixture.resume, fixture.savedResume.get());
        assertEquals(List.of(fixture.higher), fixture.savedJobs.get());
        assertNull(fixture.lower.getSemanticEmbedding());
        var ids = List.of(22L, 999L, 22L);
        // The stale resume fails before any job query; only refresh and retry load jobs.
        assertEquals(List.of(ids, ids), fixture.jobQueries);
    }

    @Test
    void emptyJobFilterNeverFallsBackToTheWholeLibrary() {
        Fixture fixture = fixture(null, 21L);
        assertEquals(List.of(), fixture.service.rank(11L, 5, List.of()));
        assertEquals(List.of(), fixture.jobQueries);
    }

    @Test
    void rankReportsStaleVectorsWithoutRefreshingOrSavingThem() {
        // A stale candidate after the first valid result still invalidates the whole ranking.
        Fixture fixture = fixture(null, 22L);

        BusinessException error = assertThrows(
                BusinessException.class,
                () -> fixture.service.rank(11L, 1)
        );

        assertEquals("SEMANTIC_EMBEDDING_STALE", error.getCode());
        verify(fixture.embeddings, never()).refresh(fixture.resume);
        verify(fixture.embeddings, never()).refreshJobs(anyList());
        assertNull(fixture.savedResume.get());
        assertNull(fixture.savedJobs.get());
    }

    @Test
    void explicitRefreshUpdatesOnlyStaleVectors() {
        Fixture fixture = fixture(11L, 21L);

        fixture.service.refreshStaleEmbeddings(11L);

        verify(fixture.embeddings).refresh(fixture.resume);
        assertSame(fixture.resume, fixture.savedResume.get());
        verify(fixture.embeddings).refreshJobs(List.of(fixture.lower));
        assertEquals(List.of(fixture.lower), fixture.savedJobs.get());
    }

    private static Fixture fixture(Long staleResumeId, Long staleJobId) {
        AppUser user = new AppUser();
        user.setUsername("arthur");
        ReflectionTestUtils.setField(user, "id", 7L);
        Resume resume = new Resume();
        resume.setUser(user);
        resume.setTitle("Java resume");
        resume.setRawText("Java Spring Boot MySQL");
        ReflectionTestUtils.setField(resume, "id", 11L);
        JobDescription lower = job(user, 21L, "Backend", "Java");
        JobDescription higher = job(user, 22L, "RAG Backend", "Java RAG");
        AtomicReference<Resume> savedResume = new AtomicReference<>();
        AtomicReference<List<JobDescription>> savedJobs = new AtomicReference<>();
        List<Collection<?>> jobQueries = new ArrayList<>();

        ResumeRepository resumes = proxy(ResumeRepository.class, (ignored, method, args) -> switch (method.getName()) {
            case "findByIdAndUserId" -> Optional.of(resume);
            case "save" -> {
                savedResume.set((Resume) args[0]);
                yield args[0];
            }
            case "toString" -> "ResumeRepositorySemanticMatchDouble";
            default -> throw new UnsupportedOperationException(method.getName());
        });
        JobDescriptionRepository jobs = proxy(
                JobDescriptionRepository.class,
                (ignored, method, args) -> switch (method.getName()) {
                    case "findAllByUserId" -> {
                        jobQueries.add(null);
                        yield List.of(lower, higher);
                    }
                    case "findAllByUserIdAndIdIn" -> {
                        assertEquals(7L, args[0]);
                        var ids = (Collection<?>) args[1];
                        jobQueries.add(ids);
                        yield List.of(lower, higher).stream().filter(job -> ids.contains(job.getId())).toList();
                    }
                    case "saveAll" -> {
                        @SuppressWarnings("unchecked")
                        List<JobDescription> values = (List<JobDescription>) args[0];
                        savedJobs.set(values);
                        yield values;
                    }
                    case "toString" -> "JobRepositorySemanticMatchDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        var cache = SemanticEmbeddingTestSupport.service(text -> {
            if (text.contains("Resume title:")) return new float[]{1, 0, 0};
            return text.contains("RAG Backend") ? new float[]{4, 3, 0} : new float[]{3, 4, 0};
        }, 3);
        if (!resume.getId().equals(staleResumeId)) cache.refresh(resume);
        cache.refreshJobs(List.of(lower, higher).stream().filter(job -> !job.getId().equals(staleJobId)).toList());
        var embeddings = spy(cache);
        JobSemanticMatchService service = new JobSemanticMatchService(
                jobs,
                resumes,
                fixedCurrentUser(user),
                embeddings
        );
        return new Fixture(service, embeddings, resume, lower, higher, jobQueries, savedResume, savedJobs);
    }

    private static JobDescription job(AppUser user, Long id, String title, String description) {
        JobDescription job = new JobDescription();
        job.setUser(user);
        job.setTitle(title);
        job.setCompanyName("Example");
        job.setDescription(description);
        ReflectionTestUtils.setField(job, "id", id);
        return job;
    }

    private static CurrentUserService fixedCurrentUser(AppUser user) {
        return new CurrentUserService(proxy(AppUserRepository.class, (ignored, method, args) -> null)) {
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

    private record Fixture(
            JobSemanticMatchService service,
            SemanticEmbeddingService embeddings,
            Resume resume,
            JobDescription lower,
            JobDescription higher,
            List<Collection<?>> jobQueries,
            AtomicReference<Resume> savedResume,
            AtomicReference<List<JobDescription>> savedJobs
    ) {
    }
}
