package dev.nadir.opsrag.ingest;

/**
 * Maps a repo-relative corpus path to the canonical public URL used in citations.
 *
 * <p>A citation that does not resolve is worse than no citation, because it looks
 * authoritative. The two documentation sites use different Hugo conventions:
 *
 * <ul>
 *   <li>Kubernetes uses one file per page — {@code .../pods/pod-lifecycle.md} becomes
 *       {@code /docs/concepts/workloads/pods/pod-lifecycle/}.</li>
 *   <li>Istio uses page bundles — {@code .../istioctl-describe/index.md} becomes
 *       {@code /docs/ops/diagnostic-tools/istioctl-describe/}, the directory itself.
 *       All 56 Istio content pages are bundles; Kubernetes has none.</li>
 *   <li>Both use {@code _index.md} for section landing pages, which also resolve to
 *       the containing directory.</li>
 *   <li>Istio publishes under a {@code /latest/} path segment; Kubernetes does not.</li>
 * </ul>
 */
public final class UrlResolver {

    private static final String K8S_BASE = "https://kubernetes.io";
    private static final String ISTIO_BASE = "https://istio.io/latest";
    private static final String CONTENT_PREFIX = "content/en/";

    private UrlResolver() {
    }

    /**
     * @param source       {@code kubernetes} or {@code istio}
     * @param relativePath path relative to the source root, e.g.
     *                     {@code content/en/docs/concepts/workloads/pods/pod-lifecycle.md}
     */
    public static String resolve(String source, String relativePath) {
        String path = relativePath.replace('\\', '/');
        if (path.startsWith(CONTENT_PREFIX)) {
            path = path.substring(CONTENT_PREFIX.length());
        }

        int lastSlash = path.lastIndexOf('/');
        String dir = lastSlash < 0 ? "" : path.substring(0, lastSlash);
        String file = lastSlash < 0 ? path : path.substring(lastSlash + 1);

        String slug;
        if (file.equals("_index.md") || file.equals("index.md")) {
            slug = dir;
        } else {
            String name = file.endsWith(".md") ? file.substring(0, file.length() - 3) : file;
            slug = dir.isEmpty() ? name : dir + "/" + name;
        }

        String base = switch (source) {
            case "kubernetes" -> K8S_BASE;
            case "istio" -> ISTIO_BASE;
            default -> throw new IllegalArgumentException("no URL mapping for source: " + source);
        };

        if (slug.isEmpty()) {
            return base + "/";
        }
        return base + "/" + slug + "/";
    }
}
