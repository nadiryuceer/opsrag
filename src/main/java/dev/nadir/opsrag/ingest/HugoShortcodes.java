package dev.nadir.opsrag.ingest;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes Hugo shortcodes from Markdown before it reaches the CommonMark parser.
 *
 * <p>Shortcodes are not Markdown; the parser sees them as literal text and would embed
 * {@code {{< glossary_tooltip term_id="node" >}}} verbatim. They cannot simply be
 * deleted either, because they fall into three groups that need different treatment:
 *
 * <ol>
 *   <li><b>Paired shortcodes</b> ({@code note}, {@code caution}, {@code warning}, ...)
 *       wrap prose. Only the markers are removed; the content between them stays. This
 *       distinction is not cosmetic — {@code CrashLoopBackOff} appears inside a
 *       {@code note} in the Pod lifecycle page, and that literal token is one of the
 *       queries the retrieval evaluation is built around. Dropping paired bodies would
 *       silently delete the evidence the project exists to measure.</li>
 *   <li><b>Self-closing shortcodes carrying visible text</b> — chiefly
 *       {@code glossary_tooltip}, which renders as its {@code text=} attribute. Deleting
 *       it outright turns "If a node dies" into "If a  dies": grammatically broken input
 *       to the embedder, with no error anywhere. 638 of 699 occurrences carry
 *       {@code text=}; the remaining 61 fall back to a humanised {@code term_id}.</li>
 *   <li><b>Self-closing shortcodes carrying no prose</b> ({@code code_sample},
 *       {@code feature}, {@code param}, ...) are removed entirely. {@code code_sample}
 *       in particular references a file outside the sparse checkout, so there is nothing
 *       to inline even in principle.</li>
 * </ol>
 */
public final class HugoShortcodes {

    /**
     * Shortcodes whose body is prose to keep. Anything paired but absent from this set
     * is still unwrapped rather than dropped — keeping text is the safe default, since
     * the failure mode of over-keeping is noise, and of over-dropping is silent loss.
     */
    private static final Set<String> KNOWN_PAIRED = Set.of(
            "note", "caution", "warning", "tip", "text", "tab", "tabs",
            "blockquote", "quote", "details", "comment"
    );

    /** Opening or closing marker of a paired shortcode: {@code {{< note >}}}. */
    private static final Pattern PAIRED_MARKER = Pattern.compile(
            "\\{\\{[<%]\\s*/?\\s*(" + String.join("|", KNOWN_PAIRED) + ")\\b[^}]*?[>%]\\}\\}",
            Pattern.CASE_INSENSITIVE);

    /** {@code glossary_tooltip}, whose visible rendering is its text= or term_id=. */
    private static final Pattern GLOSSARY = Pattern.compile(
            "\\{\\{[<%]\\s*glossary_tooltip\\b([^}]*?)[>%]\\}\\}",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TEXT_ATTR = Pattern.compile("text\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern TERM_ID_ATTR = Pattern.compile("term_id\\s*=\\s*\"([^\"]*)\"");

    /** Any remaining shortcode, paired or not, after the cases above are handled. */
    private static final Pattern ANY_SHORTCODE = Pattern.compile("\\{\\{[<%].*?[>%]\\}\\}", Pattern.DOTALL);

    /** Hugo/Kubernetes section markers such as {@code <!-- overview -->}. */
    private static final Pattern HTML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);

    private HugoShortcodes() {
    }

    public static String strip(String markdown) {
        String s = markdown;
        s = replaceGlossaryTooltips(s);
        s = PAIRED_MARKER.matcher(s).replaceAll("");
        s = ANY_SHORTCODE.matcher(s).replaceAll("");
        s = HTML_COMMENT.matcher(s).replaceAll("");
        return collapseBlankRuns(s);
    }

    private static String replaceGlossaryTooltips(String s) {
        Matcher m = GLOSSARY.matcher(s);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String attrs = m.group(1);
            m.appendReplacement(out, Matcher.quoteReplacement(visibleText(attrs)));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String visibleText(String attrs) {
        Matcher text = TEXT_ATTR.matcher(attrs);
        if (text.find()) {
            return text.group(1);
        }
        Matcher term = TERM_ID_ATTR.matcher(attrs);
        if (term.find()) {
            // "api-eviction" -> "api eviction". Crude, but it keeps the sentence intact
            // and preserves the term's tokens for lexical retrieval.
            return term.group(1).replace('-', ' ');
        }
        return "";
    }

    /**
     * Removing block-level shortcodes leaves runs of blank lines behind. Left alone they
     * are harmless to CommonMark but make parsed output hard to eyeball in tests.
     */
    private static String collapseBlankRuns(String s) {
        return s.replaceAll("(?m)^[ \t]+$", "").replaceAll("\n{3,}", "\n\n");
    }
}
