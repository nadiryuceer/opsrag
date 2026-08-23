package dev.nadir.opsrag.ingest;

import java.util.List;

/**
 * A source document after parsing, before chunking.
 *
 * @param source       {@code kubernetes} | {@code istio} | {@code postgres}
 * @param path         repo-relative path, the stable citation key and half of the
 *                     {@code (source, path)} uniqueness constraint on {@code document}
 * @param title        frontmatter title, falling back to the first H1, then the filename
 * @param url          canonical public URL for the citation
 * @param contentHash  sha256 of the raw file, used to skip unchanged documents
 * @param blocks       structural blocks in source order
 */
public record ParsedDocument(
        String source,
        String path,
        String title,
        String url,
        String contentHash,
        List<Block> blocks
) {

    public ParsedDocument {
        blocks = List.copyOf(blocks);
    }

    /** True when parsing produced no usable prose — a stub page or a pure redirect. */
    public boolean isEmpty() {
        return blocks.stream().allMatch(b -> b.text().isBlank());
    }
}
