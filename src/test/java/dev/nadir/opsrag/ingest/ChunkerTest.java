package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChunkerTest {

    private static final MarkdownParser PARSER = new MarkdownParser();

    /** Production sizing, for behaviour that should hold at the real parameters. */
    private static Chunker production() {
        return new Chunker(new IngestProperties("corpus", 400, 50, 512));
    }

    /**
     * Miniature sizing, so a fixture that triggers splitting fits in a test. The policy
     * under test is the packing and overlap logic, which is scale-free; using the real
     * 400/512 would mean pasting a page of lorem ipsum to exercise one branch.
     */
    private static Chunker small() {
        return new Chunker(new IngestProperties("corpus", 40, 20, 60));
    }

    private static ParsedDocument parse(String markdown) {
        return PARSER.parse(new RawDocument(
                "kubernetes",
                "kubernetes/concepts/example.md",
                "https://kubernetes.io/docs/concepts/example/",
                "hash",
                markdown));
    }

    /** 60 characters, which the estimator scores as 15 prose tokens. */
    private static String paragraph(String word) {
        return (word + " ").repeat(60 / (word.length() + 1)).strip();
    }

    @Test
    @DisplayName("a section under target becomes exactly one chunk")
    void sectionBecomesOneChunk() {
        List<Chunk> chunks = production().chunk(parse("""
                # Pods
                ## Pod lifecycle
                A Pod's status field is a PodStatus object.
                """));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().headingPath()).isEqualTo("Pods > Pod lifecycle");
        assertThat(chunks.getFirst().content()).isEqualTo("A Pod's status field is a PodStatus object.");
    }

    @Test
    @DisplayName("heading text lives in the breadcrumb, not in the content")
    void headingIsNotDuplicatedIntoContent() {
        // The breadcrumb is prepended at embedding time. Leaving the heading in the body
        // too would embed those words twice and, worse, put them into chunk.tsv, where
        // ts_rank_cd has no IDF to discount them with.
        Chunk chunk = production().chunk(parse("""
                ## Configuring the kubelet
                Set the flag to true.
                """)).getFirst();

        assertThat(chunk.content()).doesNotContain("Configuring the kubelet");
        assertThat(chunk.headingPath()).isEqualTo("Configuring the kubelet");
        assertThat(chunk.embeddingInput()).isEqualTo("Configuring the kubelet\n\nSet the flag to true.");
    }

    @Test
    @DisplayName("a heading with no body under it produces no chunk")
    void headingOnlySectionIsDropped() {
        List<Chunk> chunks = production().chunk(parse("""
                # Overview
                ## Details
                Actual prose lives here.
                """));

        // 'Overview' has no body of its own — only a child heading. A chunk containing
        // nothing but a title is retrievable noise with no answer behind it.
        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().headingPath()).isEqualTo("Overview > Details");
    }

    @Test
    @DisplayName("a 20-token document with no headings still produces a chunk")
    void tinyDocumentSurvives() {
        // This is the shape of all 262 PostgreSQL error-code documents. Any minimum-size
        // rule would delete the corpus's entire exact-token test case, and every downstream
        // stage would keep reporting success.
        List<Chunk> chunks = production().chunk(PARSER.parse(new RawDocument(
                "postgres",
                "postgres/errcodes-appendix#23505",
                "https://www.postgresql.org/docs/current/errcodes-appendix.html#23505",
                "hash",
                "23505 unique_violation — SQLSTATE 23505",
                "SQLSTATE 23505 — unique_violation")));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().headingPath()).isEmpty();
        assertThat(chunks.getFirst().content()).contains("23505").contains("unique_violation");
        assertThat(chunks.getFirst().embeddingInput()).isEqualTo(chunks.getFirst().content());
    }

    @Test
    @DisplayName("an oversized section splits on block boundaries")
    void oversizedSectionSplitsOnBlocks() {
        List<Chunk> chunks = small().chunk(parse("""
                ## Section
                %s

                %s

                %s
                """.formatted(paragraph("Alpha"), paragraph("Bravo"), paragraph("Delta"))));

        assertThat(chunks).hasSize(2);
        assertThat(chunks).allSatisfy(c -> assertThat(c.tokenCount()).isLessThanOrEqualTo(60));
        // Split points are paragraph boundaries, so no chunk begins mid-sentence.
        assertThat(chunks).allSatisfy(c ->
                assertThat(c.content()).matches("(?s)^(Alpha|Bravo|Delta).*"));
    }

    @Test
    @DisplayName("overlap repeats the trailing paragraph into the next chunk")
    void overlapCarriesWholeBlocks() {
        List<Chunk> chunks = small().chunk(parse("""
                ## Section
                %s

                %s

                %s
                """.formatted(paragraph("Alpha"), paragraph("Bravo"), paragraph("Delta"))));

        assertThat(chunks.get(0).content()).contains("Alpha").contains("Bravo");
        assertThat(chunks.get(1).content()).contains("Bravo").contains("Delta");
    }

    @Test
    @DisplayName("overlap never crosses a heading boundary")
    void overlapStopsAtSectionBoundary() {
        List<Chunk> chunks = small().chunk(parse("""
                ## First
                %s

                ## Second
                %s
                """.formatted(paragraph("Alpha"), paragraph("Bravo"))));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(1).content()).doesNotContain("Alpha");
    }

    @Test
    @DisplayName("a code block that fits is never split")
    void codeBlockStaysWhole() {
        Chunk chunk = production().chunk(parse("""
                ## Example
                ```yaml
                apiVersion: v1
                kind: Pod
                metadata:
                  name: nginx
                ```
                """)).getFirst();

        assertThat(chunk.content())
                .startsWith("```yaml")
                .endsWith("```")
                .contains("kind: Pod");
    }

    @Test
    @DisplayName("a code block larger than the cap is split rather than shipped over-length")
    void oversizedCodeBlockIsSplit() {
        String body = "  - name: value-%d\n".repeat(1).formatted(0).repeat(40);
        List<Chunk> chunks = small().chunk(parse("""
                ## Example
                ```yaml
                %s```
                """.formatted(body)));

        // Splitting a manifest is a real loss and the last resort. Emitting it whole is
        // worse: the provider truncates without complaining and the tail is lost anyway,
        // with no log line saying so.
        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks).allSatisfy(c -> assertThat(c.tokenCount()).isLessThanOrEqualTo(60));
        assertThat(chunks.stream().map(Chunk::content).reduce("", String::concat))
                .contains("value-0");
    }

    @Test
    @DisplayName("ordinals are 0-based and gap-free across the whole document")
    void ordinalsAreSequential() {
        List<Chunk> chunks = small().chunk(parse("""
                ## First
                %s

                %s

                ## Second
                %s
                """.formatted(paragraph("Alpha"), paragraph("Bravo"), paragraph("Delta"))));

        // chunk has UNIQUE (document_id, ordinal); a gap or repeat fails the insert.
        assertThat(chunks.stream().map(Chunk::ordinal))
                .containsExactlyElementsOf(java.util.stream.IntStream.range(0, chunks.size())
                        .boxed().toList());
    }

    @Test
    @DisplayName("token count is measured over the embedded text, breadcrumb included")
    void tokenCountCoversTheBreadcrumb() {
        Chunk chunk = production().chunk(parse("""
                # Concepts
                ## Workloads
                ### Pods
                Short body.
                """)).getFirst();

        // Budgeting the body alone would let a chunk pass the cap here and blow it at the
        // provider, which is the silent-truncation path.
        assertThat(chunk.headingPath()).isEqualTo("Concepts > Workloads > Pods");
        assertThat(chunk.tokenCount())
                .isGreaterThanOrEqualTo(chunk.embeddingInput().length() / 4);
    }

    @Test
    @DisplayName("a breadcrumb that consumes the whole budget fails loudly")
    void pathologicalBreadcrumbFails() {
        Chunker tiny = new Chunker(new IngestProperties("corpus", 8, 2, 10));

        assertThatThrownBy(() -> tiny.chunk(parse("""
                # A heading long enough to exhaust the entire token budget on its own
                Body text.
                """)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-chunk-tokens");
    }
}
