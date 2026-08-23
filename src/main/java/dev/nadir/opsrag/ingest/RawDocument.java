package dev.nadir.opsrag.ingest;

/**
 * A corpus file as read from disk, before parsing.
 *
 * @param source       {@code kubernetes} | {@code istio} | {@code postgres}
 * @param path         repo-relative path, the stable citation key
 * @param url          canonical public URL
 * @param contentHash  sha256 of {@code content}
 * @param content      raw file text
 * @param title        title known by the reader, or {@code null} to let the parser derive
 *                     one from frontmatter. Only the PostgreSQL error codes set this:
 *                     they are synthesised rows rather than Markdown pages, so they have
 *                     no frontmatter and would otherwise fall back to a filename.
 */
public record RawDocument(
        String source,
        String path,
        String url,
        String contentHash,
        String content,
        String title
) {

    /** A Markdown file, whose title comes from its own frontmatter. */
    public RawDocument(String source, String path, String url, String contentHash, String content) {
        this(source, path, url, contentHash, content, null);
    }
}
