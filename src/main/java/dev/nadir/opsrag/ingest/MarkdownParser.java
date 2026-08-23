package dev.nadir.opsrag.ingest;

import org.commonmark.ext.front.matter.YamlFrontMatterExtension;
import org.commonmark.ext.front.matter.YamlFrontMatterVisitor;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.BlockQuote;
import org.commonmark.node.BulletList;
import org.commonmark.node.FencedCodeBlock;
import org.commonmark.node.Heading;
import org.commonmark.node.IndentedCodeBlock;
import org.commonmark.node.Node;
import org.commonmark.node.OrderedList;
import org.commonmark.node.Paragraph;
import org.commonmark.parser.Parser;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * Turns raw Markdown into a {@link ParsedDocument}: metadata plus an ordered list of
 * structural blocks.
 *
 * <p>Prose is extracted by {@link TextExtractor} rather than kept as raw Markdown, so
 * link syntax collapses to its label and the embedder sees sentences rather than
 * punctuation. Inline code is unwrapped but its content is preserved verbatim, which is
 * what keeps literal tokens such as {@code CrashLoopBackOff} intact — exactly the tokens
 * dense retrieval handles worst and lexical retrieval has to catch.
 *
 * <p>Fenced code blocks keep their literal text, including the fence and info string,
 * because a YAML manifest stripped of its formatting is not answerable content.
 */
@Component
public class MarkdownParser {

    private final Parser parser;

    public MarkdownParser() {
        List<org.commonmark.Extension> extensions = List.of(
                YamlFrontMatterExtension.create(),
                TablesExtension.create());
        this.parser = Parser.builder().extensions(extensions).build();
    }

    public ParsedDocument parse(RawDocument raw) {
        String stripped = HugoShortcodes.strip(raw.content());
        Node root = parser.parse(stripped);

        YamlFrontMatterVisitor frontMatter = new YamlFrontMatterVisitor();
        root.accept(frontMatter);

        List<Block> blocks = new ArrayList<>();
        Deque<HeadingRef> headingStack = new ArrayDeque<>();

        for (Node node = root.getFirstChild(); node != null; node = node.getNext()) {
            collect(node, headingStack, blocks);
        }

        String title = raw.title() != null && !raw.title().isBlank()
                ? raw.title()
                : resolveTitle(frontMatter.getData(), blocks, raw.path());
        return new ParsedDocument(
                raw.source(), raw.path(), title, raw.url(), raw.contentHash(), blocks);
    }

    private void collect(Node node, Deque<HeadingRef> headingStack, List<Block> blocks) {
        if (node instanceof Heading heading) {
            String text = render(heading).trim();
            // Pop headings at or below this level: an H2 closes any open H2..H6.
            while (!headingStack.isEmpty() && headingStack.peekLast().level() >= heading.getLevel()) {
                headingStack.removeLast();
            }
            headingStack.addLast(new HeadingRef(heading.getLevel(), text));
            blocks.add(new Block(BlockType.HEADING, heading.getLevel(), pathOf(headingStack), text));
            return;
        }

        BlockType type = classify(node);
        if (type == null) {
            return;
        }

        String text = switch (node) {
            // Keep code verbatim, fence and all. getLiteral() excludes the fence, so it
            // is reconstructed to preserve the language hint alongside the body.
            case FencedCodeBlock fenced -> fence(fenced);
            case IndentedCodeBlock indented -> indented.getLiteral().stripTrailing();
            default -> render(node).trim();
        };

        if (!text.isBlank()) {
            blocks.add(new Block(type, 0, pathOf(headingStack), text));
        }
    }

    private static BlockType classify(Node node) {
        return switch (node) {
            case Paragraph ignored -> BlockType.PARAGRAPH;
            case FencedCodeBlock ignored -> BlockType.CODE;
            case IndentedCodeBlock ignored -> BlockType.CODE;
            case BulletList ignored -> BlockType.LIST;
            case OrderedList ignored -> BlockType.LIST;
            case BlockQuote ignored -> BlockType.QUOTE;
            case TableBlock ignored -> BlockType.TABLE;
            default -> null;
        };
    }

    private static String fence(FencedCodeBlock fenced) {
        String info = fenced.getInfo() == null ? "" : fenced.getInfo();
        return "```" + info + "\n" + fenced.getLiteral().stripTrailing() + "\n```";
    }

    private static String render(Node node) {
        return TextExtractor.extract(node);
    }

    private static List<String> pathOf(Deque<HeadingRef> stack) {
        return stack.stream().map(HeadingRef::text).toList();
    }

    /**
     * Frontmatter title first, then the first H1, then the filename. Kubernetes and
     * Istio both set frontmatter titles consistently, but section landing pages
     * occasionally do not, and a document with no title produces a citation the reader
     * cannot identify.
     */
    private static String resolveTitle(Map<String, List<String>> frontMatter,
                                       List<Block> blocks,
                                       String path) {
        List<String> values = frontMatter.get("title");
        if (values != null && !values.isEmpty() && !values.getFirst().isBlank()) {
            return values.getFirst().trim();
        }
        for (Block block : blocks) {
            if (block.type() == BlockType.HEADING && block.headingLevel() == 1) {
                return block.text();
            }
        }
        String file = path.substring(path.lastIndexOf('/') + 1);
        return file.endsWith(".md") ? file.substring(0, file.length() - 3) : file;
    }

    private record HeadingRef(int level, String text) {
    }
}
