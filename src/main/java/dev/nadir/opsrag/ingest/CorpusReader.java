package dev.nadir.opsrag.ingest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * Walks the fetched corpus and produces {@link RawDocument}s.
 *
 * <p>The corpus is not committed; {@code scripts/fetch-corpus.sh} produces it from
 * pinned commit SHAs. This reader deliberately fails rather than returning an empty
 * result when the corpus is missing, because an ingest that silently indexes nothing
 * looks identical to a successful one until the first query returns no hits.
 */
@Component
public class CorpusReader {

    private static final Logger log = LoggerFactory.getLogger(CorpusReader.class);

    private static final String K8S_ROOT = "kubernetes";
    private static final String ISTIO_ROOT = "istio";
    private static final String PG_ERRCODES = "postgres/errcodes.jsonl";

    /**
     * Only files under this prefix are documentation.
     *
     * <p>{@code git sparse-checkout --cone} always includes the repository root, so a
     * sparse checkout of {@code content/en/docs/concepts} also drags in README.md,
     * CONTRIBUTING.md, SECURITY.md and similar. Those are not documentation, and the URLs
     * they resolve to ({@code https://kubernetes.io/README/}) do not exist. A citation
     * that looks authoritative and 404s is worse than no citation at all.
     */
    private static final String DOCS_PREFIX = "content/en/docs/";

    private final IngestProperties properties;
    private final JsonMapper json;

    public CorpusReader(IngestProperties properties) {
        this.properties = properties;
        this.json = JsonMapper.builder().build();
    }

    public List<RawDocument> readAll() {
        Path root = Path.of(properties.corpusDir());
        if (!Files.isDirectory(root)) {
            throw new IllegalStateException(
                    "Corpus not found at " + root.toAbsolutePath()
                            + ". Run scripts/fetch-corpus.sh first.");
        }

        List<RawDocument> documents = new ArrayList<>();
        documents.addAll(readMarkdown(root, K8S_ROOT));
        documents.addAll(readMarkdown(root, ISTIO_ROOT));
        documents.addAll(readPostgresErrorCodes(root));

        if (documents.isEmpty()) {
            throw new IllegalStateException("Corpus at " + root.toAbsolutePath() + " yielded no documents");
        }
        log.info("Read {} documents from {}", documents.size(), root.toAbsolutePath());
        return documents;
    }

    private List<RawDocument> readMarkdown(Path corpusRoot, String source) {
        Path sourceRoot = corpusRoot.resolve(source);
        if (!Files.isDirectory(sourceRoot)) {
            throw new IllegalStateException("Missing corpus source directory: " + sourceRoot);
        }

        try (Stream<Path> files = Files.walk(sourceRoot)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".md"))
                    .filter(file -> PathNormalizer.relative(sourceRoot, file).startsWith(DOCS_PREFIX))
                    .sorted()
                    .map(file -> toRawDocument(sourceRoot, source, file))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed walking " + sourceRoot, e);
        }
    }

    private RawDocument toRawDocument(Path sourceRoot, String source, Path file) {
        String relative = PathNormalizer.relative(sourceRoot, file);
        String content = read(file);
        return new RawDocument(
                source,
                citationKey(source, relative),
                UrlResolver.resolve(source, relative),
                sha256(content),
                content);
    }

    /**
     * The stable citation key, e.g.
     * {@code kubernetes/concepts/configuration/manage-resources-containers.md}.
     *
     * <p>{@link #DOCS_PREFIX} is Hugo repository layout — content root, language,
     * section — and says nothing about the document. It is stripped so the key reads the
     * way the published path does, which is the form {@code expected_paths} in
     * {@code eval/questions.jsonl} are written in. Every file reaching here starts with
     * that prefix by construction, since it is also the reader's filter, so this is a
     * uniform prefix strip and cannot make two documents collide.
     *
     * <p>The URL is still resolved from the full relative path: {@link UrlResolver} needs
     * {@code content/en/} to find the site root, and the two mappings are not the same
     * function — Istio page bundles resolve {@code .../istioctl-describe/index.md} to a
     * directory URL while the key keeps the filename.
     *
     * <p>Changing this format invalidates every {@code expected_paths} entry and every
     * stored {@code document.path}, so it is settled now, before the question set exists.
     */
    private static String citationKey(String source, String relative) {
        return source + "/" + relative.substring(DOCS_PREFIX.length());
    }

    /**
     * The PostgreSQL error code appendix, one document per code.
     *
     * <p>Each code becomes its own document rather than one document with 262 blocks, for
     * two reasons. The citation URL is per-code ({@code errcodes-appendix.html#23505}),
     * and {@code document.url} is the only place a URL is stored — a single shared
     * document would cite every code to the top of the page. It also makes the path key
     * {@code postgres/errcodes-appendix#23505} match the {@code expected_paths} format
     * the evaluation set uses, so scoring needs no special case.
     *
     * <p>This is the deliberate adversarial slice of the corpus: ~262 chunks whose entire
     * content is a five-character code, which is where dense retrieval should visibly
     * fail and lexical retrieval should not.
     */
    private List<RawDocument> readPostgresErrorCodes(Path corpusRoot) {
        Path file = corpusRoot.resolve(PG_ERRCODES);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException(
                    "Missing " + file + ". Re-run scripts/fetch-corpus.sh — the PostgreSQL "
                            + "error codes are the corpus's exact-token test case.");
        }

        List<RawDocument> documents = new ArrayList<>();
        try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            for (String line : lines.filter(l -> !l.isBlank()).toList()) {
                JsonNode node = json.readTree(line);
                String code = node.get("code").stringValue();
                String text = node.get("text").stringValue();
                String conditionName = node.get("condition_name").stringValue();
                documents.add(new RawDocument(
                        "postgres",
                        "postgres/errcodes-appendix#" + code,
                        node.get("url").stringValue(),
                        sha256(text),
                        text,
                        // These rows are synthesised rather than Markdown pages, so there
                        // is no frontmatter to take a title from. Without this the
                        // citation reads "errcodes-appendix#23505", which tells the
                        // reader nothing about what the code actually means.
                        "SQLSTATE " + code + " — " + conditionName));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading " + file, e);
        }
        return documents;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading " + file, e);
        }
    }

    /** sha256 of the raw text, used to skip unchanged documents on re-ingest. */
    static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
