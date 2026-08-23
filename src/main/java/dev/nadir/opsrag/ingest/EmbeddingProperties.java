package dev.nadir.opsrag.ingest;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds {@code opsrag.embedding.*}.
 *
 * <p>{@code modelId} is recorded on every document. Embeddings from two different models
 * in one index is silent corruption — the vectors are the same shape but occupy
 * different spaces, so every query returns plausible garbage with no error raised
 * anywhere. Storing the model that produced a document is what makes that detectable.
 *
 * <p>{@code dimensions} is profile-bound (768 for nomic-embed-text, 1024 for Titan V2)
 * and must match the Flyway {@code embedding_dim} placeholder the schema was built with.
 */
@ConfigurationProperties(prefix = "opsrag.embedding")
public record EmbeddingProperties(
        String modelId,
        int dimensions
) {
}
