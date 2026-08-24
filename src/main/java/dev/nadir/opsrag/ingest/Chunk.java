package dev.nadir.opsrag.ingest;

/**
 * One retrievable unit: what gets embedded, indexed, ranked and cited.
 *
 * <p>{@code content} is document text only. The heading breadcrumb is kept separate and
 * joined on at embedding time by {@link #embeddingInput()} rather than being baked into
 * {@code content}, which is a deliberate choice with a lexical-retrieval consequence.
 * {@code chunk.tsv} is generated from {@code content}, and PostgreSQL's
 * {@code ts_rank_cd} has no corpus-wide IDF — it cannot discount a term for being
 * everywhere. Folding breadcrumbs into {@code content} would put "Pods" into the
 * {@code tsvector} of every chunk beneath that heading, so a query mentioning pods would
 * match thousands of chunks at comparable rank. That degrades precisely the retriever
 * whose job is to nail rare literal tokens.
 *
 * <p>The cost of the split is that stored text is not the embedded text, so
 * {@code tokenCount} is measured over {@link #embeddingInput()}, not over
 * {@code content}. Anything comparing a chunk against the model's input limit must use
 * the same, or the cap it enforces is not the cap that matters.
 *
 * @param ordinal      position within the document, 0-based and gap-free
 * @param headingPath  breadcrumb such as {@code Concepts > Workloads > Pods}, possibly
 *                     empty for text appearing before the first heading
 * @param content      the chunk's own text
 * @param tokenCount   estimated tokens of {@link #embeddingInput()}
 */
public record Chunk(
        int ordinal,
        String headingPath,
        String content,
        int tokenCount
) {

    /** Separates the breadcrumb from the body in the embedded text. */
    static final String SEPARATOR = "\n\n";

    /**
     * The exact text handed to the embedding model.
     *
     * <p>The breadcrumb is prepended because a 50-token chunk read in isolation is often
     * unanchored — "Set this to false to disable it" embeds nowhere near a question about
     * sidecar injection unless something says which page it came from.
     */
    public String embeddingInput() {
        return headingPath.isEmpty() ? content : headingPath + SEPARATOR + content;
    }
}
