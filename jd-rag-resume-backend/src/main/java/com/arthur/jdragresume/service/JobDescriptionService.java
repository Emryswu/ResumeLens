package com.arthur.jdragresume.service;

import com.arthur.jdragresume.common.PageResponse;
import com.arthur.jdragresume.dto.job.JobDescriptionBulkImportRequest;
import com.arthur.jdragresume.dto.job.JobCaptureRequest;
import com.arthur.jdragresume.dto.job.JobCaptureResponse;
import com.arthur.jdragresume.dto.job.JobDescriptionRequest;
import com.arthur.jdragresume.dto.job.JobDescriptionResponse;
import com.arthur.jdragresume.dto.job.JobSourceLookupResponse;
import com.arthur.jdragresume.dto.job.ListingCaptureResult;
import com.arthur.jdragresume.entity.AnalysisStatus;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.CaptureDepth;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.repository.AnalysisHistoryRepository;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.common.PageRequests;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;

@Service
public class JobDescriptionService {
    private final JobDescriptionRepository jobDescriptionRepository;
    private final CurrentUserService currentUserService;
    private final AppUserRepository appUserRepository;
    private final SemanticEmbeddingService semanticEmbeddingService;
    private final AnalysisHistoryRepository analysisHistoryRepository;
    private final int maxJobDescriptionsPerUser;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public JobDescriptionService(
            JobDescriptionRepository jobDescriptionRepository,
            CurrentUserService currentUserService,
            AppUserRepository appUserRepository,
            SemanticEmbeddingService semanticEmbeddingService,
            AnalysisHistoryRepository analysisHistoryRepository,
            @Value("${app.job-description.max-per-user:200}") int maxJobDescriptionsPerUser,
            Clock clock
    ) {
        this(
                jobDescriptionRepository,
                currentUserService,
                appUserRepository,
                semanticEmbeddingService,
                analysisHistoryRepository,
                maxJobDescriptionsPerUser,
                clock,
                null
        );
    }

