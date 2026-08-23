package dev.nadir.opsrag.ingest;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Optional;

/**
 * Persistence for the {@code document} table.
 *
 * <p>Hand-written SQL via {@link JdbcClient} rather than an ORM or Spring AI's
 * {@code VectorStore}, because retrieval needs SQL those abstractions hide. Keeping the
 * ingest side on the same mechanism avoids two data-access idioms in one codebase.
 */
@Repository
public class DocumentRepository {

    private final JdbcClient jdbc;

    public DocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Insert or update a document, reporting whether its <em>content</em> changed.
     *
     * <p>Two separate questions are deliberately kept apart here.
     *
     * <p><b>Is the stored row correct?</b> Title and URL are derived by the parser, not
     * copied from the file, so they change when parsing logic changes even though the
     * source bytes do not. They are therefore refreshed unconditionally. Conflating this
     * with the content check has a nasty failure mode: fix a title bug, re-ingest, see
     * "0 written", and conclude it worked while every existing row keeps the old value.
     *
     * <p><b>Do the chunks and embeddings need rebuilding?</b> That is what
     * {@code content_hash} answers, and it is the expensive question — re-embedding the
     * corpus costs minutes locally and real money on Bedrock. A change of embedding model
     * also counts, because vectors from a different model are not comparable even when
     * the text is byte-identical; mixing them is silent corruption that returns plausible
     * garbage with no error raised anywhere.
     *
     * @return the document id, and whether its content or embedding model changed
     */
    public UpsertResult upsert(ParsedDocument document, String embeddingModel) {
        Optional<Existing> existing = jdbc.sql("""
                        SELECT id, content_hash, embedding_model
                        FROM document
                        WHERE source = :source AND path = :path
                        """)
                .param("source", document.source())
                .param("path", document.path())
                .query(Existing.class)
                .optional();

        if (existing.isPresent()) {
            Existing row = existing.get();
            boolean contentChanged = !row.contentHash().equals(document.contentHash())
                    || !row.embeddingModel().equals(embeddingModel);

            jdbc.sql("""
                            UPDATE document
                            SET title = :title,
                                url = :url,
                                content_hash = :contentHash,
                                embedding_model = :embeddingModel,
                                ingested_at = CASE WHEN :contentChanged THEN now() ELSE ingested_at END
                            WHERE id = :id
                            """)
                    .param("title", document.title())
                    .param("url", document.url())
                    .param("contentHash", document.contentHash())
                    .param("embeddingModel", embeddingModel)
                    .param("contentChanged", contentChanged)
                    .param("id", row.id())
                    .update();

            return new UpsertResult(row.id(), contentChanged);
        }

        Long id = jdbc.sql("""
                        INSERT INTO document (source, path, title, url, content_hash, embedding_model)
                        VALUES (:source, :path, :title, :url, :contentHash, :embeddingModel)
                        RETURNING id
                        """)
                .param("source", document.source())
                .param("path", document.path())
                .param("title", document.title())
                .param("url", document.url())
                .param("contentHash", document.contentHash())
                .param("embeddingModel", embeddingModel)
                .query(Long.class)
                .single();
        return new UpsertResult(id, true);
    }

    public int count() {
        return jdbc.sql("SELECT count(*) FROM document").query(Integer.class).single();
    }

    /** Removes documents no longer present in the corpus; chunks cascade. */
    public int deleteMissing(Collection<String> livePaths) {
        if (livePaths.isEmpty()) {
            return 0;
        }
        return jdbc.sql("DELETE FROM document WHERE path <> ALL (:paths)")
                .param("paths", livePaths.toArray(String[]::new))
                .update();
    }

    public record UpsertResult(long documentId, boolean changed) {
    }

    private record Existing(long id, String contentHash, String embeddingModel) {
    }
}
