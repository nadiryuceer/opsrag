package dev.nadir.opsrag.ingest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Ingestion entry point, run as a CLI command rather than an endpoint:
 *
 * <pre>./gradlew bootRun --args='ingest'</pre>
 *
 * <p>Re-ingesting during tuning should not require the web application to be serving,
 * and on deployment this runs as a one-off task rather than on startup — startup
 * ingestion makes deploys slow and non-idempotent.
 *
 * <p>Day 2 scope stops at loading {@code document} rows. Chunking and embedding attach
 * here once {@code Chunker} exists.
 */
@Component
public class IngestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IngestRunner.class);
    private static final String COMMAND = "ingest";

    private final CorpusReader corpusReader;
    private final MarkdownParser parser;
    private final DocumentRepository documents;
    private final EmbeddingProperties embedding;
    private final ConfigurableApplicationContext context;

    public IngestRunner(CorpusReader corpusReader,
                        MarkdownParser parser,
                        DocumentRepository documents,
                        EmbeddingProperties embedding,
                        ConfigurableApplicationContext context) {
        this.corpusReader = corpusReader;
        this.parser = parser;
        this.documents = documents;
        this.embedding = embedding;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!args.getNonOptionArgs().contains(COMMAND)) {
            return;
        }

        long start = System.currentTimeMillis();
        List<RawDocument> raw = corpusReader.readAll();

        int inserted = 0;
        int unchanged = 0;
        int skippedEmpty = 0;
        List<String> livePaths = new ArrayList<>(raw.size());

        for (RawDocument rawDocument : raw) {
            ParsedDocument parsed = parser.parse(rawDocument);
            if (parsed.isEmpty()) {
                // Section landing pages are frequently frontmatter and nothing else.
                // Indexing them adds titles with no answerable content behind them.
                skippedEmpty++;
                continue;
            }
            livePaths.add(parsed.path());
            DocumentRepository.UpsertResult result = documents.upsert(parsed, embedding.modelId());
            if (result.changed()) {
                inserted++;
            } else {
                unchanged++;
            }
        }

        int removed = documents.deleteMissing(livePaths);
        long elapsed = System.currentTimeMillis() - start;

        log.info("Ingest complete in {} ms: {} written, {} unchanged, {} empty skipped, {} removed, {} total",
                elapsed, inserted, unchanged, skippedEmpty, removed, documents.count());

        // Ingest is a command, not a mode of the server. Falling through would leave an
        // HTTP listener running after a one-off task, which on ECS means the task never
        // reaches a terminal state.
        System.exit(SpringApplication.exit(context, () -> 0));
    }
}
