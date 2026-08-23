package dev.nadir.opsrag.ingest;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binds {@code opsrag.ingest.*}. Values live in application.yml so that chunk sizing can
 * be changed and re-measured against the eval harness without recompiling.
 *
 * @param corpusDir          root of the fetched corpus
 * @param targetChunkTokens  chunk size the chunker aims for
 * @param overlapTokens      overlap between adjacent chunks within a section
 * @param maxChunkTokens     hard ceiling enforced before the embedding call. Embedders
 *                           truncate over-long input silently, so exceeding this must
 *                           fail loudly rather than lose the tail of a chunk.
 */
@ConfigurationProperties(prefix = "opsrag.ingest")
public record IngestProperties(
        String corpusDir,
        int targetChunkTokens,
        int overlapTokens,
        int maxChunkTokens
) {
}