    @Autowired
    public JobDescriptionService(
            JobDescriptionRepository jobDescriptionRepository,
            CurrentUserService currentUserService,
            AppUserRepository appUserRepository,
            SemanticEmbeddingService semanticEmbeddingService,
            AnalysisHistoryRepository analysisHistoryRepository,
            @Value("${app.job-description.max-per-user:200}") int maxJobDescriptionsPerUser,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.jobDescriptionRepository = jobDescriptionRepository;
        this.currentUserService = currentUserService;
        this.appUserRepository = appUserRepository;
        this.semanticEmbeddingService = semanticEmbeddingService;
        this.analysisHistoryRepository = analysisHistoryRepository;
        this.maxJobDescriptionsPerUser = Math.max(1, maxJobDescriptionsPerUser);
        this.clock = clock;
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    @Transactional(readOnly = true)
    public PageResponse<JobDescriptionResponse> findAll(int page, int size, String keyword) {
        AppUser user = currentUserService.getCurrentUser();
        String safeKeyword = UserOwnedServiceSupport.normalizeKeyword(keyword);
        var pageRequest = PageRequests.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        return PageResponse.from(jobDescriptionRepository
                .findByUserIdAndTitleContainingIgnoreCaseOrUserIdAndCompanyNameContainingIgnoreCase(
                        user.getId(),
                        safeKeyword,
                        user.getId(),
                        safeKeyword,
                        pageRequest
                )
                .map(JobDescriptionResponse::from));
    }

    @Transactional(readOnly = true)
    public PageResponse<JobDescriptionResponse> findAll(int page, int size, String keyword, String employmentType, String collectionExperience) {
        AppUser user = currentUserService.getCurrentUser();
        var pageable = PageRequests.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        return PageResponse.from(jobDescriptionRepository.searchForUser(
                user.getId(),
                UserOwnedServiceSupport.normalizeKeyword(keyword),
                UserOwnedServiceSupport.normalizeKeyword(employmentType),
                UserOwnedServiceSupport.normalizeKeyword(collectionExperience),
                pageable
        ).map(JobDescriptionResponse::from));
    }

    @Transactional(readOnly = true)
    public LibraryCounts libraryCounts() {
        Long userId = currentUserService.getCurrentUser().getId();
        java.util.Map<String, Long> counts = new java.util.TreeMap<>();
        jobDescriptionRepository.countTypesForUser(userId).forEach(row -> counts.put(row.getEmploymentType(), row.getTotal()));
        return new LibraryCounts(counts.values().stream().mapToLong(Long::longValue).sum(), counts);
    }

    public record LibraryCounts(long total, java.util.Map<String, Long> byEmploymentType) { }

    @Transactional(readOnly = true)
    public JobDescriptionResponse findById(Long id) {
        return JobDescriptionResponse.from(getEntityForCurrentUser(id));
    }

    public JobDescriptionResponse create(JobDescriptionRequest request) {
        AppUser precheckUser = currentUserService.getCurrentUser();
        enforceJobDescriptionCount(precheckUser, 1);
        JobDescription jobDescription = new JobDescription();
        applyRequest(jobDescription, request);
        jobDescription.setContentFingerprint(ContentFingerprints.job(jobDescription));
        semanticEmbeddingService.refresh(jobDescription);
        return UserOwnedServiceSupport.inTransaction(transactionTemplate, () -> {
            AppUser user = UserOwnedServiceSupport.lockUser(appUserRepository, precheckUser.getId());
            enforceJobDescriptionCount(user, 1);
            jobDescription.setUser(user);
            return JobDescriptionResponse.from(jobDescriptionRepository.save(jobDescription));
        });
    }

    public List<JobDescriptionResponse> bulkImport(JobDescriptionBulkImportRequest request) {
        AppUser precheckUser = currentUserService.getCurrentUser();
        enforceJobDescriptionCount(precheckUser, request.items().size());
        List<JobDescription> jobs = request.items().stream()
                .map(item -> {
                    JobDescription jobDescription = new JobDescription();
                    applyRequest(jobDescription, item);
                    jobDescription.setContentFingerprint(ContentFingerprints.job(jobDescription));
                    return jobDescription;
                })
                .toList();
        semanticEmbeddingService.refreshJobs(jobs);
        return UserOwnedServiceSupport.inTransaction(transactionTemplate, () -> {
            AppUser user = UserOwnedServiceSupport.lockUser(appUserRepository, precheckUser.getId());
            enforceJobDescriptionCount(user, jobs.size());
            jobs.forEach(job -> job.setUser(user));
            return jobs.stream()
                    .map(jobDescriptionRepository::save)
                    .map(JobDescriptionResponse::from)
                    .toList();
        });
    }

    @Transactional(readOnly = true)
    public JobSourceLookupResponse findBySource(String sourcePlatform, String sourceJobId) {
        AppUser user = currentUserService.getCurrentUser();
        return jobDescriptionRepository.findByUserIdAndSourcePlatformAndSourceJobId(
                        user.getId(),
                        normalizeSourcePlatform(sourcePlatform),
                        normalizeSourceJobId(sourceJobId)
                )
                .map(JobDescriptionResponse::from)
                .map(JobSourceLookupResponse::found)
                .orElseGet(JobSourceLookupResponse::missing);
    }

    @Transactional
    public JobCaptureResponse capture(JobCaptureRequest request) {
        AppUser user = lockCurrentUser();
        String sourcePlatform = normalizeSourcePlatform(request.sourcePlatform());
        String sourceJobId = normalizeSourceJobId(request.sourceJobId());
        String fingerprint = ContentFingerprints.job(
                request.title(),
                request.companyName(),
                request.location(),
                request.employmentType(),
                request.description(),
                request.requirements()
        );
        LocalDateTime now = LocalDateTime.now(clock);

        var existing = jobDescriptionRepository.findByUserIdAndSourcePlatformAndSourceJobId(
                user.getId(), sourcePlatform, sourceJobId);
        if (existing.isPresent()) {
            return updateCapturedJob(existing.get(), request, fingerprint, now);
        }

        enforceJobDescriptionCount(user, 1);
        return createCapturedJob(user, sourcePlatform, sourceJobId, request, fingerprint, now);
    }

    private JobCaptureResponse updateCapturedJob(
            JobDescription jobDescription,
            JobCaptureRequest request,
            String fingerprint,
            LocalDateTime now
    ) {
        boolean contentChanged = !fingerprint.equals(jobDescription.getContentFingerprint());
        if (contentChanged) {
            applyCaptureRequest(jobDescription, request);
            jobDescription.setContentFingerprint(fingerprint);
            semanticEmbeddingService.refresh(jobDescription);
        }
        // A detail-page capture is the full posting, also when it replaces a list summary.
        jobDescription.setCaptureDepth(CaptureDepth.FULL);
        jobDescription.setFullVerifiedAt(now);
        jobDescription.setSourceUrl(request.sourceUrl().trim());
        jobDescription.setLastSeenAt(now);
        JobDescription saved = jobDescriptionRepository.save(jobDescription);
        return new JobCaptureResponse(JobDescriptionResponse.from(saved), true, contentChanged);
    }

    private JobCaptureResponse createCapturedJob(
            AppUser user,
            String sourcePlatform,
            String sourceJobId,
            JobCaptureRequest request,
            String fingerprint,
            LocalDateTime now
    ) {
        JobDescription jobDescription = new JobDescription();
        jobDescription.setUser(user);
        applyCaptureRequest(jobDescription, request);
        jobDescription.setSourcePlatform(sourcePlatform);
        jobDescription.setSourceUrl(request.sourceUrl().trim());
        jobDescription.setSourceJobId(sourceJobId);
        jobDescription.setContentFingerprint(fingerprint);
        jobDescription.setLastSeenAt(now);
        jobDescription.setFullVerifiedAt(now);
        semanticEmbeddingService.refresh(jobDescription);
        JobDescription saved = jobDescriptionRepository.save(jobDescription);
        return new JobCaptureResponse(JobDescriptionResponse.from(saved), false, false);
    }

    /**
     * Saves search-list summaries collected by the assistant. Unlike {@link #capture}, a listing
     * never overwrites what the library already has for the same source job: a summary is less
     * than any posting already stored, so a known job only gets its last-seen time and collection filter refreshed.
     * New jobs are saved in order until the quota is reached; the rest are counted, not saved.
     * Embeddings are computed outside the transaction and user row lock, consistent with {@link #create} and {@link #bulkImport}.
     */
    public ListingCaptureResult captureListings(List<JobCaptureRequest> listings, String collectionExperience) {
        AppUser precheckUser = currentUserService.getCurrentUser();
        List<NormalizedListing> uniqueListings = new ArrayList<>();
        Map<String, Set<String>> idsByPlatform = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (JobCaptureRequest request : listings) {
            String sourcePlatform = normalizeSourcePlatform(request.sourcePlatform());
            String sourceJobId = normalizeSourceJobId(request.sourceJobId());
            String key = sourcePlatform + ":" + sourceJobId;
            if (!seen.add(key)) {
                continue;
            }
            uniqueListings.add(new NormalizedListing(sourcePlatform, sourceJobId, key, request));
            idsByPlatform.computeIfAbsent(sourcePlatform, ignored -> new LinkedHashSet<>()).add(sourceJobId);
        }
        if (uniqueListings.isEmpty()) {
            return new ListingCaptureResult(List.of(), 0, false, maxJobDescriptionsPerUser);
        }

        Map<String, JobDescription> preExistingByKey = batchFindExisting(precheckUser.getId(), idsByPlatform);
        long precheckCount = jobDescriptionRepository.countByUserId(precheckUser.getId());
        LocalDateTime preNow = LocalDateTime.now(clock);
        Map<String, JobDescription> preparedNew = new LinkedHashMap<>();
        List<JobDescription> initialToEmbed = new ArrayList<>();
        for (NormalizedListing item : uniqueListings) {
            if (preExistingByKey.containsKey(item.key()) || precheckCount >= maxJobDescriptionsPerUser) {
                continue;
            }
            JobDescription draft = buildNewListing(
                    precheckUser, item.sourcePlatform(), item.sourceJobId(), item.request(), collectionExperience, preNow);
            preparedNew.put(item.key(), draft);
            initialToEmbed.add(draft);
            precheckCount++;
        }
        // Compute ONNX embeddings in one batch outside any DB transaction or user row lock.
        if (!initialToEmbed.isEmpty()) {
            semanticEmbeddingService.refreshJobs(initialToEmbed);
        }

        while (true) {
            ListingCaptureAttempt attempt = UserOwnedServiceSupport.inTransaction(transactionTemplate, () -> {
                AppUser user = UserOwnedServiceSupport.lockUser(appUserRepository, precheckUser.getId());
                Map<String, JobDescription> existingByKey = batchFindExisting(user.getId(), idsByPlatform);
                long count = jobDescriptionRepository.countByUserId(user.getId());

                // First pass (read-only): if concurrent deletes opened quota slots or removed a known row,
                // release the user row lock and compute missing ONNX embeddings outside the transaction.
                List<NormalizedListing> missingEmbeddings = new ArrayList<>();
                long simulatedCount = count;
                for (NormalizedListing item : uniqueListings) {
                    if (existingByKey.containsKey(item.key())) {
                        continue;
                    }
                    if (simulatedCount >= maxJobDescriptionsPerUser) {
                        continue;
                    }
                    if (!preparedNew.containsKey(item.key())) {
                        missingEmbeddings.add(item);
                    }
                    simulatedCount++;
                }
                if (!missingEmbeddings.isEmpty()) {
                    return new ListingCaptureAttempt(null, missingEmbeddings);
                }

                LocalDateTime now = LocalDateTime.now(clock);
                List<JobDescription> toSave = new ArrayList<>();
                List<Boolean> existingFlags = new ArrayList<>();
                int notSaved = 0;
                for (NormalizedListing item : uniqueListings) {
                    JobDescription existing = existingByKey.get(item.key());
                    if (existing != null) {
                        existing.setLastSeenAt(now);
                        existing.setCollectionExperience(collectionExperience);
                        toSave.add(existing);
                        existingFlags.add(true);
                        continue;
                    }
                    if (count >= maxJobDescriptionsPerUser) {
                        notSaved++;
                        continue;
                    }
                    JobDescription created = preparedNew.get(item.key());
                    created.setUser(user);
                    created.setLastSeenAt(now);
                    toSave.add(created);
                    existingFlags.add(false);
                    count++;
                }
                List<JobDescription> persisted = toSave.isEmpty() ? List.of() : jobDescriptionRepository.saveAll(toSave);
                List<ListingCaptureResult.Saved> saved = new ArrayList<>(persisted.size());
                for (int i = 0; i < persisted.size(); i++) {
                    saved.add(new ListingCaptureResult.Saved(JobDescriptionResponse.from(persisted.get(i)), existingFlags.get(i)));
                }
                return new ListingCaptureAttempt(
                        new ListingCaptureResult(saved, notSaved, notSaved > 0, maxJobDescriptionsPerUser),
                        List.of());
            });

            if (attempt.result() != null) {
                return attempt.result();
            }

            LocalDateTime retryNow = LocalDateTime.now(clock);
            List<JobDescription> extraToEmbed = new ArrayList<>(attempt.missingEmbeddings().size());
            for (NormalizedListing item : attempt.missingEmbeddings()) {
                JobDescription draft = buildNewListing(
                        precheckUser, item.sourcePlatform(), item.sourceJobId(), item.request(), collectionExperience, retryNow);
                preparedNew.put(item.key(), draft);
                extraToEmbed.add(draft);
            }
            semanticEmbeddingService.refreshJobs(extraToEmbed);
        }
    }

    private record ListingCaptureAttempt(ListingCaptureResult result, List<NormalizedListing> missingEmbeddings) {
    }

    private Map<String, JobDescription> batchFindExisting(Long userId, Map<String, Set<String>> idsByPlatform) {
        Map<String, JobDescription> byKey = new LinkedHashMap<>();
        idsByPlatform.forEach((platform, sourceIds) -> {
            if (sourceIds.isEmpty()) {
                return;
            }
            for (JobDescription job : jobDescriptionRepository
                    .findByUserIdAndSourcePlatformAndSourceJobIdIn(userId, platform, sourceIds)) {
                byKey.put(platform + ":" + job.getSourceJobId(), job);
            }
        });
        return byKey;
    }

    private record NormalizedListing(String sourcePlatform, String sourceJobId, String key, JobCaptureRequest request) {
    }

    private JobDescription buildNewListing(
            AppUser user,
            String sourcePlatform,
            String sourceJobId,
            JobCaptureRequest request,
            String collectionExperience,
            LocalDateTime now
    ) {
        JobDescription jobDescription = new JobDescription();
        jobDescription.setUser(user);
        applyCaptureRequest(jobDescription, request);
        jobDescription.setSourcePlatform(sourcePlatform);
        jobDescription.setSourceUrl(request.sourceUrl().trim());
        jobDescription.setSourceJobId(sourceJobId);
        jobDescription.setContentFingerprint(ContentFingerprints.job(jobDescription));
        jobDescription.setCaptureDepth(CaptureDepth.LISTING);
        jobDescription.setCollectionExperience(collectionExperience);
        jobDescription.setLastSeenAt(now);
        return jobDescription;
    }

    public JobDescriptionResponse update(Long id, JobDescriptionRequest request) {
        AppUser precheckUser = currentUserService.getCurrentUser();
        JobDescription existing = getEntityForUser(id, precheckUser.getId());
        JobDescription computed = prepareComputedJob(request, existing);
        return UserOwnedServiceSupport.inTransaction(transactionTemplate, () -> {
            AppUser user = lockCurrentUser();
            JobDescription jobDescription = getEntityForUser(id, user.getId());
            applyRequest(jobDescription, request);
            jobDescription.setContentFingerprint(computed.getContentFingerprint());
            copySemanticEmbedding(jobDescription, computed);
            return JobDescriptionResponse.from(jobDescriptionRepository.save(jobDescription));
        });
    }

    private JobDescription prepareComputedJob(JobDescriptionRequest request, JobDescription existing) {
        JobDescription computed = new JobDescription();
        applyRequest(computed, request);
        computed.setContentFingerprint(ContentFingerprints.job(computed));
        copySemanticEmbedding(computed, existing);
        if (!semanticEmbeddingService.isCurrent(computed)) {
            semanticEmbeddingService.refresh(computed);
        }
        return computed;
    }

    private static void copySemanticEmbedding(JobDescription target, JobDescription source) {
        target.setSemanticEmbedding(source.getSemanticEmbedding());
        target.setSemanticEmbeddingFingerprint(source.getSemanticEmbeddingFingerprint());
        target.setSemanticEmbeddingModelKey(source.getSemanticEmbeddingModelKey());
    }

    @Transactional
    public void delete(Long id) {
        AppUser user = lockCurrentUser();
        JobDescription jobDescription = getEntityForUser(id, user.getId());
        // 与 ResumeService.delete() 同理：analysis_history 对 job_description 挂着
        // ON DELETE CASCADE（V3 迁移），删岗位会连带删掉 PENDING 记录，worker
        // 却仍在跑，于是「进行中」计数凭空减少。锁用的是与 AnalysisSubmitGuard
        // 相同的用户行锁，保证检查与删除之间插不进新的提交。
        if (analysisHistoryRepository.existsByJobDescription_IdAndStatus(id, AnalysisStatus.PENDING)) {
            throw new BusinessException(
                    "ANALYSIS_DELETE_PENDING",
                    "an analysis using this job description is still running, please wait for it to finish"
            );
        }
        jobDescriptionRepository.delete(jobDescription);
    }

    /**
     * 与 ResumeService 一样先锁住用户行再计数：否则两个并发的 /import
     * 会各自读到配额用尽前的旧计数，双双通过校验后把上限顶穿。
     */
    private AppUser lockCurrentUser() {
        return UserOwnedServiceSupport.lockUser(appUserRepository, currentUserService.getCurrentUser().getId());
    }

    /**
     * 简历侧有份数与字节数双重配额，岗位侧此前一份都没有：单条 JD 上限约 4 万字符，
     * /import 一次 50 条且可无限次调用，任何登录用户都能把存储撑满。
     */
    private void enforceJobDescriptionCount(AppUser user, int incoming) {
        long existing = jobDescriptionRepository.countByUserId(user.getId());
        if (existing + incoming > maxJobDescriptionsPerUser) {
            throw new BusinessException(
                    "JOB_DESCRIPTION_QUOTA_EXCEEDED",
                    "job description count exceeds the maximum of " + maxJobDescriptionsPerUser
            );
        }
    }

    @Transactional(readOnly = true)
    public JobDescription getEntityForCurrentUser(Long id) {
        AppUser user = currentUserService.getCurrentUser();
        return getEntityForUser(id, user.getId());
    }

    private JobDescription getEntityForUser(Long id, Long userId) {
        return jobDescriptionRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResourceNotFoundException("job description", id));
    }

