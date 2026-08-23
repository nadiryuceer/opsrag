package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HugoShortcodesTest {

    @Test
    @DisplayName("paired shortcodes lose their markers but keep their prose")
    void keepsPairedShortcodeBodies() {
        String markdown = """
                {{< note >}}
                When a pod is failing to start repeatedly, `CrashLoopBackOff` may appear.
                {{< /note >}}
                """;

        String stripped = HugoShortcodes.strip(markdown);

        // The regression this guards: deleting paired shortcodes wholesale would remove
        // CrashLoopBackOff, which is one of the exact-token queries the evaluation set
        // is built around. The corpus would still ingest and every query would still
        // return something, so nothing would look broken.
        assertThat(stripped).contains("CrashLoopBackOff");
        assertThat(stripped).doesNotContain("{{<").doesNotContain(">}}");
    }

    @Test
    @DisplayName("glossary_tooltip renders as its text attribute")
    void usesGlossaryText() {
        String markdown = "If a {{< glossary_tooltip term_id=\"node\" text=\"node\" >}} dies, Pods are deleted.";

        assertThat(HugoShortcodes.strip(markdown))
                .isEqualTo("If a node dies, Pods are deleted.");
    }

    @Test
    @DisplayName("glossary_tooltip without text falls back to a humanised term_id")
    void fallsBackToTermId() {
        String markdown = "Uses {{< glossary_tooltip term_id=\"api-eviction\" >}} semantics.";

        // Deleting the shortcode outright would leave "Uses  semantics." — broken input
        // to the embedder, with nothing raised anywhere.
        assertThat(HugoShortcodes.strip(markdown))
                .isEqualTo("Uses api eviction semantics.");
    }

    @Test
    @DisplayName("self-closing shortcodes with no prose are removed entirely")
    void dropsContentlessShortcodes() {
        String markdown = "Before\n\n{{< code_sample file=\"/controllers/job.yaml\" >}}\n\nAfter";

        String stripped = HugoShortcodes.strip(markdown);

        assertThat(stripped).contains("Before").contains("After");
        assertThat(stripped).doesNotContain("code_sample").doesNotContain("job.yaml");
    }

    @Test
    @DisplayName("HTML section markers are removed")
    void dropsHtmlComments() {
        assertThat(HugoShortcodes.strip("<!-- overview -->\n\nReal text."))
                .doesNotContain("overview")
                .contains("Real text.");
    }

    @Test
    @DisplayName("percent-delimited shortcodes are handled like angle-bracket ones")
    void handlesPercentDelimiters() {
        String markdown = "{{% note %}}\nKeep this sentence.\n{{% /note %}}";

        String stripped = HugoShortcodes.strip(markdown);

        assertThat(stripped).contains("Keep this sentence.");
        assertThat(stripped).doesNotContain("{{%");
    }
}
