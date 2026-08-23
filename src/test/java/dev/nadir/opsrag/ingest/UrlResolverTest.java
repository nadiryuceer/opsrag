package dev.nadir.opsrag.ingest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlResolverTest {

    @Test
    @DisplayName("Kubernetes page file resolves to its published path")
    void kubernetesPage() {
        assertThat(UrlResolver.resolve("kubernetes",
                "content/en/docs/concepts/workloads/pods/pod-lifecycle.md"))
                .isEqualTo("https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/");
    }

    @Test
    @DisplayName("_index.md resolves to the containing directory, not a page named _index")
    void sectionLandingPage() {
        assertThat(UrlResolver.resolve("kubernetes",
                "content/en/docs/concepts/workloads/_index.md"))
                .isEqualTo("https://kubernetes.io/docs/concepts/workloads/");
    }

    @Test
    @DisplayName("Istio page bundles resolve to the bundle directory and carry /latest/")
    void istioPageBundle() {
        // All 56 Istio content pages are bundles (dir/index.md); Kubernetes has none.
        // Treating index.md as a page would produce .../istioctl-describe/index/, a
        // citation that 404s while looking entirely plausible.
        assertThat(UrlResolver.resolve("istio",
                "content/en/docs/ops/diagnostic-tools/istioctl-describe/index.md"))
                .isEqualTo("https://istio.io/latest/docs/ops/diagnostic-tools/istioctl-describe/");
    }

    @Test
    @DisplayName("Istio section landing page")
    void istioSection() {
        assertThat(UrlResolver.resolve("istio", "content/en/docs/ops/_index.md"))
                .isEqualTo("https://istio.io/latest/docs/ops/");
    }

    @Test
    @DisplayName("an unmapped source fails loudly rather than producing a wrong citation")
    void unknownSource() {
        assertThatThrownBy(() -> UrlResolver.resolve("nginx", "content/en/docs/x.md"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nginx");
    }
}
