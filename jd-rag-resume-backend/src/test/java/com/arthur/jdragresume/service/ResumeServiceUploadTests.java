package com.arthur.jdragresume.service;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.AnalysisHistoryRepository;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.ResumeChunkRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResumeServiceUploadTests {
    @Test
    void rejectsCreateWhenResumeCountQuotaIsExceeded(@TempDir Path tempDir) {
        ResumeService service = service(tempDir, 30L, 0L, Optional.empty());
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.create(new com.arthur.jdragresume.dto.resume.ResumeRequest(
                        "title",
                        "Arthur",
                        null,
                        null,
                        "Java backend engineer with Spring Boot and MySQL experience."
                ))
        );
        assertEquals("RESUME_QUOTA_EXCEEDED", exception.getCode());
    }

    @Test
    void rejectsUploadWhenResumeCountQuotaIsExceeded(@TempDir Path tempDir) {
        ResumeService service = service(tempDir, 30L, 0L, Optional.empty());
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.upload(sampleFile(), "title", "Arthur", null, null)
        );
        assertEquals("RESUME_QUOTA_EXCEEDED", exception.getCode());
    }

    @Test
    void rejectsUploadWhenStoredBytesQuotaIsExceeded(@TempDir Path tempDir) {
        ResumeService service = service(tempDir, 0L, 209_715_200L, Optional.empty());
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.upload(sampleFile(), "title", "Arthur", null, null)
        );
        assertEquals("RESUME_STORAGE_QUOTA_EXCEEDED", exception.getCode());
    }

    @Test
    void deletesOrphanFileWhenDatabaseSaveFails(@TempDir Path tempDir) throws Exception {
        ResumeService service = service(tempDir, 0L, 0L, Optional.of(new RuntimeException("db down")));
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> service.upload(sampleFile(), "title", "Arthur", null, null)
        );
        assertEquals("FILE_SAVE_FAILED", exception.getCode());
        Path userDir = tempDir.resolve("1");
        if (Files.exists(userDir)) {
            try (Stream<Path> files = Files.list(userDir)) {
                assertEquals(0, files.count());
            }
        }
    }

    @Test
    void rejectsDeleteWhileAnAnalysisUsingTheResumeIsStillPending(@TempDir Path tempDir) {
        AppUser user = user();
        Resume resume = new Resume();
        resume.setUser(user);
        resume.setTitle("Backend");
        resume.setCandidateName("Arthur");
        resume.setRawText("Java");
        ReflectionTestUtils.setField(resume, "id", 5L);

        // Simulate a pending submission committed just before the user lock becomes available.
        AtomicBoolean pending = new AtomicBoolean();
        AtomicInteger deletes = new AtomicInteger();
        ResumeRepository resumeRepository = proxy(ResumeRepository.class, (ignored, method, args) ->
                switch (method.getName()) {
                    case "findByIdAndUserId" -> Optional.of(resume);
                    case "delete" -> {
                        deletes.incrementAndGet();
                        yield null;
                    }
                    case "toString" -> "ResumeRepositoryTestDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        AppUserRepository appUserRepository = proxy(AppUserRepository.class, (ignored, method, args) ->
                switch (method.getName()) {
                    case "findByIdForUpdate" -> {
                        assertEquals(user.getId(), args[0]);
                        pending.set(true);
                        yield Optional.of(user);
                    }
                    case "findById" -> throw new AssertionError("A read before the lock pins a stale MySQL snapshot");
                    case "toString" -> "AppUserRepositoryTestDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        AnalysisHistoryRepository analysisHistoryRepository =
                proxy(AnalysisHistoryRepository.class, (ignored, method, args) ->
                        switch (method.getName()) {
                            case "existsByResume_IdAndStatus" -> pending.get();
                            case "toString" -> "AnalysisHistoryRepositoryTestDouble";
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
        ResumeService service = new ResumeService(
                resumeRepository,
                proxy(ResumeChunkRepository.class, (ignored, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }),
                new CurrentUserService(appUserRepository) {
                    @Override
                    public Long getCurrentUserId() {
                        return user.getId();
                    }
                },
                appUserRepository,
                new ResumeTextExtractor(new ResumeTextQualityValidator()),
                tempDir.toString(),
                null,
                SemanticEmbeddingTestSupport.service(),
                analysisHistoryRepository
        );

        BusinessException exception = assertThrows(BusinessException.class, () -> service.delete(5L));

        assertEquals("ANALYSIS_DELETE_PENDING", exception.getCode());
        // 级联删除会连带删掉 PENDING 历史，把"进行中"计数凭空清掉，所以这里必须一行都不删
        assertEquals(0, deletes.get());
    }

    @Test
    void concurrentCreatesWithOneSlotAllowAtMostOneSuccess(@TempDir Path tempDir) throws Exception {
        AtomicLong count = new AtomicLong(0);
        ReentrantLock userLock = new ReentrantLock();
        AppUser user = user();
        ResumeRepository resumeRepository = proxy(ResumeRepository.class, (ignored, method, args) ->
                switch (method.getName()) {
                    case "countByUserId" -> count.get();
                    case "save" -> {
                        count.incrementAndGet();
                        if (userLock.isHeldByCurrentThread()) {
                            userLock.unlock();
                        }
                        yield args[0];
                    }
                    case "toString" -> "ResumeRepositoryTestDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        AppUserRepository appUserRepository = proxy(AppUserRepository.class, (ignored, method, args) -> {
            if ("findByIdForUpdate".equals(method.getName())) {
                userLock.lock();
                return Optional.of(user);
            }
            if ("toString".equals(method.getName())) {
                return "AppUserRepositoryTestDouble";
            }
            throw new UnsupportedOperationException(method.getName());
        });
        ResumeService service = new ResumeService(
                resumeRepository,
                proxy(ResumeChunkRepository.class, (ignored, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }),
                currentUser(user),
                appUserRepository,
                new ResumeTextExtractor(new ResumeTextQualityValidator()),
                tempDir.toString(),
                null,
                SemanticEmbeddingTestSupport.service(),
                null
        );
        ReflectionTestUtils.setField(service, "maxResumesPerUser", 1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger quotaRejected = new AtomicInteger();
        try {
            Future<?> first = pool.submit(() -> runCreate(service, start, userLock, successes, quotaRejected));
            Future<?> second = pool.submit(() -> runCreate(service, start, userLock, successes, quotaRejected));
            start.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, successes.get());
        assertEquals(1, quotaRejected.get());
        assertEquals(1, count.get());
    }

    @Test
    void listSummaryOmitsRawText(@TempDir Path tempDir) {
        AppUser user = user();
        Resume resume = new Resume();
        resume.setUser(user);
        resume.setTitle("Backend");
        resume.setCandidateName("Arthur");
        resume.setRawText("secret body ".repeat(20));
        ReflectionTestUtils.setField(resume, "id", 8L);

        assertTrue(com.arthur.jdragresume.dto.resume.ResumeResponse.from(resume).rawText().contains("secret body"));
        org.junit.jupiter.api.Assertions.assertNull(
                com.arthur.jdragresume.dto.resume.ResumeResponse.summary(resume).rawText()
        );
    }

    @Test
    void rejectsDisguisedUploadsWithMismatchedMagicBytesAndAcceptsValidHeaders(@TempDir Path tempDir) throws Exception {
        ResumeService service = service(tempDir, 0L, 0L, Optional.empty());
        byte[] plainBytes = "Java backend developer with Spring Boot, MySQL and Redis experience."
                .getBytes(StandardCharsets.UTF_8);

        MockMultipartFile fakePdf = new MockMultipartFile("file", "resume.pdf", "application/pdf", plainBytes);
        BusinessException pdfEx = assertThrows(BusinessException.class,
                () -> service.upload(fakePdf, "Fake PDF", "Arthur", null, null));
        assertEquals("UNSUPPORTED_FILE_TYPE", pdfEx.getCode());

        MockMultipartFile zipAsPdf = new MockMultipartFile(
                "file", "archive.pdf", "application/pdf", new byte[] {'P', 'K', 0x03, 0x04, 0x14, 0x00});
        assertEquals("UNSUPPORTED_FILE_TYPE", assertThrows(BusinessException.class,
                () -> service.upload(zipAsPdf, "Zip PDF", "Arthur", null, null)).getCode());

        MockMultipartFile fakeDocx = new MockMultipartFile(
                "file", "resume.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                plainBytes);
        assertEquals("UNSUPPORTED_FILE_TYPE", assertThrows(BusinessException.class,
                () -> service.upload(fakeDocx, "Fake DOCX", "Arthur", null, null)).getCode());

        MockMultipartFile fakeDoc = new MockMultipartFile(
                "file", "resume.doc", "application/msword", new byte[] {'M', 'Z', 0x00, 0x01});
        assertEquals("UNSUPPORTED_FILE_TYPE", assertThrows(BusinessException.class,
                () -> service.upload(fakeDoc, "Fake DOC", "Arthur", null, null)).getCode());

        MockMultipartFile binaryTxt = new MockMultipartFile(
                "file", "resume.txt", "text/plain", new byte[] {'J', 'a', 'v', 'a', 0x00, 'b', 'i', 'n'});
        assertEquals("UNSUPPORTED_FILE_TYPE", assertThrows(BusinessException.class,
                () -> service.upload(binaryTxt, "Binary TXT", "Arthur", null, null)).getCode());

        MockMultipartFile binaryMd = new MockMultipartFile(
                "file", "resume.md", "text/markdown", new byte[] {'P', 'K', 0x03, 0x04, 0x14});
        assertEquals("UNSUPPORTED_FILE_TYPE", assertThrows(BusinessException.class,
                () -> service.upload(binaryMd, "Binary MD", "Arthur", null, null)).getCode());

        Path userDir = tempDir.resolve("1");
        if (Files.exists(userDir)) {
            try (Stream<Path> files = Files.list(userDir)) {
                assertEquals(0, files.count(), "rejected disguised files must never be written to storage");
            }
        }

        java.io.ByteArrayOutputStream pdfOut = new java.io.ByteArrayOutputStream();
        try (org.apache.pdfbox.pdmodel.PDDocument doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            doc.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA_BOLD), 12);
                content.newLineAtOffset(72, 720);
                content.showText("Arthur Chen - Java backend developer with Spring Boot, MySQL and Redis");
                content.endText();
            }
            doc.save(pdfOut);
        }
        assertEquals("pdf", service.upload(
                new MockMultipartFile("file", "valid.pdf", "application/pdf", pdfOut.toByteArray()),
                "Valid PDF", "Arthur", null, null).fileExtension());

        java.io.ByteArrayOutputStream docxOut = new java.io.ByteArrayOutputStream();
        try (org.apache.poi.xwpf.usermodel.XWPFDocument doc = new org.apache.poi.xwpf.usermodel.XWPFDocument()) {
            doc.createParagraph().createRun().setText("Arthur Chen - Java backend developer with Spring Boot, MySQL and Redis.");
            doc.write(docxOut);
        }
        assertEquals("docx", service.upload(
                new MockMultipartFile("file", "valid.docx",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        docxOut.toByteArray()),
                "Valid DOCX", "Arthur", null, null).fileExtension());
    }

    private static void runCreate(
            ResumeService service,
            CountDownLatch start,
            ReentrantLock userLock,
            AtomicInteger successes,
            AtomicInteger quotaRejected
    ) {
        try {
            start.await(5, TimeUnit.SECONDS);
            service.create(new com.arthur.jdragresume.dto.resume.ResumeRequest(
                    "title",
                    "Arthur",
                    null,
                    null,
                    "Java backend engineer with Spring Boot and MySQL experience."
            ));
            successes.incrementAndGet();
        } catch (BusinessException exception) {
            if ("RESUME_QUOTA_EXCEEDED".equals(exception.getCode())) {
                quotaRejected.incrementAndGet();
            } else {
                throw exception;
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        } finally {
            if (userLock.isHeldByCurrentThread()) {
                userLock.unlock();
            }
        }
    }

    private static ResumeService service(Path tempDir, long count, long storedBytes, Optional<RuntimeException> saveFailure) {
        AppUser user = user();
        ResumeRepository resumeRepository = proxy(ResumeRepository.class, (ignored, method, args) ->
                switch (method.getName()) {
                    case "countByUserId" -> count;
                    case "sumFileSizeByUserId" -> storedBytes;
                    case "save" -> {
                        if (saveFailure.isPresent()) {
                            throw saveFailure.get();
                        }
                        yield args[0];
                    }
                    case "toString" -> "ResumeRepositoryTestDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        AppUserRepository appUserRepository = proxy(AppUserRepository.class, (ignored, method, args) ->
                switch (method.getName()) {
                    case "findByIdForUpdate" -> Optional.of(user);
                    case "toString" -> "AppUserRepositoryTestDouble";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return new ResumeService(
                resumeRepository,
                proxy(ResumeChunkRepository.class, (ignored, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }),
                currentUser(user),
                appUserRepository,
                new ResumeTextExtractor(new ResumeTextQualityValidator()),
                tempDir.toString(),
                null,
                SemanticEmbeddingTestSupport.service(),
                null
        );
    }

    private static CurrentUserService currentUser(AppUser user) {
        return new CurrentUserService(
                proxy(AppUserRepository.class, (ignored, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                })
        ) {
            @Override
            public AppUser getCurrentUser() {
                return user;
            }
        };
    }

    private static AppUser user() {
        AppUser user = new AppUser();
        user.setUsername("arthur");
        ReflectionTestUtils.setField(user, "id", 1L);
        return user;
    }

    private static MockMultipartFile sampleFile() {
        String text = "Java backend engineer with Spring Boot, MySQL and Redis experience for RAG matching.";
        return new MockMultipartFile(
                "file",
                "resume.txt",
                "text/plain",
                text.getBytes(StandardCharsets.UTF_8)
        );
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
