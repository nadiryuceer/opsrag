package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Chunks the whole fetched corpus at production parameters.
 *
 * <p>{@link ChunkerTest} proves the policy on fixtures built to exercise it. This proves
 * it survives 698 documents of real documentation, and reports the resulting size
 * distribution — which is the input to the day 8 tuning pass and the day 9 breakage day,
 * so it is worth having printed rather than re-derived by hand.
 */
@EnabledIf("corpusPresent")
class CorpusChunkingTest {

    private static final Path CORPUS = Path.of("corpus");
    private static final IngestProperties PROPERTIES =
            new IngestProperties(CORPUS.toString(), 400, 50, 512);

    private static Map<ParsedDocument, List<Chunk>> chunked;

    @SuppressWarnings("unused")
    static boolean corpusPresent() {
        return Files.isDirectory(CORPUS);
    }

    @BeforeAll
    static void chunkCorpus() {
        MarkdownParser parser = new MarkdownParser();
        Chunker chunker = new Chunker(PROPERTIES);
        chunked = new CorpusReader(PROPERTIES).readAll().stream()
                .map(parser::parse)
                .filter(d -> !d.isEmpty())
                .collect(Collectors.toMap(d -> d, chunker::chunk, (a, b) -> a, LinkedHashMap::new));
    }

    private static List<Chunk> allChunks() {
        return chunked.values().stream().flatMap(List::stream).toList();
    }

    @Test
    @DisplayName("no chunk in the corpus exceeds the embedding cap")
    void capHoldsEverywhere() {
        // The invariant the whole class exists to guarantee. A breach here does not throw
        // at ingest time — it produces an embedding missing its tail, with no error.
        assertThat(allChunks())
                .allSatisfy(c -> assertThat(c.tokenCount())
                        .isLessThanOrEqualTo(PROPERTIES.maxChunkTokens()));
    }

    @Test
    @DisplayName("every document that parsed produces at least one chunk")
    void noDocumentIsSilentlyDropped() {
        List<String> empty = chunked.entrySet().stream()
                .filter(e -> e.getValue().isEmpty())
                .map(e -> e.getKey().path())
                .toList();

        assertThat(empty)
                .as("documents that parsed to blocks but chunked to nothing")
                .isEmpty();
    }

    @Test
    @DisplayName("the PostgreSQL error codes survive chunking intact")
    void adversarialSliceSurvives() {
        // 260 of these are under 30 tokens. If a size rule ever eats them, this fails
        // here rather than showing up as an unremarkable eval table on day 7.
        Map<ParsedDocument, List<Chunk>> pg = chunked.entrySet().stream()
                .filter(e -> e.getKey().source().equals("postgres"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        assertThat(pg).hasSizeGreaterThan(200);
        assertThat(pg.values()).allSatisfy(chunks -> assertThat(chunks).hasSize(1));

        assertThat(chunked.entrySet().stream()
                .filter(e -> e.getKey().path().equals("postgres/errcodes-appendix#23505"))
                .flatMap(e -> e.getValue().stream())
                .map(Chunk::content))
                .anySatisfy(text -> assertThat(text).contains("23505").contains("unique_violation"));
    }

    @Test
    @DisplayName("ordinals are unique within every document")
    void ordinalsAreUniquePerDocument() {
        // chunk has UNIQUE (document_id, ordinal). A duplicate becomes an insert failure
        // partway through ingest, leaving the index half-built.
        assertThat(chunked).allSatisfy((document, chunks) ->
                assertThat(chunks.stream().map(Chunk::ordinal).distinct().count())
                        .as(document.path())
                        .isEqualTo(chunks.size()));
    }

    @Test
    @DisplayName("chunk size distribution, for day 8 tuning")
    void reportShape() {
        List<Integer> sizes = allChunks().stream().map(Chunk::tokenCount).sorted().toList();
        long overTarget = sizes.stream().filter(s -> s > PROPERTIES.targetChunkTokens()).count();

        System.out.printf("%nchunks=%d from %d documents (%.1f per document)%n",
                sizes.size(), chunked.size(), (double) sizes.size() / chunked.size());
        System.out.printf("  tokens p10=%d p50=%d p90=%d p99=%d max=%d mean=%.0f%n",
                percentile(sizes, 10), percentile(sizes, 50), percentile(sizes, 90),
                percentile(sizes, 99), sizes.getLast(),
                sizes.stream().mapToInt(i -> i).average().orElse(0));
        System.out.printf("  over target %d: %d (%.1f%%), cap is %d%n",
                PROPERTIES.targetChunkTokens(), overTarget,
                100.0 * overTarget / sizes.size(), PROPERTIES.maxChunkTokens());
        chunked.keySet().stream()
                .collect(Collectors.groupingBy(ParsedDocument::source,
                        Collectors.summingInt(d -> chunked.get(d).size())))
                .forEach((source, count) -> System.out.printf("  %-11s %d chunks%n", source, count));

        assertThat(sizes).isNotEmpty();
    }

    private static int percentile(List<Integer> sorted, int p) {
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.round(p / 100.0 * (sorted.size() - 1))));
    }
}
