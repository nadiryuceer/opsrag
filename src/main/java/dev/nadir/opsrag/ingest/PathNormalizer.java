package dev.nadir.opsrag.ingest;

import java.nio.file.Path;

/**
 * Normalises filesystem paths to forward slashes.
 *
 * <p>Corpus paths become citation keys and are compared against the
 * {@code expected_paths} in the evaluation set, so they must be identical regardless of
 * the platform that produced them. A backslash leaking in would make every expected-path
 * comparison fail while the retrieval itself was working correctly.
 */
final class PathNormalizer {

    private PathNormalizer() {
    }

    static String relative(Path root, Path file) {
        return normalize(root.relativize(file).toString());
    }

    static String normalize(String path) {
        return path.replace(java.io.File.separatorChar, '/').replace('\\', '/');
    }
}
