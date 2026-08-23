package dev.nadir.opsrag.ingest;

import java.util.List;

/**
 * One structural unit of a parsed document, in source order.
 *
 * <p>The parser deliberately stops here rather than producing chunks. Chunking needs
 * to know three things that are cheap to record while walking the AST and expensive
 * to recover from flat text: where headings fall, which regions are code and must
 * never be split, and what the heading breadcrumb is at any point. A block list
 * carries all three and leaves the chunking policy itself open.
 *
 * @param type          what kind of block this is
 * @param headingLevel  1-6 for {@link BlockType#HEADING}, 0 otherwise
 * @param headingPath   breadcrumb of enclosing headings, outermost first. For a
 *                      heading block this is the path <em>including</em> itself, so a
 *                      chunk starting at that heading carries its own title.
 * @param text          the block's text content, already stripped of shortcodes
 */
public record Block(
        BlockType type,
        int headingLevel,
        List<String> headingPath,
        String text
) {

    public Block {
        headingPath = List.copyOf(headingPath);
    }

    /**
     * Whether this block must be kept intact by the chunker. Splitting a fenced code
     * block yields two fragments that are each invalid and neither of which answers a
     * question, so code is atomic regardless of length.
     */
    public boolean isAtomic() {
        return type == BlockType.CODE || type == BlockType.TABLE;
    }

    /** The breadcrumb rendered for storage in {@code chunk.heading_path}. */
    public String headingPathString() {
        return String.join(" > ", headingPath);
    }
}
