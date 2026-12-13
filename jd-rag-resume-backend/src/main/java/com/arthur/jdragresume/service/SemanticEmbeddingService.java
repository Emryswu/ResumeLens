package com.arthur.jdragresume.service;

import com.arthur.jdragresume.common.Sha256;
import com.arthur.jdragresume.entity.JobDescription;
import com.arthur.jdragresume.entity.Resume;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.common.LogSafe;
import com.arthur.jdragresume.rag.RagProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Builds and validates the whole-document vectors used only for cheap first-stage ranking.
 * The fine-grained RAG path still owns chunk retrieval and the final match score.
 */
@Service
public class SemanticEmbeddingService {
    private static final Logger log = LoggerFactory.getLogger(SemanticEmbeddingService.class);
    private static final int FLOAT_BYTES = Float.BYTES;

    private final EmbeddingModel embeddingModel;
    private final RagProperties properties;
    private final String modelKey;

    public SemanticEmbeddingService(EmbeddingModel embeddingModel, RagProperties properties) {
        this.embeddingModel = embeddingModel;
        this.properties = properties;
        this.modelKey = Sha256.hex(String.join("\n",
                properties.getEmbeddingModelId(),
                properties.getEmbeddingModelSha256(),
                properties.getEmbeddingTokenizerSha256(),
                properties.getModelOutputName(),
                properties.getPoolingMode(),
                String.valueOf(properties.getMaxLength()),
                String.valueOf(properties.getEmbeddingDimensions()),
                properties.getQueryPrefix()
        ));
    }

    public void refresh(Resume resume) {
        float[] embedding = embedTexts(List.of(resumeText(resume))).getFirst();
        resume.setSemanticEmbedding(encode(embedding));
        resume.setSemanticEmbeddingFingerprint(ContentFingerprints.resume(resume));
        resume.setSemanticEmbeddingModelKey(modelKey);
    }

    public void refresh(JobDescription jobDescription) {
        refreshJobs(List.of(jobDescription));
    }

    public void refreshJobs(List<JobDescription> jobs) {
        if (jobs.isEmpty()) {
            return;
        }
        List<String> inputs = jobs.stream().map(this::jobText).toList();
        List<float[]> embeddings = embedTexts(inputs);
        for (int index = 0; index < jobs.size(); index++) {
            JobDescription job = jobs.get(index);
            job.setSemanticEmbedding(encode(embeddings.get(index)));
            job.setSemanticEmbeddingFingerprint(Sha256.hex(inputs.get(index)));
            job.setSemanticEmbeddingModelKey(modelKey);
        }
    }

    public boolean isCurrent(Resume resume) {
        return cacheMatches(
                resume.getSemanticEmbedding(),
                resume.getSemanticEmbeddingFingerprint(),
                ContentFingerprints.resume(resume),
                resume.getSemanticEmbeddingModelKey()
        );
    }

    public boolean isCurrent(JobDescription job) {
        return cacheMatches(
                job.getSemanticEmbedding(),
                job.getSemanticEmbeddingFingerprint(),
                Sha256.hex(jobText(job)),
                job.getSemanticEmbeddingModelKey()
        );
    }

    public double similarity(Resume resume, JobDescription job) {
        return scorerFor(resume, () -> new IllegalStateException("semantic embedding cache is stale"))
                .applyAsDouble(job);
    }

    /** One read-only ranking pass shares a validated, decoded resume across all candidates. */
    ToDoubleFunction<JobDescription> scorerFor(Resume resume, Supplier<? extends RuntimeException> stale) {
        if (!isCurrent(resume)) {
            throw stale.get();
        }
        float[] resumeVector = decode(resume.getSemanticEmbedding());
        return job -> {
            if (!isCurrent(job)) {
                throw stale.get();
            }
            return cosineSimilarity(resumeVector, decode(job.getSemanticEmbedding()));
        };
    }

    String modelKey() {
        return modelKey;
    }

    private List<float[]> embedTexts(List<String> texts) {
        try {
            int batchSize = Math.max(1, properties.getEmbeddingBatchSize());
            List<float[]> embeddings = new ArrayList<>(texts.size());
            for (int start = 0; start < texts.size(); start += batchSize) {
                int end = Math.min(start + batchSize, texts.size());
                List<float[]> batch = embeddingModel.embed(texts.subList(start, end));
                if (batch.size() != end - start) {
                    throw new IllegalStateException("embedding model returned an unexpected batch size");
                }
                for (float[] embedding : batch) {
                    validateDimensions(embedding);
                    embeddings.add(embedding);
                }
            }
            return embeddings;
        } catch (RuntimeException ex) {
            log.error("Failed to build semantic-ranking embeddings {}", LogSafe.describe(ex));
            throw new BusinessException(
                    "SEMANTIC_EMBEDDING_FAILED",
                    "semantic ranking embedding is temporarily unavailable",
                    ex
            );
        }
    }

    private boolean cacheMatches(byte[] embedding, String fingerprint, String expectedFingerprint, String cacheModelKey) {
        return hasValidEncoding(embedding)
                && expectedFingerprint.equals(fingerprint)
                && modelKey.equals(cacheModelKey);
    }

    private boolean hasValidEncoding(byte[] embedding) {
        if (embedding == null || embedding.length != properties.getEmbeddingDimensions() * FLOAT_BYTES) {
            return false;
        }
        ByteBuffer buffer = ByteBuffer.wrap(embedding).order(ByteOrder.BIG_ENDIAN);
        while (buffer.hasRemaining()) {
            if (!Float.isFinite(buffer.getFloat())) {
                return false;
            }
        }
        return true;
    }

    private void validateDimensions(float[] embedding) {
        if (embedding == null || embedding.length != properties.getEmbeddingDimensions()) {
            throw new IllegalStateException(
                    "expected " + properties.getEmbeddingDimensions() + " embedding dimensions"
            );
        }
        for (float value : embedding) {
            if (!Float.isFinite(value)) {
                throw new IllegalStateException("embedding contains a non-finite value");
            }
        }
    }

    private String resumeText(Resume resume) {
        return "Resume title: " + nullToEmpty(resume.getTitle())
                + "\nResume:\n" + nullToEmpty(resume.getRawText());
    }

    private String jobText(JobDescription job) {
        return properties.getQueryPrefix()
                + "\nJob title: " + nullToEmpty(job.getTitle())
                + "\nJob description: " + nullToEmpty(job.getDescription())
                + "\nRequirements: " + nullToEmpty(job.getRequirements());
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    static byte[] encode(float[] vector) {
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * FLOAT_BYTES).order(ByteOrder.BIG_ENDIAN);
        for (float value : vector) {
            buffer.putFloat(value);
        }
        return buffer.array();
    }

    static float[] decode(byte[] bytes) {
        if (bytes == null || bytes.length % FLOAT_BYTES != 0) {
            throw new IllegalArgumentException("invalid float vector encoding");
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        float[] vector = new float[bytes.length / FLOAT_BYTES];
        for (int index = 0; index < vector.length; index++) {
            vector[index] = buffer.getFloat();
        }
        return vector;
    }

    static double cosineSimilarity(float[] left, float[] right) {
        if (left.length == 0 || left.length != right.length) {
            return 0.0;
        }
        double dot = 0.0;
        double leftNorm = 0.0;
        double rightNorm = 0.0;
        for (int index = 0; index < left.length; index++) {
            dot += (double) left[index] * right[index];
            leftNorm += (double) left[index] * left[index];
            rightNorm += (double) right[index] * right[index];
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) {
            return 0.0;
        }
        return Math.max(-1.0, Math.min(1.0, dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm))));
    }
}
