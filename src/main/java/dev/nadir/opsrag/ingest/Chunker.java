package dev.nadir.opsrag.ingest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a {@link ParsedDocument} into retrievable {@link Chunk}s.
 *
 * <p><b>The unit is the section, not the token window.</b> The corpus was measured before
 * this policy was chosen. Headings already cut 698 documents into 4,695 sections with a
 * median of 125 estimated tokens; only 11.5% exceed the 400-token target and 6.4% exceed
 * the 512-token cap. A sliding window over flat text would ignore all of that structure
 * and cut across it. So a section is a chunk by default, and the size parameters only
 * come into play for the minority of sections too large to stand alone.
 *
 * <p><b>Small sections are not packed together.</b> Since the median section is well
 * under target, packing adjacent sections up to 400 tokens would visibly reduce the chunk
 * count — and was rejected. A packed chunk spans two headings, so its breadcrumb is no
 * longer true of all of it, its citation points at a section it is only half about, and a
 * query matching one half retrieves the other half along with it. That is dilution, which
 * is the exact mechanism chunk size is being controlled to avoid. The price is more
 * vectors; vectors are cheap and precision is not.
 *
 * <p><b>There is no minimum chunk size.</b> This is deliberate and load-bearing. 260 of
 * the 262 PostgreSQL error-code documents are under 30 tokens — that slice <em>is</em>
 * the adversarial test case the project exists to measure. A rule as reasonable-sounding
 * as "drop chunks below 30 tokens" would delete it, and nothing would fail: ingest
 * succeeds, the eval runs, the table prints, and the {@code exact_token} column simply
 * shows hybrid retrieval doing no better than dense. The only content-based rule here is
 * that a heading with no body under it produces no chunk, which is about the absence of
 * text rather than the quantity of it, and so cannot reach those documents.
 *
 * <p><b>The cap is an invariant, not a warning.</b> No emitted chunk exceeds
 * {@code max-chunk-tokens}, checked on {@link Chunk#embeddingInput()} because that is
 * what the model actually reads. Embedders truncate over-long input silently, so the one
 * thing that must never happen is a chunk going out over the limit. Where that forces a
 * fenced code block to be split despite {@link Block#isAtomic()}, it is split and logged
 * — see {@link #splitOversized}.
 */
@Component
public class Chunker {

    private static final Logger log = LoggerFactory.getLogger(Chunker.class);

    private static final String BLOCK_SEPARATOR = "\n\n";

    private final IngestProperties properties;

    public Chunker(IngestProperties properties) {
        this.properties = properties;
    }

    public List<Chunk> chunk(ParsedDocument document) {
        List<Chunk> chunks = new ArrayList<>();
        for (Section section : sections(document)) {
            chunkSection(document, section, chunks);
        }
        verifyCap(document, chunks);
        return List.copyOf(chunks);
    }

    // ---------------------------------------------------------------- sectioning

    /**
     * Groups blocks into sections, one per heading.
     *
     * <p>The heading block itself is dropped from the body: its text is already the last
     * element of the breadcrumb, and repeating it inside the content would embed the same
     * words twice and put them into the {@code tsvector} as well.
     *
     * <p>Text appearing before the first heading becomes a section with an empty
     * breadcrumb. That is where the PostgreSQL error-code documents land, since they are
     * synthesised single-paragraph rows with no heading structure at all.
     */
    private static List<Section> sections(ParsedDocument document) {
        List<Section> sections = new ArrayList<>();
        List<Block> body = new ArrayList<>();
        String breadcrumb = "";

        for (Block block : document.blocks()) {
            if (block.type() == BlockType.HEADING) {
                if (!body.isEmpty()) {
                    sections.add(new Section(breadcrumb, List.copyOf(body)));
                }
                body.clear();
                breadcrumb = block.headingPathString();
                continue;
            }
            body.add(block);
        }
        if (!body.isEmpty()) {
            sections.add(new Section(breadcrumb, List.copyOf(body)));
        }
        return sections;
    }

    // ---------------------------------------------------------------- chunking

    private void chunkSection(ParsedDocument document, Section section, List<Chunk> out) {
        int overhead = overheadOf(section);
        int target = properties.targetChunkTokens() - overhead;
        int max = properties.maxChunkTokens() - overhead;

        if (max <= 0) {
            // A breadcrumb long enough to consume the entire budget means the heading
            // structure is pathological, not that the document is unusual. Fail rather
            // than emit chunks whose body has been squeezed to nothing.
            throw new IllegalStateException(
                    "Heading breadcrumb alone exceeds max-chunk-tokens in " + document.path()
                            + ": " + section.breadcrumb());
        }

        List<Block> pending = new ArrayList<>();
        int pendingTokens = 0;

        for (Block block : section.body()) {
            int blockTokens = TokenEstimator.estimate(block);

            if (blockTokens > max) {
                pendingTokens = flush(section, pending, pendingTokens, out, false);
                for (String piece : splitOversized(document, section, block, max)) {
                    out.add(newChunk(out.size(), section, piece,
                            overhead + TokenEstimator.estimate(piece, TokenEstimator.isDense(block))));
                }
                continue;
            }

            // Close the current chunk before it crosses the target, not after. Crossing
            // first and then closing is how a chunk ends up over the cap.
            if (!pending.isEmpty() && pendingTokens + blockTokens > target) {
                pendingTokens = flush(section, pending, pendingTokens, out, true);
            }

            // Anything still pending here is overlap seeded by that flush, and it may not
            // leave room for the block that triggered it: 50 tokens of overlap plus a
            // 480-token block clears the 400 target check but busts the 512 cap. The cap
            // outranks the overlap, so the overlap is dropped. Nothing is lost — those
            // blocks were just emitted in the chunk above.
            if (!pending.isEmpty() && pendingTokens + blockTokens > max) {
                pending.clear();
                pendingTokens = 0;
            }

            pending.add(block);
            pendingTokens += blockTokens;
        }

        flush(section, pending, pendingTokens, out, false);
    }

    /**
     * Emits the pending blocks as a chunk and resets the buffer.
     *
     * @param carryOverlap whether the next chunk continues the same section, in which
     *                     case it is seeded with overlap
     * @return the token count of whatever remains in {@code pending} afterwards
     */
    private int flush(Section section, List<Block> pending, int pendingTokens,
                      List<Chunk> out, boolean carryOverlap) {
        if (pending.isEmpty()) {
            return 0;
        }

        out.add(newChunk(out.size(), section, join(pending), overheadOf(section) + pendingTokens));

        List<Block> overlap = carryOverlap ? overlapFrom(pending) : List.of();
        pending.clear();
        pending.addAll(overlap);
        return overlap.stream().mapToInt(TokenEstimator::estimate).sum();
    }

    /**
     * The tail of the previous chunk, repeated at the head of the next one.
     *
     * <p>Overlap exists so an answer straddling a chunk boundary survives in at least one
     * chunk intact. It is taken in whole blocks rather than by slicing a token window,
     * because a chunk that starts mid-sentence embeds worse than one that starts cleanly,
     * and this only ever runs at a boundary the chunker itself chose — which is already a
     * paragraph boundary.
     *
     * <p>Atomic blocks are never carried. Repeating a whole YAML manifest to buy overlap
     * spends the entire budget on content that is, by construction, self-contained.
     */
    private List<Block> overlapFrom(List<Block> emitted) {
        List<Block> overlap = new ArrayList<>();
        int budget = properties.overlapTokens();

        for (int i = emitted.size() - 1; i >= 0; i--) {
            Block block = emitted.get(i);
            if (block.isAtomic()) {
                break;
            }
            int tokens = TokenEstimator.estimate(block);
            if (tokens > budget) {
                break;
            }
            budget -= tokens;
            overlap.addFirst(block);
        }
        return overlap;
    }

    /**
     * Last resort for a single block larger than the cap: split it into pieces that fit.
     *
     * <p>A block is the smallest unit the parser produces, so there is nothing structural
     * left to split on. Failing the ingest would make the containing pages unindexable;
     * emitting the block whole would hand the provider an over-length input, which is the
     * silent truncation this class exists to prevent — and the tail would be lost anyway,
     * without the log line. So it is split, and every split is logged with its document
     * and heading, because this is the one place chunking discards structure.
     *
     * <p>Line boundaries are the split points, which matters more than it looks.
     * {@link TextExtractor} renders list items one per line and table rows one per line,
     * and lists are what mostly lands here — a Kubernetes feature-gate list runs to 1,600
     * tokens in a single block. For those, splitting on lines is splitting between items
     * and rows, which loses nothing. It is only genuinely lossy for fenced code, where
     * the fragments are individually invalid. That is accepted because the citation still
     * points at the whole page, so a reader who retrieves a fragment is sent somewhere the
     * intact manifest exists.
     *
     * <p>This is also the one place {@link Block#isAtomic()} is overridden, for the few
     * code blocks and tables that cannot fit under any policy.
     */
    private List<String> splitOversized(ParsedDocument document, Section section,
                                        Block block, int max) {
        boolean dense = TokenEstimator.isDense(block);
        List<String> pieces = splitToFit(block.text(), max, dense);

        log.warn("Split oversized {} block into {} pieces ({} est. tokens > {} cap) in {} [{}]",
                block.type(), pieces.size(), TokenEstimator.estimate(block), max,
                document.path(), section.breadcrumb());
        return pieces;
    }

    /** Greedily fills pieces on line boundaries, falling back to words, then characters. */
    private static List<String> splitToFit(String text, int max, boolean dense) {
        List<String> pieces = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String line : text.split("\n", -1)) {
            for (String unit : fitUnits(line, max, dense)) {
                int candidate = TokenEstimator.estimate(
                        current.isEmpty() ? unit : current + "\n" + unit, dense);
                if (!current.isEmpty() && candidate > max) {
                    pieces.add(current.toString());
                    current.setLength(0);
                }
                if (!current.isEmpty()) {
                    current.append('\n');
                }
                current.append(unit);
            }
        }
        if (!current.isEmpty()) {
            pieces.add(current.toString());
        }
        return pieces;
    }

    /** Breaks a single over-long line down until each unit fits on its own. */
    private static List<String> fitUnits(String line, int max, boolean dense) {
        if (TokenEstimator.estimate(line, dense) <= max) {
            return List.of(line);
        }

        List<String> units = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String word : line.split(" ", -1)) {
            if (!current.isEmpty()
                    && TokenEstimator.estimate(current + " " + word, dense) > max) {
                units.add(current.toString());
                current.setLength(0);
            }
            if (!current.isEmpty()) {
                current.append(' ');
            }
            current.append(word);
            // A single unbroken run — a base64 blob or a long URL — beats word splitting.
            while (TokenEstimator.estimate(current.toString(), dense) > max) {
                int keep = Math.max(1, current.length() / 2);
                units.add(current.substring(0, keep));
                current.delete(0, keep);
            }
        }
        if (!current.isEmpty()) {
            units.add(current.toString());
        }
        return units;
    }

    // ---------------------------------------------------------------- helpers

    private static Chunk newChunk(int ordinal, Section section, String content, int tokens) {
        return new Chunk(ordinal, section.breadcrumb(), content, tokens);
    }

    /**
     * Tokens the breadcrumb costs. It is charged against the budget because it is part of
     * {@link Chunk#embeddingInput()} — budgeting only the body would let a chunk pass the
     * cap here and exceed it at the provider.
     */
    private static int overheadOf(Section section) {
        return section.breadcrumb().isEmpty()
                ? 0
                : TokenEstimator.estimate(section.breadcrumb() + Chunk.SEPARATOR, false);
    }

    private static String join(List<Block> blocks) {
        return String.join(BLOCK_SEPARATOR, blocks.stream().map(Block::text).toList());
    }

    /**
     * The invariant the rest of the pipeline relies on: nothing leaves here over the cap.
     *
     * <p>It is checked once at the end rather than assumed from the packing arithmetic,
     * because the packing arithmetic is exactly where an off-by-one would live, and its
     * consequence is not a wrong number but an embedding whose tail is missing with
     * nothing logged anywhere.
     */
    private void verifyCap(ParsedDocument document, List<Chunk> chunks) {
        for (Chunk chunk : chunks) {
            if (chunk.tokenCount() > properties.maxChunkTokens()) {
                throw new IllegalStateException(
                        "Chunk %d of %s is %d est. tokens, over the %d cap. Embedders truncate silently, so this must not be shipped to the provider."
                                .formatted(chunk.ordinal(), document.path(), chunk.tokenCount(),
                                        properties.maxChunkTokens()));
            }
            if (chunk.content().isBlank()) {
                throw new IllegalStateException(
                        "Chunk %d of %s has no content".formatted(chunk.ordinal(), document.path()));
            }
        }
    }

    /** Blocks sharing one heading breadcrumb, in source order. */
    private record Section(String breadcrumb, List<Block> body) {
    }
}
