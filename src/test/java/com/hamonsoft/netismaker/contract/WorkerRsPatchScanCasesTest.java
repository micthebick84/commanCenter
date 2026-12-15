package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.workerdaemon.patch.ClosePatchWorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchException;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchScanner;
import com.hamonsoft.netismaker.workerdaemon.patch.PatchTree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 부분 패치 zip 고정 입력(worker-rs/contract/patch-fixtures/*)을 Java가 어떻게 읽는지 적어 둔 계약 파일 —
 * cases/zip-read.json(ZipFile·ZipInputStream이 본 것)과 cases/patch-scan.json(PatchScanner.scan·extract 결과).
 * Rust zip 읽기는 이 파일과 같게 동작해야 한다. 기대값은 전부 커밋된 고정 입력을 읽어 Java가 계산한다.
 *
 * 고정 입력 자체는 {@code -Dcontract.fixtures=true}일 때만 {@link PatchFixtureGenerator}가 (다시) 쓴다.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsPatchScanCasesTest' -Dcontract.fixtures=true -Dcontract.update=true --no-daemon
 * 기대값만:  ./gradlew test --tests '*WorkerRsPatchScanCasesTest' -Dcontract.update=true --no-daemon
 *
 * 파일 모양은 기존 사례 파일과 같다: [{ "name", "input", "expected" }].
 *
 * zip-read.json — name "read/<파일>", input {"fn":"read","file":<파일>},
 *   expected {"central": {"entries":[{name,dir}…]} | {"error":<예외 단순 이름>,"message":…[, "entriesBeforeError":[…]]},
 *             "stream":  {"entries":[{name,dir,sha256}…], "end":"ok"|"error:<예외 단순 이름>"[, "message":…]}}
 *   central = new ZipFile(f).entries() 순서. stream = new ZipInputStream(f)의 getNextEntry 순서 — 항목 내용을 끝까지 읽은
 *   sha256이고, 읽다가 오류가 난 항목은 sha256 null로 목록 끝에 남는다.
 *
 * patch-scan.json — name "scan/<파일>[/<변형>]" 또는 "extract/<사례>", input {"fn":"scan","file":…,"ignore":[…]} /
 *   {"fn":"extract","file":…,"ignore":[…],"paths":[…]},
 *   expected scan = {"shape":…,"order":[Java TreeMap 순서의 경로…],"hashes":{경로:해시}} · extract = {"files":[{path,sha256}…]}(경로는 UTF-16 순)
 *   오류는 {"error":<메시지>,"kind":"patch|io|other"} 이고 io·other는 "exception":<예외 단순 이름>이 더 붙는다
 *   (PatchException → patch, IOException → io, 그 밖 → other).
 */
class WorkerRsPatchScanCasesTest {

    private static final List<String> DEFAULT_IGNORE = ClosePatchWorkerProperties.DEFAULT_IGNORE;

    /** 고정 입력으로 있어야 하는 파일 — 하나라도 없으면 시험이 실패한다(조용히 사례가 줄지 않게). */
    private static final List<String> REQUIRED = List.of(
            "single.war", "single.jar", "bundle.zip",
            "nested-time-a.war", "nested-time-b.war", "nested-diff-a.war", "nested-diff-b.war", "nested-dup.war",
            "nested-prefixed.war", "nested-empty.war", "nested-notzip.war", "nested-allignored.war", "nested-dd.war",
            "nested-stored-dd.war", "nested-badcrc.war", "nested-badsize.war",
            "inner-dd.jar", "inner-stored-dd.jar", "inner-badcrc.jar", "inner-badsize.jar", "inner-prefixed.jar",
            "inner-empty.jar", "inner-dup.jar",
            "overlap.war", "case.war", "dotdot.war", "abs.war", "abs-drive.war", "dupwar.zip", "x.tar.gz", "x.txt", "notzip.jar",
            "outer-prefixed.war", "outer-empty.zip", "name-euckr.war", "utf16-order.war", "zip64.war");

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    private final ObjectMapper api = contract.api;
    private static boolean generated;

    @TempDir
    Path tmp;

    /** 플래그가 켜졌을 때만 고정 입력을 쓴다. 그 뒤 필요한 파일이 다 있는지 확인하고 이름 목록(정렬)을 돌려준다. */
    private static synchronized List<String> fixtures() throws IOException {
        if (PatchFixtureGenerator.enabled() && !generated) {
            PatchFixtureGenerator.write(PatchFixtureGenerator.DIR);
            generated = true;
        }
        for (String n : REQUIRED) {
            assertThat(PatchFixtureGenerator.DIR.resolve(n)).as("고정 입력 " + n
                    + " 없음 — ./gradlew test --tests '*WorkerRsPatchScanCasesTest' -Dcontract.fixtures=true -Dcontract.update=true --no-daemon").isRegularFile();
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> s = Files.list(PatchFixtureGenerator.DIR)) {
            s.filter(Files::isRegularFile).forEach(p -> names.add(p.getFileName().toString()));
        }
        names.sort(null);
        assertThat(names).as("목록에 없는 고정 입력").containsExactlyInAnyOrderElementsOf(REQUIRED);
        return names;
    }

    private static Path fixture(String name) {
        return PatchFixtureGenerator.DIR.resolve(name);
    }

    // ================= zip-read.json =================

    @Test
    void zipReadCases() throws Exception {
        ArrayNode arr = api.createArrayNode();
        for (String name : fixtures()) {
            ObjectNode node = arr.addObject();
            node.put("name", "read/" + name);
            node.putObject("input").put("fn", "read").put("file", name);
            ObjectNode ex = node.putObject("expected");
            ex.set("central", central(fixture(name)));
            ex.set("stream", stream(fixture(name)));
        }
        contract.checkJson("cases/zip-read.json", arr);
    }

    private ObjectNode central(Path f) {
        ObjectNode out = api.createObjectNode();
        ArrayNode list = api.createArrayNode();
        try (ZipFile zf = new ZipFile(f.toFile())) {
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                list.addObject().put("name", e.getName()).put("dir", e.isDirectory());
            }
            out.set("entries", list);
        } catch (Exception ex) {
            out.put("error", ex.getClass().getSimpleName());
            out.put("message", sanitize(ex.getMessage(), f));
            if (list.size() > 0) {
                out.set("entriesBeforeError", list);
            }
        }
        return out;
    }

    private ObjectNode stream(Path f) {
        ObjectNode out = api.createObjectNode();
        ArrayNode list = out.putArray("entries");
        String end = "ok";
        String message = null;
        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(f.toFile()))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                ObjectNode en = list.addObject();
                en.put("name", e.getName()).put("dir", e.isDirectory());
                try {
                    en.put("sha256", sha256(zin));
                } catch (Exception ex) {
                    en.putNull("sha256");
                    throw ex;
                }
            }
        } catch (Exception ex) {
            end = "error:" + ex.getClass().getSimpleName();
            message = sanitize(ex.getMessage(), f);
        }
        out.put("end", end);
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    private static String sha256(InputStream in) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** JDK 예외 문장에 시험 PC의 경로가 섞이면 계약 파일이 PC마다 달라진다 — 파일 경로를 <file>로 바꾼다. */
    private static String sanitize(String msg, Path f) {
        if (msg == null) {
            return null;
        }
        return msg.replace(f.toAbsolutePath().toString(), "<file>").replace(f.toString(), "<file>");
    }

    // ================= patch-scan.json =================

    @Test
    void patchScanCases() throws Exception {
        List<String> names = fixtures();
        ArrayNode arr = api.createArrayNode();
        for (String name : names) {
            if (!name.startsWith("inner-")) {
                scanCase(arr, "scan/" + name, name, DEFAULT_IGNORE);
            }
        }
        // 무시 패턴을 비우면 META-INF 항목이 들어오고, 모두 무시되던 jar는 빈 해시가 아니라 항목 해시가 된다
        scanCase(arr, "scan/single.war/no-ignore", "single.war", List.of());
        scanCase(arr, "scan/nested-allignored.war/no-ignore", "nested-allignored.war", List.of());
        scanCase(arr, "scan/bundle.zip/ignore-readme", "bundle.zip", List.of("readme.txt", "**/web.xml"));
        scanCase(arr, "scan/single.jar/ignore-star", "single.jar", List.of("app/*.class", "META-INF/**"));

        extractCase(arr, "single-two-files", "single.war", List.of("index.jsp", "WEB-INF/lib/a.jar"));
        extractCase(arr, "single-nested-jar-only", "single.war", List.of("WEB-INF/lib/a.jar"));
        extractCase(arr, "single-no-paths", "single.war", List.of());
        extractCase(arr, "single-missing", "single.war", List.of("missing.txt"));
        extractCase(arr, "single-missing-and-present", "single.war", List.of("index.jsp", "zzz.txt"));
        extractCase(arr, "single-dotdot-path", "single.war", List.of("../x"));
        extractCase(arr, "single-abs-path", "single.war", List.of("/etc/x"));
        extractCase(arr, "single-ignored-entry", "single.war", List.of("META-INF/MANIFEST.MF"));
        extractCase(arr, "single-dir-entry", "single.war", List.of("WEB-INF"));
        extractCase(arr, "single-backslash-path", "single.war", List.of("WEB-INF\\web.xml"));
        extractCase(arr, "jar", "single.jar", List.of("app/Main.class", "app/util/Helper.class"));
        extractCase(arr, "bundle-war-entries", "bundle.zip", List.of("app1/index.jsp", "app2/WEB-INF/web.xml", "readme.txt"));
        extractCase(arr, "bundle-unknown-war-prefix", "bundle.zip", List.of("nothere/x"));
        extractCase(arr, "bundle-plain-file-only", "bundle.zip", List.of("readme.txt"));
        extractCase(arr, "overlap-first-copy-wins", "overlap.war", List.of("a.txt"));
        extractCase(arr, "case-war", "case.war", List.of("Dir/A.txt"));
        extractCase(arr, "dotdot-entry-in-artifact", "dotdot.war", List.of("ok.txt"));
        extractCase(arr, "dupwar", "dupwar.zip", List.of("app/index.jsp"));
        extractCase(arr, "nested-prefixed-jar-bytes", "nested-prefixed.war", List.of("WEB-INF/lib/x.jar"));
        extractCase(arr, "outer-prefixed", "outer-prefixed.war", List.of("index.jsp"));
        extractCase(arr, "outer-empty", "outer-empty.zip", List.of());
        extractCase(arr, "euckr-ascii-entry", "name-euckr.war", List.of("ok.txt"));
        extractCase(arr, "utf16-order", "utf16-order.war", List.of("a.txt", "aＡ.txt", "a😀.txt"));
        extractCase(arr, "zip64", "zip64.war", List.of("index.jsp", "WEB-INF/web.xml"));
        extractCase(arr, "unsupported-extension", "x.txt", List.of("a"));
        extractCase(arr, "tar-gz", "x.tar.gz", List.of("a"));
        extractCase(arr, "not-a-zip", "notzip.jar", List.of("a"));

        assertThat(arr.size()).isGreaterThanOrEqualTo(60);
        contract.checkJson("cases/patch-scan.json", arr);
    }

    private void scanCase(ArrayNode arr, String name, String file, List<String> ignore) {
        ObjectNode node = arr.addObject();
        node.put("name", name);
        ObjectNode in = node.putObject("input");
        in.put("fn", "scan").put("file", file).set("ignore", api.valueToTree(ignore));
        try {
            PatchTree t = new PatchScanner(ignore).scan(fixture(file));
            ObjectNode ex = node.putObject("expected");
            ex.put("shape", t.shape());
            ex.set("order", api.valueToTree(new ArrayList<>(t.hashes().keySet())));
            ex.set("hashes", api.valueToTree(new TreeMap<>(t.hashes())));
        } catch (Throwable t) {
            node.set("expected", failure(t));
        }
    }

    private int extractSeq;

    private void extractCase(ArrayNode arr, String name, String file, List<String> paths) throws IOException {
        ObjectNode node = arr.addObject();
        node.put("name", "extract/" + name);
        ObjectNode in = node.putObject("input");
        in.put("fn", "extract").put("file", file).set("ignore", api.valueToTree(DEFAULT_IGNORE));
        in.set("paths", api.valueToTree(paths));
        Path dest = Files.createDirectories(tmp.resolve("ex-" + (extractSeq++)));
        try {
            new PatchScanner(DEFAULT_IGNORE).extract(fixture(file), paths, dest);
            node.set("expected", extracted(dest));
        } catch (Throwable t) {
            node.set("expected", failure(t));
        }
    }

    private ObjectNode extracted(Path dest) throws IOException {
        TreeMap<String, String> files = new TreeMap<>();
        try (Stream<Path> s = Files.walk(dest)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) {
                String rel = dest.relativize(p).toString().replace('\\', '/');
                try (InputStream in = Files.newInputStream(p)) {
                    files.put(rel, sha256(in));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        ObjectNode out = api.createObjectNode();
        ArrayNode list = out.putArray("files");
        for (Map.Entry<String, String> en : files.entrySet()) {
            list.addObject().put("path", en.getKey()).put("sha256", en.getValue());
        }
        return out;
    }

    private ObjectNode failure(Throwable t) {
        ObjectNode out = api.createObjectNode();
        out.put("error", t.getMessage() == null ? "" : scrub(t.getMessage()));
        if (t instanceof PatchException) {
            out.put("kind", "patch");
        } else if (t instanceof IOException) {
            out.put("kind", "io");
            out.put("exception", t.getClass().getSimpleName());
        } else {
            out.put("kind", "other");
            out.put("exception", t.getClass().getSimpleName());
        }
        return out;
    }

    /** 시험 PC의 임시·작업 폴더 경로가 JDK 예외 문장에 섞이지 않게 한다. */
    private String scrub(String msg) {
        String s = msg;
        for (Path p : List.of(tmp.toAbsolutePath(), PatchFixtureGenerator.DIR.toAbsolutePath())) {
            s = s.replace(p.toString(), "<dir>");
        }
        return s;
    }
}
