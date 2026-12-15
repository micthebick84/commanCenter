package com.hamonsoft.netismaker.workerdaemon.patch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Rust 워커(worker-rs)가 쓴 해시 목록 파일(worker-rs/tests/data/patch-manifest-rust.json)을 Java load가 읽는다 — 두 워커가 같은
 * 폴더를 쓰다 바뀌어도 서로의 캐시를 읽을 수 있어야 한다. 파일은 Rust 시험 writes_rust_manifest_golden이 지킨다.
 */
class PatchManifestCrossReadTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String KEY = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @TempDir
    Path dir;

    @Test
    void readsRustManifest() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("acme+widgets"));
        Files.copy(Path.of("worker-rs", "tests", "data", "patch-manifest-rust.json"), folder.resolve(SHA + "-0123456789abcdef.json"));

        PatchTree loaded = new PatchManifestStore(dir, 20).load("acme/widgets", SHA, KEY).orElseThrow();

        assertThat(loaded.shape()).isEqualTo("bundle:[a.war, b.war]");
        // Java 순서(UTF-16): 보조 문자(a😀)가 U+FF21(aＡ)보다 앞
        assertThat(loaded.hashes()).containsExactly(
                Map.entry("a/x.jar", "h1"), Map.entry("a\uD83D\uDE00", "h3"), Map.entry("a\uFF21", "h4"),
                Map.entry("b/y.txt", "h2"), Map.entry("한글/파일.txt", "h5"));
        assertThat(List.copyOf(loaded.hashes().keySet())).hasSize(5);
    }
}
