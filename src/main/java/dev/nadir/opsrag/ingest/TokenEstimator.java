package dev.nadir.opsrag.ingest;

/**
 * Estimates how many tokens an embedding model will see in a piece of text.
 *
 * <p>This exists because the real tokenizer is not available in the JVM: nomic-embed-text
 * uses BERT WordPiece and Titan uses its own vocabulary, and neither ships a Java
 * implementation we depend on. So the count is estimated, and <em>the direction of the
 * error is the whole design</em>. Over-estimating costs a slightly smaller chunk.
 * Under-estimating means a chunk goes over the model's input limit, the provider
 * truncates it without raising anything, and the tail is never embedded — the failure
 * mode called out in CLAUDE.md.
 *
 * <p>The divisors were calibrated against the parsed corpus rather than guessed. Measured
 * over 698 documents, {@code chars/4} yields 1.62 tokens per word on prose and 2.56 on
 * code. Real BPE on English prose runs near 1.3 per word, so {@code chars/4} already
 * over-estimates prose by roughly 25% — comfortably safe. Code is different: indentation,
 * punctuation and identifiers fragment heavily, and real tokenizers run 2.5–4 tokens per
 * word on YAML and shell. At 2.56 the same divisor sits at the bottom of that range,
 * which means it can under-estimate exactly on the blocks that are already the largest.
 * Code therefore gets a smaller divisor, putting it near 3.4 tokens per word.
 *
 * <p>Replace this with a real tokenizer if one becomes cheap to add. Until then, day 4
 * should verify the assumption empirically rather than trusting it: embed a chunk, then
 * embed the same chunk with a distinctive sentence appended. Identical vectors mean the
 * tail was never read.
 */
final class TokenEstimator {

    /** Prose: over-estimates by ~25% against real BPE, which is the safe direction. */
    private static final double PROSE_CHARS_PER_TOKEN = 4.0;

    /** Code and tables: fragment far harder, so the same divisor would under-count. */
    private static final double CODE_CHARS_PER_TOKEN = 3.0;

    private TokenEstimator() {
    }

    static int estimate(Block block) {
        return estimate(block.text(), isDense(block));
    }

    static int estimate(String text, boolean dense) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double divisor = dense ? CODE_CHARS_PER_TOKEN : PROSE_CHARS_PER_TOKEN;
        return (int) Math.ceil(text.length() / divisor);
    }

    /** Whether this block tokenizes like code rather than like prose. */
    static boolean isDense(Block block) {
        return block.type() == BlockType.CODE || block.type() == BlockType.TABLE;
    }
}
