package com.arthur.jdragresume.sidecar;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.entity.ResumeChunk;
import com.arthur.jdragresume.exception.ResourceNotFoundException;
import com.arthur.jdragresume.rag.LuceneVectorIndex;
import com.arthur.jdragresume.rag.RagProperties;
import com.arthur.jdragresume.rag.ResumeIndexStore;
import com.arthur.jdragresume.rag.ResumeRagService;
import com.arthur.jdragresume.rag.RetrievedChunk;
import com.arthur.jdragresume.rag.TextChunker;
import com.arthur.jdragresume.repository.JobDescriptionRepository;
import com.arthur.jdragresume.repository.ResumeChunkRepository;
import com.arthur.jdragresume.repository.ResumeRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.service.ResumeTextExtractor;
import com.arthur.jdragresume.service.ResumeTextQualityValidator;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.PdfLayoutResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarDiagnoseResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarJdInput;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarRerankRequest;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarRerankResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.SidecarResumeChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PythonSidecarIntegrationTests {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void pdfExtractorPrefersPythonSidecarWhenEnabledAndHealthy() throws Exception {
        byte[] samplePdf = createSingleColumnPdf("Fallback Tika Text Java Backend Spring Boot");
        AtomicInteger sidecarCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/parse/pdf-layout", exchange -> {
            sidecarCalls.incrementAndGet();
            String body = """
                    {
                      "reconstructed_text": "Arthur Wu\\n\\n专业技能\\nJava 21 Spring Boot MySQL Redis\\n\\n项目经历\\n主导 ResumeLens 双栏简历解析与 RAG 检索系统。",
                      "page_count": 1,
                      "detected_layout": "two_column",
                      "column_split_ratio": 0.36,
                      "detected_sections": ["专业技能", "项目经历"],
                      "page_layouts": ["two_column"],
                      "elapsed_ms": 4.2
                    }
                    """;
            sendJson(exchange, 200, body);
        });
        server.start();
        try {
            PythonSidecarProperties props = sidecarProps(server.getAddress().getPort());
            PythonSidecarClient client = new PythonSidecarClient(props, objectMapper);
            ResumeTextExtractor extractor = new ResumeTextExtractor(new ResumeTextQualityValidator(), client, props);

            MockMultipartFile file = new MockMultipartFile("file", "two-col.pdf", "application/pdf", samplePdf);
            String extracted = extractor.extract(file);

            assertEquals(1, sidecarCalls.get());
            assertTrue(extracted.contains("主导 ResumeLens 双栏简历解析与 RAG 检索系统"), extracted);
            assertFalse(extracted.contains("Fallback Tika Text"), extracted);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pdfExtractorFallsBackToTikaOnSidecar500TimeoutOrConnectionRefused() throws Exception {
        byte[] samplePdf = createSingleColumnPdf("Arthur Chen Java Backend Developer Spring Boot MySQL Redis");
        MockMultipartFile file = new MockMultipartFile("file", "resume.pdf", "application/pdf", samplePdf);

        // 1) Sidecar returns HTTP 500 -> seamless fallback to Apache Tika
        HttpServer errorServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        errorServer.createContext("/v1/parse/pdf-layout", exchange -> sendJson(exchange, 500, "{\"error\":\"boom\"}"));
        errorServer.start();
        try {
            PythonSidecarProperties props = sidecarProps(errorServer.getAddress().getPort());
            ResumeTextExtractor extractor = new ResumeTextExtractor(
                    new ResumeTextQualityValidator(),
                    new PythonSidecarClient(props, objectMapper),
                    props
            );
            String parsed = extractor.extract(file);
            assertTrue(parsed.contains("Java Backend Developer Spring Boot"), parsed);
        } finally {
            errorServer.stop(0);
        }

        // 2) Sidecar times out -> seamless fallback to Apache Tika
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/v1/parse/pdf-layout", exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendJson(exchange, 200, "{\"reconstructed_text\":\"too late\"}");
        });
        slowServer.start();
        try {
            PythonSidecarProperties props = sidecarProps(slowServer.getAddress().getPort());
            props.setReadTimeoutMs(200);
            ResumeTextExtractor extractor = new ResumeTextExtractor(
                    new ResumeTextQualityValidator(),
                    new PythonSidecarClient(props, objectMapper),
                    props
            );
            String parsed = extractor.extract(file);
            assertTrue(parsed.contains("Java Backend Developer Spring Boot"), parsed);
        } finally {
            slowServer.stop(0);
        }

        // 3) Sidecar down (port closed) -> seamless fallback to Apache Tika
        int closedPort = findUnusedPort();
        PythonSidecarProperties deadProps = sidecarProps(closedPort);
        deadProps.setConnectTimeoutMs(300);
        deadProps.setReadTimeoutMs(300);
        ResumeTextExtractor deadExtractor = new ResumeTextExtractor(
                new ResumeTextQualityValidator(),
                new PythonSidecarClient(deadProps, objectMapper),
                deadProps
        );
        String parsed = deadExtractor.extract(file);
        assertTrue(parsed.contains("Java Backend Developer Spring Boot"), parsed);
    }

    @Test
    void ragServiceUsesSidecarRerankOrderWhileStrictlyEnforcingJava072GateAndFallback() throws Exception {
        String chunk0 = "教育背景：软件工程本科毕业，系统修读操作系统、计算机网络、数据库原理、数据结构与算法设计等核心课程，连续三年获得校级一等奖学金，参与学院实验室软件工程课程设计并负责基础文档编写与测试整理工作。".repeat(3);
        String chunk1 = "项目经历：主导基于 Java 21 Spring Boot、Python FastAPI、Redis 与本地 ONNX 向量索引的智能简历匹配 RAG 精排服务落地，设计 0.72 语义阈值门控与交叉特征重排引擎，并完成跨进程全链路容错回退。".repeat(3);
        String chunk2 = "无关噪音：业余时间热衷咖啡手冲烘焙、城市徒步露营、摄影构图与线下读书沙龙活动组织策划，曾担任校园音乐社团外联负责人，擅长海报配色与舞台灯光现场协调。".repeat(3);
        String document = String.join("\n\n", chunk0, chunk1, chunk2);

        RagProperties ragProps = new RagProperties();
        ragProps.setHybridEnabled(true);
        ragProps.setMinSimilarity(0.72);
        ragProps.setTopK(5);
        ragProps.setDualQueryEnabled(false);
        ragProps.setChunkSize(320);
        ragProps.setChunkOverlap(0);

        TextChunker chunker = new TextChunker(ragProps);
        List<String> splitChunks = chunker.split(document);
        assertEquals(3, splitChunks.size(), "Expected 3 chunks: " + splitChunks);

        List<ResumeChunk> stored = new ArrayList<>();
        ResumeChunkRepository chunkRepo = (ResumeChunkRepository) Proxy.newProxyInstance(
                ResumeChunkRepository.class.getClassLoader(),
                new Class<?>[] {ResumeChunkRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByResumeIdOrderByChunkIndexAsc" -> List.copyOf(stored);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        // Query vector = [1, 0]. chunk0 raw=0.80, chunk1 raw=0.76, chunk2 raw=0.50 (< 0.72!)
        EmbeddingModel embeddings = (EmbeddingModel) Proxy.newProxyInstance(
                EmbeddingModel.class.getClassLoader(),
                new Class<?>[] {EmbeddingModel.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("embed")) throw new UnsupportedOperationException(method.getName());
                    @SuppressWarnings("unchecked")
                    List<String> texts = (List<String>) args[0];
                    return texts.stream().map(t -> {
                        if (t.startsWith(ragProps.getQueryPrefix())) return new float[] {1.0f, 0.0f};
                        if (t.contains("教育背景")) return new float[] {0.80f, 0.60f};
                        if (t.contains("项目经历")) return new float[] {0.76f, 0.649923f};
                        return new float[] {0.50f, 0.866025f};
                    }).toList();
                }
        );
        ResumeIndexStore store = new ResumeIndexStore(chunkRepo) {
            @Override
            public List<ResumeChunk> replace(Long resumeId, List<ResumeChunk> replacements) {
                stored.clear();
                stored.addAll(replacements);
                return List.copyOf(stored);
            }
        };

        AppUser user = new AppUser();
        Resume resume = new Resume();
        ReflectionTestUtils.setField(resume, "id", 88L);
        resume.setUser(user);
        resume.setRawText(document);
        JobDescription job = new JobDescription();
        job.setTitle("AI 后端工程师");
        job.setDescription("负责智能简历匹配");
        job.setRequirements("熟悉 Java、Spring Boot、Python、FastAPI、Redis");

        // Sidecar intentionally puts chunk-2 (raw=0.50) first AND elevates chunk-1 over chunk-0.
        // Java MUST honor chunk-1 > chunk-0, yet MUST STILL reject chunk-2 as below-threshold!
        HttpServer rerankServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rerankServer.createContext("/v1/rerank", exchange -> sendJson(exchange, 200, """
                {
                  "semantic_threshold": 0.72,
                  "top_k": 5,
                  "short_circuited": false,
                  "kept_count": 2,
                  "over_topk_count": 0,
                  "filtered_count": 1,
                  "boost_would_cross_count": 0,
                  "chunks": [
                    {"chunk_id": "chunk-2", "section": "正文", "text": "x", "raw_score": 0.50, "boosted_score": 0.95, "rerank_score": 0.96, "matched_keywords": [], "kept": false, "status": "filtered_below_threshold"},
                    {"chunk_id": "chunk-1", "section": "项目", "text": "x", "raw_score": 0.76, "boosted_score": 0.88, "rerank_score": 0.94, "matched_keywords": ["Java", "FastAPI"], "kept": true, "status": "kept"},
                    {"chunk_id": "chunk-0", "section": "教育", "text": "x", "raw_score": 0.80, "boosted_score": 0.80, "rerank_score": 0.81, "matched_keywords": [], "kept": true, "status": "kept"}
                  ]
                }
                """));
        rerankServer.start();
        try (LuceneVectorIndex index = new LuceneVectorIndex(objectMapper, tempDir.toString())) {
            PythonSidecarProperties sidecarProps = sidecarProps(rerankServer.getAddress().getPort());
            ResumeRagService service = new ResumeRagService(
                    embeddings, chunkRepo, chunker, ragProps, objectMapper, store, index,
                    new PythonSidecarClient(sidecarProps, objectMapper), sidecarProps
            );
            List<RetrievedChunk> results = service.retrieve(user, resume, job);

            List<RetrievedChunk> kept = results.stream().filter(RetrievedChunk::kept).toList();
            assertEquals(List.of(1, 0), kept.stream().map(RetrievedChunk::chunkIndex).toList());
            RetrievedChunk noise = results.stream().filter(c -> c.chunkIndex() == 2).findFirst().orElseThrow();
            assertFalse(noise.kept(), "Java 0.72 gate must NEVER allow rawSimilarity < 0.72 to pass");
            assertEquals("below-threshold", noise.status());
        } finally {
            rerankServer.stop(0);
        }

        // When sidecar is unreachable, ResumeRagService falls back cleanly to native Java ordering.
        try (LuceneVectorIndex index = new LuceneVectorIndex(objectMapper, tempDir.resolve("fallback").toString())) {
            PythonSidecarProperties deadProps = sidecarProps(findUnusedPort());
            deadProps.setConnectTimeoutMs(250);
            deadProps.setReadTimeoutMs(250);
            ResumeRagService service = new ResumeRagService(
                    embeddings, chunkRepo, chunker, ragProps, objectMapper, store, index,
                    new PythonSidecarClient(deadProps, objectMapper), deadProps
            );
            List<RetrievedChunk> results = service.retrieve(user, resume, job);
            assertEquals(2, results.stream().filter(RetrievedChunk::kept).count());
        }
    }

    @Test
    void diagnoseClientRedactsPiiBeforeSendingOutboundToSidecar() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/diagnose", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(exchange, 200, """
                    {
                      "match_score": 86.5,
                      "verdict": "strong_match",
                      "short_circuited": false,
                      "llm_calls": 1,
                      "summary": "高度匹配",
                      "strengths": ["Java + Python 双栈"],
                      "gaps": [],
                      "suggestions": [],
                      "citations": [],
                      "trace": []
                    }
                    """);
        });
        server.start();
        try {
            PythonSidecarProperties props = sidecarProps(server.getAddress().getPort());
            PythonSidecarClient client = new PythonSidecarClient(props, objectMapper);
            SidecarDiagnoseRequest req = new SidecarDiagnoseRequest(
                    new SidecarJdInput("AI 后端工程师", "联系 hr@company.com", "熟悉 Java 与 Python"),
                    List.of(new SidecarResumeChunk(
                            "chunk-0",
                            "项目",
                            "主导 ResumeLens 研发，手机 13812345678，邮箱 arthur@example.com",
                            0.88
                    )),
                    0.72, 5, true, 0.035, 3, "mock", 1
            );

            Optional<SidecarDiagnoseResponse> resp = client.diagnoseMatch(req);
            assertTrue(resp.isPresent());
            assertEquals(86.5, resp.get().matchScore(), 0.01);

            String outbound = capturedBody.get();
            assertNotNull(outbound);
            assertFalse(outbound.contains("13812345678"), "phone must be redacted before leaving Java");
            assertFalse(outbound.contains("arthur@example.com"), "email must be redacted before leaving Java");
            assertFalse(outbound.contains("hr@company.com"), "JD email must be redacted before leaving Java");
            assertTrue(outbound.contains("[手机号]"), outbound);
            assertTrue(outbound.contains("[邮箱]"), outbound);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sidecarDiagnosisServiceBlocksCrossUserIdorAccess() {
        AppUser owner = new AppUser();
        ReflectionTestUtils.setField(owner, "id", 101L);

        CurrentUserService currentUserService = mock(CurrentUserService.class);
        when(currentUserService.getCurrentUser()).thenReturn(owner);

        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        JobDescriptionRepository jobRepo = mock(JobDescriptionRepository.class);
        ResumeRagService ragService = mock(ResumeRagService.class);
        PythonSidecarClient sidecarClient = mock(PythonSidecarClient.class);

        PythonSidecarProperties props = new PythonSidecarProperties();
        props.setEnabled(true);

        // Another user's resume -> scoped lookup returns empty -> 404 ResourceNotFoundException
        when(resumeRepo.findByIdAndUserId(999L, 101L)).thenReturn(Optional.empty());

        SidecarDiagnosisService service = new SidecarDiagnosisService(
                currentUserService, resumeRepo, jobRepo, ragService, new RagProperties(), sidecarClient, props
        );

        assertThrows(ResourceNotFoundException.class, () -> service.diagnose(999L, 1L, "mock"));
        verify(resumeRepo).findByIdAndUserId(999L, 101L);
        verifyNoInteractions(ragService, sidecarClient);

        // Own resume but another user's job -> scoped lookup returns empty -> 404 ResourceNotFoundException
        Resume ownResume = new Resume();
        ReflectionTestUtils.setField(ownResume, "id", 10L);
        when(resumeRepo.findByIdAndUserId(10L, 101L)).thenReturn(Optional.of(ownResume));
        when(jobRepo.findByIdAndUserId(888L, 101L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.diagnose(10L, 888L, "mock"));
        verify(jobRepo).findByIdAndUserId(888L, 101L);
        verifyNoInteractions(ragService, sidecarClient);
    }

    @Test
    void liveCrossProcessEndToEndWithRealPythonSidecarWhenConfigured() throws Exception {
        String liveUrl = System.getProperty("python.sidecar.e2e.url", System.getenv("PYTHON_SIDECAR_E2E_URL"));
        Assumptions.assumeTrue(liveUrl != null && !liveUrl.isBlank(),
                "Set -Dpython.sidecar.e2e.url=http://127.0.0.1:<port> to run live cross-process E2E verification");

        PythonSidecarProperties props = new PythonSidecarProperties();
        props.setEnabled(true);
        props.setBaseUrl(liveUrl);
        props.setConnectTimeoutMs(3000);
        props.setReadTimeoutMs(10000);
        props.setDiagnoseTimeoutMs(15000);

        PythonSidecarClient client = new PythonSidecarClient(props, objectMapper);
        assertTrue(client.checkHealth(), "Python sidecar /health must return 200 at " + liveUrl);

        // 1) Real two-column PDF generated in Java PDFBox -> Python PyMuPDF + NumPy XY-Cut -> Java DTO
        byte[] twoColPdf = createTwoColumnEnglishResumePdf();
        Optional<PdfLayoutResponse> layoutOpt = client.parsePdfLayout("arthur-two-col.pdf", twoColPdf);
        assertTrue(layoutOpt.isPresent(), "Sidecar must parse two-column PDF");
        PdfLayoutResponse layout = layoutOpt.get();
        assertEquals("two_column", layout.detectedLayout());
        assertNotNull(layout.columnSplitRatio());
        assertTrue(layout.columnSplitRatio() >= 0.25 && layout.columnSplitRatio() <= 0.55);

        String reconstructed = layout.reconstructedText();
        int idxLeftEnd = reconstructed.indexOf("GPA 3.85 Honors");
        int idxRightStart = reconstructed.indexOf("Projects");
        assertTrue(idxLeftEnd > 0 && idxRightStart > idxLeftEnd,
                "Left column must finish completely before right column starts:\n" + reconstructed);

        // Also verify ResumeTextExtractor end-to-end uses the live sidecar output!
        ResumeTextExtractor extractor = new ResumeTextExtractor(new ResumeTextQualityValidator(), client, props);
        String extractedViaService = extractor.extract(
                new MockMultipartFile("file", "arthur-two-col.pdf", "application/pdf", twoColPdf)
        );
        assertTrue(extractedViaService.indexOf("GPA 3.85 Honors") < extractedViaService.indexOf("Projects"));

        // 2) Real scikit-learn cross-interaction rerank (/v1/rerank)
        SidecarRerankRequest rerankReq = new SidecarRerankRequest(
                new SidecarJdInput("AI Backend Engineer", "Build RAG resume matching", "Java, Spring Boot, Python, FastAPI, Redis"),
                List.of(
                        new SidecarResumeChunk("chunk-0", "summary", "Java Java Java general software work", 0.76),
                        new SidecarResumeChunk("chunk-1", "projects", "Built Java Spring Boot + Python FastAPI + Redis RAG resume matching service", 0.76),
                        new SidecarResumeChunk("chunk-2", "projects", "Java Spring Boot Python FastAPI Redis RAG", 0.68)
                ),
                0.72, 5, true, 0.035, 3
        );
        Optional<SidecarRerankResponse> rerankOpt = client.rerankChunks(rerankReq);
        assertTrue(rerankOpt.isPresent());
        SidecarRerankResponse rerankResp = rerankOpt.get();
        assertEquals(2, rerankResp.keptCount());
        assertEquals(1, rerankResp.filteredCount());
        assertEquals("chunk-1", rerankResp.chunks().stream().filter(c -> c.kept()).findFirst().orElseThrow().chunkId());
        assertNotNull(rerankResp.chunks().getFirst().featureBreakdown());

        // 3) Real LangGraph diagnosis (/v1/diagnose) with Java PromptRedactor + Python citation verification
        SidecarDiagnoseRequest diagReq = new SidecarDiagnoseRequest(
                rerankReq.jd(),
                List.of(new SidecarResumeChunk(
                        "chunk-1",
                        "projects",
                        "Built Java Spring Boot + Python FastAPI + Redis RAG service. Contact 13812345678 arthur@example.com",
                        0.86
                )),
                0.72, 5, true, 0.035, 3, "mock", 1
        );
        Optional<SidecarDiagnoseResponse> diagOpt = client.diagnoseMatch(diagReq);
        assertTrue(diagOpt.isPresent());
        SidecarDiagnoseResponse diag = diagOpt.get();
        assertFalse(diag.shortCircuited());
        assertTrue(diag.matchScore() > 0);
        assertNotNull(diag.citations());
        assertFalse(diag.citations().isEmpty());
        assertTrue(diag.citations().stream().allMatch(c -> c.verified()));
        assertTrue(diag.trace() != null && !diag.trace().isEmpty());

        // A retained two-character chunk cannot provide a valid quote under the minimum quote length rule.
        // Confirm that the real Python schema and Java DTO preserve the fail-closed diagnosis after repair.
        SidecarDiagnoseRequest invalidQuoteReq = new SidecarDiagnoseRequest(
                new SidecarJdInput("Go engineer", "Go", "Go"),
                List.of(new SidecarResumeChunk("short", "skills", "Go", 0.88)),
                0.72, 5, true, 0.035, 3, "mock", 1
        );
        SidecarDiagnoseResponse withheld = client.diagnoseMatch(invalidQuoteReq).orElseThrow();
        assertFalse(withheld.shortCircuited());
        assertEquals(2, withheld.llmCalls());
        assertEquals(0.0, withheld.matchScore(), 0.01);
        assertEquals("insufficient_evidence", withheld.verdict());
        assertTrue(withheld.citationVerification().degraded());
        assertEquals(1, withheld.citationVerification().repairAttempts());
        assertTrue(withheld.strengths().isEmpty());
        assertTrue(withheld.gaps().isEmpty());
        assertTrue(withheld.suggestions().isEmpty());
        assertTrue(withheld.citations().isEmpty());
    }

    private static PythonSidecarProperties sidecarProps(int port) {
        PythonSidecarProperties props = new PythonSidecarProperties();
        props.setEnabled(true);
        props.setBaseUrl("http://127.0.0.1:" + port);
        props.setConnectTimeoutMs(1500);
        props.setReadTimeoutMs(3000);
        props.setDiagnoseTimeoutMs(5000);
        return props;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static int findUnusedPort() throws IOException {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] createSingleColumnPdf(String text) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 12);
                content.newLineAtOffset(72, 720);
                content.showText(text);
                content.endText();
            }
            document.save(buffer);
        }
        return buffer.toByteArray();
    }

    private static byte[] createTwoColumnEnglishResumePdf() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(); // 612 x 792 pt
            document.addPage(page);
            PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            PDType1Font regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            try (PDPageContentStream cs = new PDPageContentStream(document, page)) {
                // Full-width top banner
                writeLine(cs, bold, 14, 40, 740, "Arthur Wu  |  Java + Python AI Application Engineer  |  Shanghai");
                writeLine(cs, regular, 10, 40, 720, "Full-stack backend and RAG orchestration builder specializing in Spring Boot and FastAPI");

                // Left column (x=40..195) and Right column (x=250..570) share IDENTICAL Y coordinates
                String[] left = {
                        "Skills",
                        "Java 21 / Spring Boot",
                        "Python / FastAPI",
                        "LangGraph / Pydantic",
                        "MySQL / Redis / Lucene",
                        "Education",
                        "B.S. Software Eng",
                        "GPA 3.85 Honors"
                };
                String[] right = {
                        "Projects",
                        "ResumeLens AI Matching Platform",
                        "Built local ONNX vector retrieval with 0.72 gate",
                        "Added PyMuPDF XY-Cut two-column PDF parser",
                        "Added scikit-learn cross-interaction reranker",
                        "Experience",
                        "Backend & AI Engineering Intern",
                        "Reduced API P99 latency from 420ms to 85ms"
                };
                float y = 665;
                for (int i = 0; i < left.length; i++) {
                    writeLine(cs, regular, 10, 40, y, left[i]);
                    writeLine(cs, regular, 10, 255, y, right[i]);
                    y -= 24;
                }
            }
            document.save(buffer);
        }
        return buffer.toByteArray();
    }

    private static void writeLine(PDPageContentStream cs, PDType1Font font, float size, float x, float y, String text)
            throws IOException {
        cs.beginText();
        cs.setFont(font, size);
        cs.newLineAtOffset(x, y);
        cs.showText(text);
        cs.endText();
    }
}