    private void applyRequest(JobDescription jobDescription, JobDescriptionRequest request) {
        jobDescription.setTitle(request.title());
        jobDescription.setCompanyName(request.companyName());
        jobDescription.setLocation(request.location());
        jobDescription.setEmploymentType(request.employmentType());
        jobDescription.setDescription(request.description());
        jobDescription.setRequirements(request.requirements());
    }

    private void applyCaptureRequest(JobDescription jobDescription, JobCaptureRequest request) {
        jobDescription.setTitle(request.title().trim());
        jobDescription.setCompanyName(request.companyName().trim());
        jobDescription.setLocation(UserOwnedServiceSupport.trimToNull(request.location()));
        jobDescription.setEmploymentType(UserOwnedServiceSupport.trimToNull(request.employmentType()));
        jobDescription.setDescription(request.description().trim());
        jobDescription.setRequirements(UserOwnedServiceSupport.trimToNull(request.requirements()));
    }

    private String normalizeSourcePlatform(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (normalized.isBlank() || normalized.length() > 32) {
            throw new BusinessException("VALIDATION_ERROR", "sourcePlatform must contain 1 to 32 characters");
        }
        return normalized;
    }

    private String normalizeSourceJobId(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isBlank() || normalized.length() > 160) {
            throw new BusinessException("VALIDATION_ERROR", "sourceJobId must contain 1 to 160 characters");
        }
        return normalized;
    }
}
