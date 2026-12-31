package com.arthur.jdragresume.service;

import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.sidecar.PythonSidecarClient;
import com.arthur.jdragresume.sidecar.PythonSidecarDtos.PdfLayoutResponse;
import com.arthur.jdragresume.sidecar.PythonSidecarProperties;
import org.apache.tika.exception.TikaException;
import org.apache.tika.exception.WriteLimitReachedException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.AutoDetectParserConfig;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Service
public class ResumeTextExtractor {
    static final int MAX_RAW_TEXT_CHARS = 200_000;
    private static final Set<String> PLAIN_TEXT_EXTENSIONS = Set.of("txt", "md");

    private static final EmbeddedDocumentExtractor SKIP_EMBEDDED = new EmbeddedDocumentExtractor() {
        @Override
        public boolean shouldParseEmbedded(Metadata metadata) {
            return false;
        }

        @Override
        public void parseEmbedded(
                InputStream stream,
                ContentHandler handler,
                Metadata metadata,
                boolean outputHtml
        ) {
            // Resume matching only needs the outer document text.
        }
    };

    private static final Logger log = LoggerFactory.getLogger(ResumeTextExtractor.class);
    private static final byte[] PDF_MAGIC = new byte[] {'%', 'P', 'D', 'F', '-'};

    private final AutoDetectParser parser;
    private final ResumeTextQualityValidator qualityValidator;
    private final PythonSidecarClient pythonSidecarClient;
    private final PythonSidecarProperties pythonSidecarProperties;

    public ResumeTextExtractor(ResumeTextQualityValidator qualityValidator) {
        this(qualityValidator, null, new PythonSidecarProperties());
    }

    @Autowired
    public ResumeTextExtractor(
            ResumeTextQualityValidator qualityValidator,
            PythonSidecarClient pythonSidecarClient,
            PythonSidecarProperties pythonSidecarProperties
    ) {
        this.qualityValidator = qualityValidator;
        this.pythonSidecarClient = pythonSidecarClient;
        this.pythonSidecarProperties = pythonSidecarProperties != null
                ? pythonSidecarProperties
                : new PythonSidecarProperties();
        AutoDetectParser autoDetectParser = new AutoDetectParser();
        AutoDetectParserConfig config = new AutoDetectParserConfig();
        // maximumDepth limits XHTML element nesting, not embedded documents (SKIP_EMBEDDED covers those).
        // Bold or italic runs in an ordinary DOCX already nest past 4, so keep Tika's default.
        config.setMaximumPackageEntryDepth(2);
        autoDetectParser.setAutoDetectParserConfig(config);
        this.parser = autoDetectParser;
    }

    public String extract(MultipartFile file) {
        String extension = extensionOf(file.getOriginalFilename());
        try {
            if (PLAIN_TEXT_EXTENSIONS.contains(extension)) {
                return qualityValidator.validate(readPlainText(file));
            }
            Optional<String> sidecarText = tryExtractPdfWithSidecar(file, extension);
            if (sidecarText.isPresent()) {
                return sidecarText.get();
            }
            return qualityValidator.validate(parseWithTika(file));
        } catch (BusinessException ex) {
            throw ex;
        } catch (WriteLimitReachedException ex) {
            throw tooLong();
        } catch (IOException | SAXException | TikaException ex) {
            if (WriteLimitReachedException.isWriteLimitReached(ex)) {
                throw tooLong();
            }
            log.warn("Failed to parse uploaded resume with extension {}: {}", extension, LogSafe.describe(ex));
            throw new BusinessException("RESUME_PARSE_FAILED", "无法读取简历文件内容，请确认文件未损坏或加密，也可以直接粘贴简历正文", ex);
        }
    }

    private Optional<String> tryExtractPdfWithSidecar(MultipartFile file, String extension) throws IOException {
        if (pythonSidecarClient == null
                || !pythonSidecarProperties.isEnabled()
                || !pythonSidecarProperties.isPdfLayoutEnabled()) {
            return Optional.empty();
        }
        if (!isPdfCandidate(file, extension)) {
            return Optional.empty();
        }
        byte[] pdfBytes = file.getBytes();
        if (!hasPdfMagic(pdfBytes)) {
            return Optional.empty();
        }
        Optional<PdfLayoutResponse> response = pythonSidecarClient.parsePdfLayout(file.getOriginalFilename(), pdfBytes);
        if (response.isEmpty()) {
            return Optional.empty();
        }
        String reconstructed = response.get().reconstructedText();
        if (reconstructed == null || reconstructed.isBlank()) {
            return Optional.empty();
        }
        if (reconstructed.length() > MAX_RAW_TEXT_CHARS) {
            throw tooLong();
        }
        try {
            String validated = qualityValidator.validate(reconstructed);
            log.info(
                    "Parsed PDF resume via Python sidecar layout={} pages={} sections={}",
                    response.get().detectedLayout(),
                    response.get().pageCount(),
                    response.get().detectedSections() == null ? 0 : response.get().detectedSections().size()
            );
            return Optional.of(validated);
        } catch (BusinessException ex) {
            log.warn("Python sidecar PDF output did not pass quality validator, falling back to Tika: {}", LogSafe.describe(ex));
            return Optional.empty();
        }
    }

    private static boolean isPdfCandidate(MultipartFile file, String extension) {
        if ("pdf".equals(extension)) {
            return true;
        }
        String contentType = file.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/pdf")) {
            return true;
        }
        try (InputStream in = file.getInputStream()) {
            byte[] header = in.readNBytes(PDF_MAGIC.length);
            return hasPdfMagic(header);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean hasPdfMagic(byte[] bytes) {
        if (bytes == null || bytes.length < PDF_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PDF_MAGIC.length; i++) {
            if (bytes[i] != PDF_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private String readPlainText(MultipartFile file) throws IOException {
        StringBuilder text = new StringBuilder();
        char[] buffer = new char[4096];
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8))) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                if (text.length() + read > MAX_RAW_TEXT_CHARS) {
                    throw tooLong();
                }
                text.append(buffer, 0, read);
            }
        }
        return text.toString();
    }

    private String parseWithTika(MultipartFile file) throws IOException, SAXException, TikaException {
        try (InputStream inputStream = file.getInputStream()) {
            BodyContentHandler handler = new BodyContentHandler(MAX_RAW_TEXT_CHARS);
            Metadata metadata = new Metadata();
            ParseContext context = new ParseContext();
            context.set(EmbeddedDocumentExtractor.class, SKIP_EMBEDDED);
            parser.parse(inputStream, handler, metadata, context);
            return handler.toString();
        }
    }

    private static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dotIndex = filename.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == filename.length() - 1) {
            return "";
        }
        return filename.substring(dotIndex + 1).toLowerCase(Locale.ROOT);
    }

    private static BusinessException tooLong() {
        return new BusinessException(
                "RESUME_TEXT_TOO_LONG",
                "resume text exceeds the maximum of " + MAX_RAW_TEXT_CHARS + " characters"
        );
    }
}
