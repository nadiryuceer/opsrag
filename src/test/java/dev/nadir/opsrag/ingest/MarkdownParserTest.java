package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownParserTest {

    private MarkdownParser parser;

    @BeforeEach
    void setUp() {
        parser = new MarkdownParser();
    }

    private ParsedDocument parse(String markdown) {
        return parser.parse(new RawDocument(
                "kubernetes",
                "kubernetes/content/en/docs/concepts/example.md",
                "https://kubernetes.io/docs/concepts/example/",
                "hash",
                markdown));
    }

    @Test
    @DisplayName("frontmatter title wins over the first heading")
    void titleFromFrontMatter() {
        ParsedDocument doc = parse("""
                ---
                title: Pod Lifecycle
                content_type: concept
                ---

                # Something Else

                Body text.
                """);

        assertThat(doc.title()).isEqualTo("Pod Lifecycle");
    }

    @Test
    @DisplayName("title falls back to the filename when nothing else is available")
    void titleFallsBackToFilename() {
        assertThat(parse("Just a paragraph with no heading.").title()).isEqualTo("example");
    }

    @Test
    @DisplayName("heading path tracks nesting and pops correctly at the same level")
    void headingPath() {
        ParsedDocument doc = parse("""
                # Concepts

                ## Workloads

                ### Pods

                Pod text.

                ## Services

                Service text.
                """);

        Block podText = blockWithText(doc, "Pod text.");
        assertThat(podText.headingPath()).containsExactly("Concepts", "Workloads", "Pods");

        // The H2 "Services" must close both "Workloads" and its child "Pods". Failing to
        // pop would file Service text under Pods, and heading_path is prepended to chunk
        // text before embedding, so the error would silently poison retrieval.
        Block serviceText = blockWithText(doc, "Service text.");
        assertThat(serviceText.headingPath()).containsExactly("Concepts", "Services");
    }

    @Test
    @DisplayName("a heading's own path includes itself")
    void headingIncludesItself() {
        ParsedDocument doc = parse("# Concepts\n\n## Workloads\n\nText.\n");

        Block workloads = doc.blocks().stream()
                .filter(b -> b.type() == BlockType.HEADING && b.text().equals("Workloads"))
                .findFirst().orElseThrow();

        assertThat(workloads.headingPath()).containsExactly("Concepts", "Workloads");
    }

    @Test
    @DisplayName("fenced code keeps its fence, language hint and exact body")
    void codeBlockPreserved() {
        ParsedDocument doc = parse("""
                # Example

                ```yaml
                apiVersion: v1
                kind: Pod
                ```
                """);

        Block code = doc.blocks().stream()
                .filter(b -> b.type() == BlockType.CODE)
                .findFirst().orElseThrow();

        assertThat(code.text()).isEqualTo("```yaml\napiVersion: v1\nkind: Pod\n```");
        assertThat(code.isAtomic()).isTrue();
    }

    @Test
    @DisplayName("inline code content survives into block text")
    void inlineCodeSurvives() {
        // Literal tokens are precisely what dense retrieval handles worst, so losing
        // them in parsing would remove the failure the project exists to measure.
        ParsedDocument doc = parse("The Pod shows `CrashLoopBackOff` in its status.");

        assertThat(blockWithText(doc, "CrashLoopBackOff").text())
                .isEqualTo("The Pod shows CrashLoopBackOff in its status.");
    }

    @Test
    @DisplayName("link syntax collapses to its label")
    void linksBecomeLabels() {
        ParsedDocument doc = parse("Moving through the [phase](#pod-phase) sequence.");

        assertThat(doc.blocks().getFirst().text())
                .isEqualTo("Moving through the phase sequence.")
                .doesNotContain("#pod-phase");
    }

    @Test
    @DisplayName("tables are parsed as atomic blocks")
    void tablesAreAtomic() {
        ParsedDocument doc = parse("""
                | Phase | Meaning |
                |---|---|
                | Pending | Accepted but not running |
                """);

        Block table = doc.blocks().stream()
                .filter(b -> b.type() == BlockType.TABLE)
                .findFirst().orElseThrow();

        assertThat(table.isAtomic()).isTrue();
        assertThat(table.text()).contains("Pending");
    }

    @Test
    @DisplayName("a frontmatter-only page parses to no content")
    void frontMatterOnlyPageIsEmpty() {
        ParsedDocument doc = parse("---\ntitle: Workloads\n---\n");

        assertThat(doc.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("heading breadcrumb renders for chunk.heading_path")
    void breadcrumbRendering() {
        ParsedDocument doc = parse("# Concepts\n\n## Workloads\n\nText.\n");

        assertThat(blockWithText(doc, "Text.").headingPathString())
                .isEqualTo("Concepts > Workloads");
    }

    private static Block blockWithText(ParsedDocument doc, String needle) {
        List<Block> blocks = doc.blocks();
        return blocks.stream()
                .filter(b -> b.text().contains(needle))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no block containing: " + needle));
    }
}
