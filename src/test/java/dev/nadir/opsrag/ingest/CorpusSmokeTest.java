package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parses the whole fetched corpus.
 *
 * <p>Unit tests confirm the parser handles the shapes it was written for. This one
 * confirms it handles the shapes that actually exist — 479 files of real, messy
 * documentation. It is skipped when the corpus is absent so that a clean checkout still
 * builds; run {@code scripts/fetch-corpus.sh} to enable it.
 */
@EnabledIf("corpusPresent")
class CorpusSmokeTest {

    private static final Path CORPUS = Path.of("corpus");

    private static List<ParsedDocument> parsed;

    @SuppressWarnings("unused")
    static boolean corpusPresent() {
        return Files.isDirectory(CORPUS);
    }

    @BeforeAll
    static void parseCorpus() {
        IngestProperties properties = new IngestProperties(CORPUS.toString(), 400, 50, 512);
        CorpusReader reader = new CorpusReader(properties);
        MarkdownParser parser = new MarkdownParser();
        parsed = reader.readAll().stream().map(parser::parse).toList();
    }

    @Test
    @DisplayName("every source contributes documents")
    void allSourcesPresent() {
        Map<String, Long> bySource = parsed.stream()
                .collect(Collectors.groupingBy(ParsedDocument::source, Collectors.counting()));

        assertThat(bySource).containsKeys("kubernetes", "istio", "postgres");
        assertThat(bySource.get("postgres")).isGreaterThan(200L);
    }

    @Test
    @DisplayName("no shortcode syntax survives into any block")
    void noShortcodesLeak() {
        List<String> offenders = parsed.stream()
                .flatMap(d -> d.blocks().stream()
                        .filter(b -> b.text().contains("{{<") || b.text().contains("{{%"))
                        .map(b -> d.path() + ": " + b.text().substring(0, Math.min(90, b.text().length()))))
                .limit(10)
                .toList();

        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("every document has a title and a resolvable URL")
    void metadataComplete() {
        assertThat(parsed).allSatisfy(d -> {
            assertThat(d.title()).isNotBlank();
            assertThat(d.url()).startsWith("https://");
            assertThat(d.url()).doesNotContain("/index/").doesNotContain("_index");
            assertThat(d.contentHash()).hasSize(64);
        });
    }

    @Test
    @DisplayName("the exact-token cases the evaluation depends on survive parsing")
    void adversarialTokensSurvive() {
        // If either of these is lost, the corpus still ingests and every query still
        // returns something. The retrieval comparison would simply measure nothing.
        assertThat(containingToken("CrashLoopBackOff"))
                .as("CrashLoopBackOff should appear in Kubernetes docs")
                .isNotEmpty();

        assertThat(parsed.stream()
                .filter(d -> d.path().equals("postgres/errcodes-appendix#23505"))
                .flatMap(d -> d.blocks().stream())
                .map(Block::text))
                .as("SQLSTATE 23505 should be its own document")
                .anySatisfy(text -> assertThat(text).contains("23505").contains("unique_violation"));
    }

    @Test
    @DisplayName("fenced code blocks are preserved and marked atomic")
    void codeBlocksPreserved() {
        List<Block> code = parsed.stream()
                .flatMap(d -> d.blocks().stream())
                .filter(b -> b.type() == BlockType.CODE)
                .toList();

        assertThat(code).hasSizeGreaterThan(1000);
        assertThat(code).allMatch(Block::isAtomic);
    }

    @Test
    @DisplayName("heading paths stay shallow enough to be useful context")
    void headingPathsAreReasonable() {
        // heading_path is prepended to chunk text before embedding. A runaway path would
        // crowd out the chunk's own content in the embedding window.
        assertThat(parsed.stream()
                .flatMap(d -> d.blocks().stream())
                .mapToInt(b -> b.headingPath().size())
                .max().orElse(0))
                .isLessThanOrEqualTo(6);
    }

    @Test
    @DisplayName("citation keys carry no Hugo repository layout")
    void citationKeysAreSiteShaped() {
        // The key is what eval/questions.jsonl is written against and what a citation
        // shows. 'content/en/docs/' is where the file sits in a Hugo repo, not what the
        // document is about, so it is stripped in CorpusReader#citationKey.
        assertThat(parsed).allSatisfy(d ->
                assertThat(d.path()).doesNotContain("content/en/"));

        assertThat(parsed.stream().map(ParsedDocument::path))
                .contains("kubernetes/concepts/workloads/pods/pod-lifecycle.md");
    }

    @Test
    @DisplayName("every expected_paths entry in the eval set names a real document")
    void evalExpectedPathsResolve() {
        // A mistyped or stale expected path scores zero however good retrieval is, and
        // the failure looks exactly like a broken retriever in the comparison table.
        // Catching it here keeps the harness measuring retrieval and nothing else.
        Path questions = Path.of("eval", "questions.jsonl");
        if (!Files.isRegularFile(questions)) {
            return;
        }

        Set<String> known = parsed.stream().map(ParsedDocument::path).collect(Collectors.toSet());
        JsonMapper json = JsonMapper.builder().build();
        List<String> unresolved = new ArrayList<>();

        try (Stream<String> lines = Files.lines(questions, StandardCharsets.UTF_8)) {
            for (String line : lines.filter(l -> !l.isBlank()).toList()) {
                JsonNode node = json.readTree(line);
                String id = node.get("id").stringValue();
                for (JsonNode expected : node.get("expected_paths")) {
                    if (!known.contains(expected.stringValue())) {
                        unresolved.add(id + " -> " + expected.stringValue());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading " + questions, e);
        }

        assertThat(unresolved)
                .as("expected_paths that match no ingested document")
                .isEmpty();
    }

    @Test
    @DisplayName("parsing reports its shape, for eyeballing")
    void reportShape() {
        long empty = parsed.stream().filter(ParsedDocument::isEmpty).count();
        long blocks = parsed.stream().mapToLong(d -> d.blocks().size()).sum();

        System.out.printf("documents=%d blocks=%d empty=%d%n", parsed.size(), blocks, empty);
        parsed.stream()
                .collect(Collectors.groupingBy(ParsedDocument::source, Collectors.counting()))
                .forEach((source, count) -> System.out.printf("  %-11s %d%n", source, count));

        assertThat(parsed).isNotEmpty();
    }

    private static List<ParsedDocument> containingToken(String token) {
        return parsed.stream()
                .filter(d -> d.blocks().stream().anyMatch(b -> b.text().contains(token)))
                .toList();
    }
}
