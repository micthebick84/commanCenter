package com.hamonsoft.netismaker.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hamonsoft.netismaker.workerdaemon.DeployPrebuilder;
import com.hamonsoft.netismaker.workerdaemon.DeployService;
import com.hamonsoft.netismaker.workerdaemon.PrebuildProperties;
import com.hamonsoft.netismaker.workerdaemon.ProcessRunner;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import com.hamonsoft.netismaker.workerdaemon.deploy.DeployTarget;
import com.hamonsoft.netismaker.workerdaemon.deploy.DockerfileSupport;
import com.hamonsoft.netismaker.workerdaemon.deploy.LocalDockerTarget;
import com.hamonsoft.netismaker.workerdaemon.deploy.PortAllocator;
import com.hamonsoft.netismaker.workerdaemon.deploy.PublicRoute;
import com.hamonsoft.netismaker.workerdaemon.deploy.WarPropertiesOverride;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 배포 순수 함수 사례 파일(worker-rs/contract/cases/*.json) - 2단계 Rust 이식이 같은 입력으로 같은 결과를 내는지 보는 기준.
 * 모든 expected는 아래에서 실제 Java 함수를 불러 만든다(손으로 적은 기대값 없음). 입력은 가짜 값뿐.
 * 다시 쓰기: ./gradlew test --tests '*WorkerRsDeployCasesTest' -Dcontract.update=true --no-daemon
 *
 * 파일 모양: [{ "name", "input": {"fn": 함수 이름, ...}, "expected": ... }]. name은 파일 안에서 유일("함수/사례").
 * 규칙:
 *  - 순서가 뜻을 갖는 맵(env·라벨·빌드 인자·덮어쓰기 항목)은 [[키, 값], ...] 쌍 배열이다.
 *  - 긴 문자열은 {"repeat": [{"text": 조각, "times": 횟수}, ...]}(조각을 차례로 이어 붙임)로 쓸 수 있다 -
 *    문자열 자리에 이 객체가 오면 이어 붙인 문자열이다. 아주 긴 결과는 {"length", "first", "last"}(앞뒤 30자)로 줄여 적는다.
 *  - 오류는 {"error": 메시지, "exception": 예외 클래스 단순 이름}. PrebuildException은 메시지만({"error"}).
 *  - OS에 따라 달라지는 출력은 두 OS 모양을 입력(구분자·경로 문자열)으로 받는 변형을 불러 둘 다 적는다.
 */
class WorkerRsDeployCasesTest {

    private final WorkerRsContractTest contract = new WorkerRsContractTest();
    private final ObjectMapper api = contract.api;

    @TempDir
    Path tmp;

    // ================= case builder =================

    private final class Cases {
        final ArrayNode arr = api.createArrayNode();
        private final Set<String> names = new HashSet<>();

        Case add(String fn, String name) {
            String full = fn + "/" + name;
            assertThat(names.add(full)).as("중복 사례 이름: " + full).isTrue();
            ObjectNode node = arr.addObject();
            node.put("name", full);
            ObjectNode in = node.putObject("input");
            in.put("fn", fn);
            return new Case(node, in);
        }

        int size() {
            return arr.size();
        }

        JsonNode byName(String full) {
            for (JsonNode n : arr) if (full.equals(n.get("name").asText())) return n.get("expected");
            throw new AssertionError("no case " + full);
        }
    }

    private final class Case {
        final ObjectNode node;
        final ObjectNode in;

        Case(ObjectNode node, ObjectNode in) {
            this.node = node;
            this.in = in;
        }

        Case str(String k, String v) {
            if (v == null) in.putNull(k);
            else in.put(k, v);
            return this;
        }

        Case num(String k, long v) {
            in.put(k, v);
            return this;
        }

        Case bool(String k, boolean v) {
            in.put(k, v);
            return this;
        }

        Case list(String k, List<String> v) {
            if (v == null) in.putNull(k);
            else in.set(k, api.valueToTree(v));
            return this;
        }

        Case ints(String k, Set<Integer> v) {
            in.set(k, api.valueToTree(new TreeSet<>(v)));
            return this;
        }

        Case pairs(String k, Map<String, String> v) {
            ArrayNode a = in.putArray(k);
            v.forEach((key, val) -> a.addArray().add(key).add(val));
            return this;
        }

        Case node(String k, JsonNode v) {
            in.set(k, v);
            return this;
        }

        /** 긴 문자열 입력 - 조각 [text, times]들을 이어 붙인 값. */
        Case repeat(String k, Object... textTimes) {
            in.set(k, repeatNode(textTimes));
            return this;
        }

        void out(String v) {
            if (v == null) node.putNull("expected");
            else node.put("expected", v);
        }

        void out(long v) {
            node.put("expected", v);
        }

        void out(boolean v) {
            node.put("expected", v);
        }

        void out(JsonNode v) {
            node.set("expected", v);
        }

        void outList(List<String> v) {
            node.set("expected", api.valueToTree(v));
        }

        void outError(Exception e) {
            node.set("expected", error(e));
        }
    }

    private ObjectNode error(Exception e) {
        ObjectNode o = api.createObjectNode();
        o.put("error", e.getMessage());
        o.put("exception", e.getClass().getSimpleName());
        return o;
    }

    private JsonNode repeatNode(Object... textTimes) {
        ObjectNode o = api.createObjectNode();
        ArrayNode a = o.putArray("repeat");
        for (int i = 0; i < textTimes.length; i += 2) {
            a.addObject().put("text", (String) textTimes[i]).put("times", ((Number) textTimes[i + 1]).intValue());
        }
        return o;
    }

    private static String expand(Object... textTimes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < textTimes.length; i += 2) sb.append(((String) textTimes[i]).repeat(((Number) textTimes[i + 1]).intValue()));
        return sb.toString();
    }

    /** 아주 긴 문자열은 길이와 앞뒤 30자로 줄여 적는다. */
    private ObjectNode summary(String s) {
        ObjectNode o = api.createObjectNode();
        o.put("length", s.length());
        o.put("first", s.substring(0, Math.min(30, s.length())));
        o.put("last", s.substring(Math.max(0, s.length() - 30)));
        return o;
    }

    private static Integer boxed(java.util.OptionalInt o) {
        return o.isPresent() ? o.getAsInt() : null;
    }

    private void check(String file, Cases cases, int minimum) throws IOException {
        assertThat(cases.size()).as(file + " 사례 수").isGreaterThanOrEqualTo(minimum);
        contract.checkJson("cases/" + file, cases.arr);
    }

    // ================= dockerfile.json =================

    @Test
    void dockerfileCases() throws Exception {
        Cases c = new Cases();

        // ---- parseExposedPort
        Map<String, String> expose = new LinkedHashMap<>();
        expose.put("plain", "FROM base:1\nEXPOSE 8080\n");
        expose.put("tcp-suffix", "EXPOSE 3000/tcp\n");
        expose.put("udp-suffix", "EXPOSE 5353/udp\n");
        expose.put("lowercase", "expose 9090\n");
        expose.put("mixed-case", "ExPoSe 7070\n");
        expose.put("comment-first-then-real", "# EXPOSE 1111\nEXPOSE 2222\n");
        expose.put("indented-comment-and-indented-expose", "  # EXPOSE 1111\n\tEXPOSE 2222\n");
        expose.put("none", "FROM base:1\nCMD [\"run\"]\n");
        expose.put("empty-input", "");
        expose.put("bare-expose-then-real", "EXPOSE\nEXPOSE 4444\n");
        expose.put("bare-expose-spaces-then-real", "EXPOSE   \nEXPOSE 4444\n");
        expose.put("multiple-ports-first-wins", "EXPOSE 80 443\nEXPOSE 8080\n");
        expose.put("non-numeric-stops-the-search", "EXPOSE ${PORT}\nEXPOSE 8080\n");
        expose.put("no-space-after-keyword", "EXPOSE8080\n");
        expose.put("keyword-prefix-of-longer-word", "EXPOSED 8080\n");
        expose.put("port-too-big-for-int", "EXPOSE 99999999999\n");
        expose.put("plus-sign", "EXPOSE +80\n");
        expose.put("negative", "EXPOSE -1\n");
        expose.put("leading-zeros", "EXPOSE 0080\n");
        expose.put("hex-is-not-a-number", "EXPOSE 0x50\n");
        expose.put("slash-first", "EXPOSE /tcp\n");
        expose.put("trailing-slash", "EXPOSE 8080/\n");
        expose.put("tab-separated", "EXPOSE\t8090\n");
        expose.put("crlf", "FROM base:1\r\nEXPOSE 8081\r\n");
        expose.put("lone-cr", "FROM base:1\rEXPOSE 8082\r");
        expose.put("nel-is-a-line-end", "FROM base:1\u0085EXPOSE 8083");
        expose.put("line-separator-2028-is-a-line-end", "FROM base:1\u2028EXPOSE 8084");
        expose.put("paragraph-separator-2029-is-a-line-end", "FROM base:1\u2029EXPOSE 8085");
        expose.put("vertical-tab-is-a-line-end", "FROM base:1\u000bEXPOSE 8086");
        expose.put("form-feed-is-a-line-end", "FROM base:1\fEXPOSE 8087");
        expose.put("control-char-prefix-is-trimmed", "\u0001EXPOSE 8088\n");
        expose.put("nbsp-prefix-is-not-trimmed", "\u00a0EXPOSE 8089\n");
        expose.put("nbsp-after-keyword", "EXPOSE\u00a08090\n");
        expose.put("ideographic-space-after-keyword", "EXPOSE\u30008091\n");
        expose.put("fullwidth-digits-are-accepted", "EXPOSE \uff18\uff10\n");
        expose.put("arabic-indic-digits-are-accepted", "EXPOSE \u0668\u0660\n");
        for (var e : expose.entrySet()) {
            Case k = c.add("parseExposedPort", e.getKey()).str("dockerfile", e.getValue());
            var r = DockerfileSupport.parseExposedPort(e.getValue());
            if (r.isPresent()) k.out(r.get());
            else k.out((String) null);
        }
        {
            Case k = c.add("parseExposedPort", "null-input").str("dockerfile", null);
            k.out((String) null);
            assertThat(DockerfileSupport.parseExposedPort(null)).isEmpty();
        }

        // ---- appendJavaLocale
        Map<String, String> locale = new LinkedHashMap<>();
        locale.put("empty", "");
        locale.put("no-trailing-newline", "FROM base:1\nCMD [\"run\"]");
        locale.put("trailing-newline", "FROM base:1\nCMD [\"run\"]\n");
        locale.put("crlf-content", "FROM base:1\r\nCMD [\"run\"]\r\n");
        locale.put("ends-with-lone-cr", "FROM base:1\r");
        locale.put("already-has-java-tool-options", "FROM base:1\nENV JAVA_TOOL_OPTIONS=\"-Xmx1g\"\n");
        locale.put("already-has-user-language", "FROM base:1\nRUN java -Duser.language=en -jar app.jar\n");
        locale.put("mention-only-in-comment", "FROM base:1\n# JAVA_TOOL_OPTIONS stays unset\n");
        locale.put("mention-in-trailing-comment-of-a-command", "FROM base:1\nRUN echo hi # JAVA_TOOL_OPTIONS\n");
        locale.put("indented-comment-then-real", "  # user.language\nENV JAVA_TOOL_OPTIONS=x\n");
        locale.put("lowercase-name-is-not-a-match", "FROM base:1\nENV java_tool_options=x\n");
        locale.put("only-newline", "\n");
        for (var e : locale.entrySet()) {
            Case k = c.add("appendJavaLocale", e.getKey()).str("dockerfile", e.getValue());
            k.out(DockerfileSupport.appendJavaLocale(e.getValue()).orElse(null));
        }
        c.add("appendJavaLocale", "null-input").str("dockerfile", null).out((String) null);
        assertThat(DockerfileSupport.appendJavaLocale(null)).isEmpty();

        // ---- appendArtifactCopy
        Map<String, String> copy = new LinkedHashMap<>();
        copy.put("empty", "");
        copy.put("no-trailing-newline", "FROM base:1");
        copy.put("trailing-newline", "FROM base:1\n");
        copy.put("crlf-content", "FROM base:1\r\n");
        for (var e : copy.entrySet()) {
            c.add("appendArtifactCopy", e.getKey()).str("dockerfile", e.getValue())
                    .out(DockerfileSupport.appendArtifactCopy(e.getValue()));
        }
        c.add("appendArtifactCopy", "null-input").str("dockerfile", null).out(DockerfileSupport.appendArtifactCopy(null));

        // ---- touchesTomcatContext
        Map<String, String> touches = new LinkedHashMap<>();
        touches.put("clean", "FROM tomcat:9\nCOPY app.war /usr/local/tomcat/webapps/ROOT.war\n");
        touches.put("virtual-webapp-loader", "RUN sed -i 's#a#VirtualWebappLoader#' x\n");
        touches.put("pre-resources", "RUN echo PreResources\n");
        touches.put("context-xml", "COPY context.xml /usr/local/tomcat/conf/context.xml\n");
        touches.put("only-in-comment", "# edit context.xml later\nFROM tomcat:9\n");
        touches.put("indented-comment", "   # PreResources\nFROM tomcat:9\n");
        touches.put("comment-then-real-line", "# context.xml\nRUN cat context.xml\n");
        touches.put("different-case-is-not-a-match", "RUN cat CONTEXT.XML\n");
        touches.put("crlf", "FROM tomcat:9\r\nRUN cat context.xml\r\n");
        touches.put("empty", "");
        for (var e : touches.entrySet()) {
            c.add("touchesTomcatContext", e.getKey()).str("dockerfile", e.getValue())
                    .out(DockerfileSupport.touchesTomcatContext(e.getValue()));
        }
        c.add("touchesTomcatContext", "null-input").str("dockerfile", null).out(false);

        // ---- parseBaseImages
        Map<String, String> bases = new LinkedHashMap<>();
        bases.put("single-stage", "FROM eclipse-temurin:17-jre\nCMD [\"run\"]\n");
        bases.put("multi-stage-with-alias-reference", "FROM maven:3-jdk-8 AS build\nRUN mvn package\nFROM tomcat:9-jre8\nCOPY --from=build /a /b\nFROM build\n");
        bases.put("alias-case-insensitive", "FROM maven:3 AS Build\nFROM BUILD\n");
        bases.put("scratch-is-skipped", "FROM scratch\nCOPY a /a\n");
        bases.put("scratch-uppercase-is-skipped", "FROM SCRATCH\n");
        bases.put("variable-is-skipped", "ARG BASE=x\nFROM ${BASE}\nFROM node:20\n");
        bases.put("variable-without-braces-is-skipped", "FROM $BASE:latest\n");
        bases.put("platform-flag-is-skipped", "FROM --platform=linux/amd64 node:20 AS build\nFROM --platform=$BUILDPLATFORM alpine:3\n");
        bases.put("two-flags-then-image", "FROM --platform=linux/amd64 --other=x node:20\n");
        bases.put("only-flags", "FROM --platform=linux/amd64\n");
        bases.put("duplicates-collapse-keeping-order", "FROM a:1\nFROM b:2\nFROM a:1\n");
        bases.put("duplicates-differ-by-case-are-kept", "FROM Alpine:3\nFROM alpine:3\n");
        bases.put("lowercase-from-and-as", "from node:20 as build\nfrom build\n");
        bases.put("tab-separated", "FROM\tnode:20\tAS\tbuild\n");
        bases.put("alias-same-as-image", "FROM alpine AS alpine\nFROM alpine\n");
        bases.put("as-without-name", "FROM node:20 AS\nFROM node:20 AS\n");
        bases.put("from-alone", "FROM\nFROM node:20\n");
        bases.put("comment-line", "# FROM ghost:1\nFROM node:20\n");
        bases.put("indented-comment", "  # FROM ghost:1\n");
        bases.put("crlf", "FROM a:1 AS x\r\nFROM x\r\nFROM b:2\r\n");
        bases.put("nbsp-is-not-a-separator", "FROM\u00a0node:20\nFROM node:20\u00a0AS build\n");
        bases.put("not-from", "FROMAGE node:20\nRUN echo FROM x\n");
        bases.put("registry-port-and-digest", "FROM registry.example.test:5000/team/app:1.0\nFROM base@sha256:0123456789abcdef\n");
        bases.put("empty", "");
        for (var e : bases.entrySet()) {
            c.add("parseBaseImages", e.getKey()).str("dockerfile", e.getValue())
                    .outList(DockerfileSupport.parseBaseImages(e.getValue()));
        }
        c.add("parseBaseImages", "null-input").str("dockerfile", null).outList(DockerfileSupport.parseBaseImages(null));

        // ---- finalStageImage
        Map<String, String> finals = new LinkedHashMap<>();
        finals.put("single-stage", "FROM tomcat:9.0-jdk11\nCMD [\"run\"]\n");
        finals.put("last-from-wins", "FROM maven:3 AS build\nFROM tomcat:8.5-jre8\n");
        finals.put("last-from-is-an-alias-of-an-earlier-stage", "FROM tomcat:9 AS runtime\nFROM maven:3 AS build\nFROM runtime\n");
        finals.put("alias-chain", "FROM tomcat:10 AS a\nFROM a AS b\nFROM b\n");
        finals.put("alias-case-insensitive", "FROM tomcat:7 AS Base\nFROM BASE\n");
        finals.put("scratch-is-returned-as-is", "FROM scratch\n");
        finals.put("variable-is-returned-as-is", "FROM ${BASE}\n");
        finals.put("platform-flag", "FROM --platform=linux/amd64 tomcat:9\n");
        finals.put("no-from", "RUN echo hi\n");
        finals.put("comment-only", "# FROM tomcat:9\n");
        finals.put("empty", "");
        finals.put("crlf", "FROM a:1 AS x\r\nFROM x\r\n");
        finals.put("later-redefinition-of-alias", "FROM a:1 AS x\nFROM b:2 AS x\nFROM x\n");
        for (var e : finals.entrySet()) {
            c.add("finalStageImage", e.getKey()).str("dockerfile", e.getValue())
                    .out(DockerfileSupport.finalStageImage(e.getValue()).orElse(null));
        }
        c.add("finalStageImage", "null-input").str("dockerfile", null).out((String) null);

        // ---- tomcatMajor
        Map<String, String> tomcat = new LinkedHashMap<>();
        tomcat.put("tomcat-7", "tomcat:7.0.109-jdk8-openjdk-slim");
        tomcat.put("tomcat-8", "tomcat:8.5-jre8");
        tomcat.put("tomcat-9", "tomcat:9.0-jdk11");
        tomcat.put("tomcat-10", "tomcat:10.1-jdk17");
        tomcat.put("major-only-tag", "tomcat:9");
        tomcat.put("registry-prefix", "docker.io/library/tomcat:9.0");
        tomcat.put("registry-with-port", "registry.example.test:5000/library/tomcat:8.5");
        tomcat.put("registry-with-port-and-no-tag", "registry.example.test:5000/tomcat");
        tomcat.put("digest-after-tag", "tomcat:9.0@sha256:0123456789abcdef");
        tomcat.put("digest-without-tag", "tomcat@sha256:0123456789abcdef");
        tomcat.put("uppercase-name", "TOMCAT:10");
        tomcat.put("no-tag", "tomcat");
        tomcat.put("latest", "tomcat:latest");
        tomcat.put("tag-starts-with-letter", "tomcat:jdk17");
        tomcat.put("other-image", "openjdk:17");
        tomcat.put("name-ends-with-tomcat", "mytomcat:9");
        tomcat.put("name-has-tomcat-prefix", "tomcat-base:9");
        tomcat.put("three-digit-major", "tomcat:100");
        tomcat.put("four-digit-major-is-rejected", "tomcat:1000");
        tomcat.put("leading-zeros", "tomcat:007");
        tomcat.put("surrounding-whitespace", "  tomcat:9  ");
        tomcat.put("tab-around", "\ttomcat:9\t");
        tomcat.put("nbsp-around-is-not-trimmed", "\u00a0tomcat:9");
        tomcat.put("fullwidth-digit-is-accepted", "tomcat:\uff19.0");
        tomcat.put("empty", "");
        tomcat.put("scratch", "scratch");
        for (var e : tomcat.entrySet()) {
            Case k = c.add("tomcatMajor", e.getKey()).str("image", e.getValue());
            Integer v = boxed(DockerfileSupport.tomcatMajor(e.getValue()));
            if (v == null) k.out((String) null);
            else k.out(v);
        }
        c.add("tomcatMajor", "null-input").str("image", null).out((String) null);

        // ---- appendConfigOverride
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("empty", "");
        overrides.put("plain", "FROM tomcat:9\nCOPY app.war /usr/local/tomcat/webapps/ROOT.war\n");
        overrides.put("no-trailing-newline", "FROM tomcat:9\nCOPY app.war x");
        overrides.put("crlf-content", "FROM tomcat:9\r\nUSER app\r\n");
        overrides.put("restores-last-user", "FROM tomcat:9\nUSER app\nRUN a\nUSER 1000:1000\nCMD [\"run\"]\n");
        overrides.put("user-in-earlier-stage-is-forgotten", "FROM a:1 AS build\nUSER builder\nFROM tomcat:9\nCOPY x y\n");
        overrides.put("user-before-the-last-from-is-reset", "USER early\nFROM tomcat:9\n");
        overrides.put("lowercase-user", "FROM tomcat:9\nuser app\n");
        overrides.put("tab-after-user", "FROM tomcat:9\nUSER\tapp\n");
        overrides.put("bare-user-line-is-ignored", "FROM tomcat:9\nUSER app\nUSER\nUSER   \n");
        overrides.put("user-in-comment-is-ignored", "FROM tomcat:9\nUSER app\n# USER other\n");
        overrides.put("indented-user", "FROM tomcat:9\n   USER app\n");
        overrides.put("username-glued-to-keyword-is-not-a-user-line", "FROM tomcat:9\nUSERAPP\n");
        overrides.put("nbsp-after-user-is-not-whitespace", "FROM tomcat:9\nUSER\u00a0app\n");
        overrides.put("ideographic-space-after-user-is-whitespace", "FROM tomcat:9\nUSER\u3000app\n");
        overrides.put("user-with-trailing-spaces", "FROM tomcat:9\nUSER app   \n");
        overrides.put("user-uppercase-from-resets-lowercase-from", "USER a\nfrom tomcat:9\n");
        overrides.put("platform-flag-from-resets-user", "USER a\nFROM --platform=linux/amd64 tomcat:9\n");
        for (var e : overrides.entrySet()) {
            for (int major : new int[] {7, 9}) {
                c.add("appendConfigOverride", e.getKey() + "-tomcat" + major)
                        .str("dockerfile", e.getValue()).num("tomcatMajor", major)
                        .out(DockerfileSupport.appendConfigOverride(e.getValue(), major));
            }
        }
        for (int major : new int[] {0, 6, 8, 10, 100}) {
            c.add("appendConfigOverride", "boundary-major-" + major).str("dockerfile", "FROM tomcat:9\n").num("tomcatMajor", major)
                    .out(DockerfileSupport.appendConfigOverride("FROM tomcat:9\n", major));
        }
        c.add("appendConfigOverride", "null-dockerfile-tomcat8").str("dockerfile", null).num("tomcatMajor", 8)
                .out(DockerfileSupport.appendConfigOverride(null, 8));

        // ---- dockerfilePrompt (buildDockerfilePrompt + 미리 빌드 절 + 덮어쓰기 규칙 + 다시 생성 절)
        String tplNoNl = "Repo {github_repo} branch {branch}\nWrite a Dockerfile.";
        String tplNl = "Repo {github_repo} branch {branch}\nWrite a Dockerfile.\n";
        String section = DeployPrebuilder.promptSection("app.war", "target/*.war");
        List<Object[]> prompts = new ArrayList<>();
        // 이름, 템플릿, repo, branch, 미리 빌드 절, 덮어쓰기 파일 여부, 없는 베이스 이미지(다시 생성 절)
        prompts.add(new Object[] {"template-only", tplNoNl, "acme/widgets", "main", null, false, null});
        prompts.add(new Object[] {"template-with-trailing-newline-and-section", tplNl, "acme/widgets", "main", section, false, null});
        prompts.add(new Object[] {"template-without-trailing-newline-and-section", tplNoNl, "acme/widgets", "main", section, false, null});
        prompts.add(new Object[] {"section-and-config-override-rule", tplNoNl, "acme/widgets", "main", section, true, null});
        prompts.add(new Object[] {"config-override-rule-without-section", tplNl, "acme/widgets", "main", null, true, null});
        prompts.add(new Object[] {"regenerate-two-images", tplNoNl, "acme/widgets", "main", section, true,
                List.of("tomcat:7.0.109-jre8", "openjdk:99")});
        prompts.add(new Object[] {"regenerate-single-image-no-section", tplNl, "acme/widgets", "main", null, false, List.of("base:404")});
        prompts.add(new Object[] {"blank-template-uses-default", "  \n", "acme/widgets", "main", null, false, null});
        prompts.add(new Object[] {"null-template-uses-default", null, "acme/widgets", "main", section, false, null});
        prompts.add(new Object[] {"empty-template-uses-default", "", "acme/widgets", "main", null, true, null});
        prompts.add(new Object[] {"blank-section-is-ignored", tplNl, "acme/widgets", "main", "  \n", false, null});
        prompts.add(new Object[] {"empty-section-is-ignored", tplNoNl, "acme/widgets", "main", "", false, null});
        prompts.add(new Object[] {"section-without-trailing-newline", tplNoNl, "acme/widgets", "main", "## extra\nline", false, null});
        prompts.add(new Object[] {"repo-containing-branch-placeholder", "{github_repo} @ {branch}", "acme/{branch}", "release/1.0", null, false, null});
        prompts.add(new Object[] {"placeholders-repeated", "{branch}-{branch} {github_repo}/{github_repo}", "acme/widgets", "dev", null, false, null});
        prompts.add(new Object[] {"unknown-placeholder-stays", "{github_repo} {unknown} {Branch}", "acme/widgets", "dev", null, false, null});
        prompts.add(new Object[] {"crlf-template", "line one\r\n{branch}\r\n", "acme/widgets", "main", section, false, null});
        prompts.add(new Object[] {"unicode-branch-and-repo", "{github_repo}:{branch}\n", "회사/위젯", "기능/검색", null, false, null});
        for (Object[] p : prompts) {
            @SuppressWarnings("unchecked")
            List<String> missing = (List<String>) p[6];
            String expected = DeployService.dockerfilePrompt((String) p[1], (String) p[2], (String) p[3], (String) p[4], (Boolean) p[5])
                    + (missing == null ? "" : DeployService.regenerateSection(missing));
            Case k = c.add("dockerfilePrompt", (String) p[0]).str("template", (String) p[1]).str("repo", (String) p[2])
                    .str("branch", (String) p[3]).str("prebuildSection", (String) p[4]).bool("hasOverrideFiles", (Boolean) p[5])
                    .list("missingBaseImages", missing);
            k.out(expected);
        }
        // 다시 생성 절 단독(자리표시자 하나에 이미지 목록)
        c.add("regenerateSection", "two-images").list("missing", List.of("a:1", "b:2"))
                .out(DeployService.regenerateSection(List.of("a:1", "b:2")));
        c.add("regenerateSection", "percent-sign-in-image-name-is-literal").list("missing", List.of("x:100%s"))
                .out(DeployService.regenerateSection(List.of("x:100%s")));

        // 의도한 분기를 지나는지 최소한만 확인
        assertThat(c.byName("parseExposedPort/fullwidth-digits-are-accepted").asInt()).isEqualTo(80);
        assertThat(c.byName("parseExposedPort/non-numeric-stops-the-search").isNull()).isTrue();
        assertThat(c.byName("parseExposedPort/nbsp-prefix-is-not-trimmed").isNull()).isTrue();
        assertThat(c.byName("parseExposedPort/control-char-prefix-is-trimmed").asInt()).isEqualTo(8088);
        assertThat(c.byName("tomcatMajor/four-digit-major-is-rejected").isNull()).isTrue();
        assertThat(c.byName("tomcatMajor/tomcat-7").asInt()).isEqualTo(7);
        assertThat(c.byName("appendConfigOverride/restores-last-user-tomcat9").asText()).endsWith("USER 1000:1000\n");
        assertThat(c.byName("appendConfigOverride/user-in-earlier-stage-is-forgotten-tomcat9").asText().split("# Symphony")[1]).doesNotContain("USER builder");
        assertThat(c.byName("dockerfilePrompt/regenerate-two-images").asText()).contains("tomcat:7.0.109-jre8, openjdk:99");
        assertThat(c.byName("dockerfilePrompt/repo-containing-branch-placeholder").asText()).startsWith("acme/release/1.0 @ release/1.0");
        check("dockerfile.json", c, 190);
    }

    // ================= properties.json =================

    @Test
    void propertiesCases() throws Exception {
        Cases c = new Cases();

        // ---- escape (키·값 각각)
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put("plain", "simple.key-1_x");
        texts.put("empty", "");
        texts.put("single-space-only", " ");
        texts.put("leading-space", " lead");
        texts.put("inner-space", "a b");
        texts.put("trailing-space", "trail ");
        texts.put("several-spaces", "  a  b  ");
        texts.put("equals-colon-hash-bang", "a=b:c#d!e");
        texts.put("hash-and-bang-at-start", "#x !y");
        texts.put("backslash", "C:\\dir\\file");
        texts.put("double-backslash", "a\\\\b");
        texts.put("tab-newline-cr-formfeed", "a\tb\nc\rd\fe");
        texts.put("other-control-chars", "a\u0001b\u001fc\u007fd");
        texts.put("nul", "a\u0000b");
        texts.put("tilde-and-del-boundary", "~\u007f");
        texts.put("korean", "비밀번호");
        texts.put("latin1", "caf\u00e9 \u00ff");
        texts.put("emoji-surrogate-pair", "ok \ud83d\ude00");
        texts.put("bmp-symbols", "\u20ac \u3042 \uff21");
        texts.put("nbsp-and-ideographic-space", "a\u00a0b\u3000c");
        texts.put("line-and-paragraph-separators", "a\u2028b\u2029c\u0085d");
        texts.put("quote-and-dollar", "\"q\" $x %s {y}");
        texts.put("jdbc-url", "jdbc:postgresql://db.example.test:5432/app?user=app&password=fake-password-123");
        texts.put("leading-space-then-special", " =x");
        for (var e : texts.entrySet()) {
            c.add("escape", "key/" + e.getKey()).str("text", e.getValue()).bool("key", true)
                    .out(WarPropertiesOverride.escape(e.getValue(), true));
            c.add("escape", "value/" + e.getKey()).str("text", e.getValue()).bool("key", false)
                    .out(WarPropertiesOverride.escape(e.getValue(), false));
        }

        // ---- append (블록 조립)
        record Block(String name, String original, Map<String, String> entries) {}
        Map<String, String> one = new LinkedHashMap<>();
        one.put("db.url", "jdbc:postgresql://db.example.test:5432/app");
        Map<String, String> several = new LinkedHashMap<>();
        several.put("db.url", "jdbc:postgresql://db.example.test:5432/app");
        several.put("db.user", "app");
        several.put("db.password", "fake-password-123");
        Map<String, String> tricky = new LinkedHashMap<>();
        tricky.put("a b", " leading and trailing ");
        tricky.put("k=ey:#!", "v=al:#!");
        tricky.put("한글 키", "한글 값 \ud83d\ude00");
        tricky.put("path", "C:\\x\\y");
        Map<String, String> emptyKeyValue = new LinkedHashMap<>();
        emptyKeyValue.put("", "");
        emptyKeyValue.put("empty.value", "");
        Map<String, String> duplicateOfOriginal = new LinkedHashMap<>();
        duplicateOfOriginal.put("db.url", "jdbc:new");
        List<Block> blocks = List.of(
                new Block("original-ends-with-newline", "db.url=jdbc:old\ndb.user=old\n", one),
                new Block("original-without-trailing-newline", "db.url=jdbc:old\ndb.user=old", one),
                new Block("original-ends-with-crlf", "db.url=jdbc:old\r\n", one),
                new Block("original-ends-with-lone-cr", "db.url=jdbc:old\r", one),
                new Block("empty-original", "", one),
                new Block("original-only-newline", "\n", one),
                new Block("original-only-text", "x", one),
                new Block("several-entries-keep-order", "a=1\n", several),
                new Block("tricky-keys-and-values", "a=1\n", tricky),
                new Block("empty-key-and-value", "a=1\n", emptyKeyValue),
                new Block("no-entries", "a=1\n", new LinkedHashMap<>()),
                new Block("no-entries-empty-original", "", new LinkedHashMap<>()),
                new Block("duplicate-key-of-the-original-is-appended-after", "db.url=jdbc:old\ndb.url=jdbc:older\n", duplicateOfOriginal),
                new Block("original-has-non-ascii-latin1-text", "msg=caf\u00e9\n", one),
                new Block("original-has-existing-override-comment", "a=1\n# Symphony \ubc30\ud3ec \ub36e\uc5b4\uc4f0\uae30\nb=2\n", one));
        for (Block b : blocks) {
            c.add("append", b.name()).str("original", b.original()).pairs("entries", b.entries())
                    .out(WarPropertiesOverride.append(b.original(), b.entries()));
        }

        assertThat(c.byName("escape/key/leading-space").asText()).isEqualTo("\\ lead");
        assertThat(c.byName("escape/value/leading-space").asText()).isEqualTo("\\ lead");
        assertThat(c.byName("escape/value/inner-space").asText()).isEqualTo("a b");
        assertThat(c.byName("escape/key/inner-space").asText()).isEqualTo("a\\ b");
        assertThat(c.byName("escape/value/emoji-surrogate-pair").asText()).isEqualTo("ok\\u0020".replace("\\u0020", " ") + "\\uD83D\\uDE00");
        assertThat(c.byName("append/original-without-trailing-newline").asText()).contains("jdbc:old\ndb.user=old\n# Symphony");
        check("properties.json", c, 60);
    }

    // ================= docker-args.json =================

    private record SpecData(String name, long taskId, String image, String container, int port,
                            Map<String, String> env, Map<String, String> labels, Map<String, String> buildArgs) {
        DeployTarget.DeploySpec spec() {
            return new DeployTarget.DeploySpec(taskId, Path.of("ctx"), image, container, port, env, labels, buildArgs);
        }
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private List<SpecData> specs() {
        return List.of(
                new SpecData("minimal", 7, "netis-task-7:abc1234", "netis-task-7", 8080, map(), map(), map()),
                new SpecData("labels-only", 7, "netis-task-7:abc1234", "netis-task-7", 8080, map(),
                        map("netis-maker.task", "7", "netis-maker.repo", "acme/widgets"), map()),
                new SpecData("env-and-labels-and-build-args", 54, "netis-task-54:0123456", "netis-task-54", 3000,
                        map("DB_URL", "jdbc:postgresql://db.example.test:5432/app", "DB_PASSWORD", "fake-password-123", "MODE", "prod"),
                        map("netis-maker.task", "54", "netis-maker.sha", "0123456789abcdef"),
                        map("NETIS_GIT_SHA", "0123456789abcdef0123456789abcdef01234567", "EXTRA", "x")),
                new SpecData("map-order-is-insertion-order", 9, "netis-task-9:latest", "netis-task-9", 80,
                        map("ZED", "1", "ALPHA", "2", "MID", "3"), map("z", "1", "a", "2"), map("Z", "1", "A", "2")),
                new SpecData("values-with-spaces-equals-and-unicode", 12, "netis-task-12:latest", "netis-task-12", 9000,
                        map("JAVA_OPTS", "-Xmx512m -Dfoo=bar", "EMPTY", "", "KOREAN", "값 \ud83d\ude00", "EQ", "a=b=c"),
                        map("note", "has space", "k", "v=w"), map("ARG", "a b")),
                new SpecData("latest-tag-and-high-port", 123456789012L, "netis-task-123456789012:latest", "netis-task-123456789012", 65535,
                        map("ONLY", "one"), map(), map()));
    }

    private Case specCase(Cases c, String fn, String name, SpecData s) {
        return c.add(fn, name).num("taskId", s.taskId()).str("imageName", s.image()).str("containerName", s.container())
                .num("containerPort", s.port()).pairs("env", s.env()).pairs("labels", s.labels()).pairs("buildArgs", s.buildArgs());
    }

    @Test
    void dockerArgsCases() throws Exception {
        Cases c = new Cases();
        for (SpecData s : specs()) {
            specCase(c, "buildCommand", s.name(), s).outList(LocalDockerTarget.buildCommand(s.spec()));
        }
        record Mode(String name, boolean publicMode, String network, String baseDomain, String suffix) {}
        List<Mode> modes = List.of(
                new Mode("local", false, "netis-deploy", "apps.example.test", ""),
                new Mode("local-ignores-network-and-domain", false, "other-net", "ignored.example.test", "-x"),
                new Mode("public", true, "netis-deploy", "apps.example.test", ""),
                new Mode("public-with-suffix", true, "netis-deploy", "apps.example.test", "-win"),
                new Mode("public-other-network", true, "edge-net", "deploy.example.test", "-mac"));
        for (SpecData s : specs()) {
            for (Mode m : modes) {
                int hostPort = 19000 + (int) (s.taskId() % 100);
                for (boolean create : new boolean[] {false, true}) {
                    String fn = create ? "buildCreateArgs" : "buildRunArgs";
                    List<String> args = create
                            ? LocalDockerTarget.buildCreateArgs(s.spec(), hostPort, m.publicMode(), m.network(), m.baseDomain(), m.suffix())
                            : LocalDockerTarget.buildRunArgs(s.spec(), hostPort, m.publicMode(), m.network(), m.baseDomain(), m.suffix());
                    specCase(c, fn, s.name() + "/" + m.name(), s).num("hostPort", hostPort).bool("publicMode", m.publicMode())
                            .str("network", m.network()).str("baseDomain", m.baseDomain()).str("slugSuffix", m.suffix())
                            .outList(args);
                }
            }
        }
        // docker cp 인자 - 구분자는 입력으로 받아 두 OS 모양을 모두 적는다(Path 변형은 같은 본체를 부른다)
        record Copy(String name, String dir, String sep) {}
        List<Copy> copies = List.of(
                new Copy("unix", "/home/worker/deploy-override/task-54", "/"),
                new Copy("windows", "C:\\Users\\worker\\deploy-override\\task-54", "\\"),
                new Copy("unix-root", "/", "/"),
                new Copy("windows-drive-root", "C:\\", "\\"),
                new Copy("path-with-spaces-unix", "/srv/my overrides/task-1", "/"),
                new Copy("path-with-spaces-windows", "C:\\Program Files\\overrides\\task-1", "\\"),
                new Copy("korean-path", "/srv/배포/task-3", "/"));
        for (Copy k : copies) {
            c.add("buildCopyArgs", k.name()).str("overrideDirAbsolute", k.dir()).str("separator", k.sep()).str("containerName", "netis-task-54")
                    .outList(LocalDockerTarget.buildCopyArgs(k.dir(), k.sep(), "netis-task-54"));
        }
        // Path 변형이 이 PC에서 같은 본체와 일치하는지(구분자 = File.separator)
        Path here = tmp.resolve("ovr");
        assertThat((List<String>) ReflectionTestUtils.invokeMethod(LocalDockerTarget.class, "buildCopyArgs", here, "netis-task-54")).isEqualTo(
                LocalDockerTarget.buildCopyArgs(here.toAbsolutePath().toString(), File.separator, "netis-task-54"));

        assertThat(c.byName("buildCommand/env-and-labels-and-build-args").get(5).asText()).isEqualTo("netis-maker.task=54");
        assertThat(c.byName("buildRunArgs/minimal/public").toString()).contains("traefik.enable=true");
        assertThat(c.byName("buildCreateArgs/minimal/local").get(1).asText()).isEqualTo("create");
        check("docker-args.json", c, 70);
    }

    // ================= command-echo.json =================

    @Test
    void commandEchoCases() throws Exception {
        Cases c = new Cases();
        Map<String, List<String>> describes = new LinkedHashMap<>();
        describes.put("plain-command", List.of("docker", "ps", "-a"));
        describes.put("empty-list", List.of());
        describes.put("dash-e-separate-value", List.of("docker", "run", "-e", "DB_PASSWORD=fake-password-123", "img"));
        describes.put("dash-dash-env-separate-value", List.of("docker", "run", "--env", "DB_PASSWORD=fake-password-123", "img"));
        describes.put("dash-dash-env-equals-joined", List.of("docker", "run", "--env=DB_PASSWORD=fake-password-123", "img"));
        describes.put("dash-e-glued", List.of("docker", "run", "-eDB_PASSWORD=fake-password-123", "img"));
        describes.put("several-env-flags", List.of("docker", "run", "-e", "A=1", "-e", "B=2", "--env", "C=3", "--env=D=4", "-eE=5", "img"));
        describes.put("value-contains-equals", List.of("docker", "run", "-e", "K=a=b=c", "img"));
        describes.put("empty-value", List.of("docker", "run", "-e", "K=", "img"));
        describes.put("no-equals-keeps-argument", List.of("docker", "run", "-e", "NOEQ", "img"));
        describes.put("dash-dash-env-no-equals", List.of("docker", "run", "--env", "NOEQ", "img"));
        describes.put("dash-dash-env-equals-without-assignment", List.of("docker", "run", "--env=NOEQ", "img"));
        describes.put("dash-e-last-argument", List.of("docker", "run", "-e"));
        describes.put("glued-with-equals-at-index-2-is-left-alone", List.of("docker", "run", "-e=1", "img"));
        describes.put("glued-without-equals-is-left-alone", List.of("docker", "run", "-ex", "img"));
        describes.put("long-option-starting-with-dash-e", List.of("docker", "run", "-environment=secret", "img"));
        describes.put("dash-e-followed-by-dash-e-leaks-the-assignment", List.of("docker", "run", "-e", "-e", "SECRET=leaks", "img"));
        describes.put("assignment-starting-with-equals", List.of("docker", "run", "-e", "=x", "img"));
        describes.put("unicode-key-and-value", List.of("docker", "run", "-e", "비밀=값 \ud83d\ude00", "img"));
        describes.put("value-is-a-git-url-with-credentials", List.of("docker", "run", "-e", "REPO=https://oauth2:tok@host.example.test/x.git", "img"));
        describes.put("git-url-argument", List.of("git", "clone", "https://oauth2:tok@host.example.test/x.git", "dir"));
        describes.put("git-url-and-env", List.of("git", "-e", "A=https://u:p@h/x", "http://user:pw@h2:8080/y"));
        describes.put("other-flags-untouched", List.of("docker", "run", "-d", "-p", "19000:8080", "-v", "/a:/b", "--name", "n"));
        describes.put("argument-with-space-is-joined-plainly", List.of("sh", "-c", "echo hi there"));
        describes.put("uppercase-dash-E-is-not-an-env-flag", List.of("docker", "run", "-E", "A=1"));
        describes.put("dash-dash-env-then-env-equals", List.of("docker", "run", "--env", "--env=A=1", "img"));
        for (var e : describes.entrySet()) {
            c.add("describe", e.getKey()).list("command", e.getValue()).out(ProcessRunner.describe(e.getValue()));
        }

        // 배포 로그용 run/create 되비침(LocalDockerTarget.buildRunEcho) - 항상 -e 값은 •••
        record Mode(String name, boolean publicMode, boolean withOverride, String network, String baseDomain, String suffix) {}
        List<Mode> modes = List.of(
                new Mode("run-local", false, false, "netis-deploy", "apps.example.test", ""),
                new Mode("create-local", false, true, "netis-deploy", "apps.example.test", ""),
                new Mode("run-public", true, false, "netis-deploy", "apps.example.test", ""),
                new Mode("create-public-with-suffix", true, true, "netis-deploy", "apps.example.test", "-win"));
        for (SpecData s : specs()) {
            for (Mode m : modes) {
                int hostPort = 19000 + (int) (s.taskId() % 100);
                specCase(c, "buildRunEcho", s.name() + "/" + m.name(), s).num("hostPort", hostPort).bool("publicMode", m.publicMode())
                        .bool("withOverride", m.withOverride()).str("network", m.network()).str("baseDomain", m.baseDomain())
                        .str("slugSuffix", m.suffix())
                        .out(LocalDockerTarget.buildRunEcho(s.spec(), hostPort, m.publicMode(), m.network(), m.baseDomain(), m.suffix(), m.withOverride()));
            }
        }
        // 되비침에는 env 값이 한 글자도 나오지 않는다
        for (JsonNode n : c.arr) {
            if (n.get("name").asText().startsWith("buildRunEcho/env-and-labels")) {
                assertThat(n.get("expected").asText()).doesNotContain("fake-password-123").contains("-e DB_PASSWORD=•••");
            }
        }
        assertThat(c.byName("describe/dash-e-followed-by-dash-e-leaks-the-assignment").asText()).contains("SECRET=leaks");
        assertThat(c.byName("describe/dash-e-separate-value").asText()).isEqualTo("docker run -e DB_PASSWORD=••• img");
        check("command-echo.json", c, 45);
    }

    // ================= ports.json =================

    @Test
    void portsCases() throws Exception {
        Cases c = new Cases();
        // 원격 데몬 변형만(OS bind 시험 없음) - 이 PC의 포트 상태에 의존하지 않는다
        record Alloc(String name, int from, int to, Set<Integer> inUse) {}
        List<Alloc> allocs = List.of(
                new Alloc("first-port-free", 19000, 19099, Set.of()),
                new Alloc("skips-contiguous-in-use", 19000, 19099, Set.of(19000, 19001, 19002)),
                new Alloc("skips-to-the-gap", 19000, 19099, Set.of(19000, 19001, 19003)),
                new Alloc("in-use-outside-range-is-ignored", 19000, 19099, Set.of(18999, 19100, 80)),
                new Alloc("last-port-of-range", 19000, 19002, Set.of(19000, 19001)),
                new Alloc("single-port-range-free", 19005, 19005, Set.of()),
                new Alloc("single-port-range-used", 19005, 19005, Set.of(19005)),
                new Alloc("range-exhausted", 19000, 19002, Set.of(19000, 19001, 19002)),
                new Alloc("range-exhausted-with-extra-in-use", 19000, 19001, Set.of(19000, 19001, 19002, 20000)),
                new Alloc("empty-range-from-greater-than-to", 19010, 19000, Set.of()),
                new Alloc("full-default-range-exhausted-but-one", 19000, 19099, rangeExcept(19000, 19099, 19098)),
                new Alloc("high-ports", 65534, 65535, Set.of(65534)),
                new Alloc("low-ports-zero-is-allowed", 0, 2, Set.of(0)));
        for (Alloc a : allocs) {
            Case k = c.add("allocateFor", a.name()).num("from", a.from()).num("to", a.to()).ints("inUse", a.inUse()).bool("remoteDaemon", true);
            try {
                k.out(PortAllocator.allocateFor(a.from(), a.to(), a.inUse(), true));
            } catch (IllegalStateException e) {
                k.outError(e);
            }
        }

        // docker ps --format {{.Ports}} 출력 해석
        Map<String, String> ps = new LinkedHashMap<>();
        ps.put("empty", "");
        ps.put("single-container-ipv4-and-ipv6", "0.0.0.0:19000->8080/tcp, :::19000->8080/tcp\n");
        ps.put("several-lines", "0.0.0.0:19000->8080/tcp\n\n0.0.0.0:19001->80/tcp, 0.0.0.0:19002->81/tcp\n");
        ps.put("exposed-only-has-no-arrow", "8080/tcp\n");
        ps.put("range-publication-is-partially-seen", "0.0.0.0:19000-19002->8080-8082/tcp\n");
        ps.put("ipv6-bracket-form", "[::]:19010->80/tcp\n");
        ps.put("specific-host-address", "127.0.0.1:19020->80/tcp\n");
        ps.put("duplicates-collapse", "0.0.0.0:19000->80/tcp, :::19000->80/tcp\n0.0.0.0:19000->80/tcp\n");
        ps.put("crlf-lines", "0.0.0.0:19030->80/tcp\r\n0.0.0.0:19031->80/tcp\r\n");
        ps.put("lone-cr-and-nel-separators", "0.0.0.0:19040->80/tcp\r0.0.0.0:19041->80/tcp\u00850.0.0.0:19042->80/tcp");
        ps.put("leading-zero-digits", "0.0.0.0:019050->80/tcp\n");
        ps.put("fullwidth-digits-are-not-ascii-digits", "0.0.0.0:\uff11\uff19\uff10\uff15\uff10->80/tcp\n");
        ps.put("udp-and-tcp", "0.0.0.0:19060->53/udp, 0.0.0.0:19061->53/tcp\n");
        ps.put("garbage-text", "Up 5 minutes (healthy)\n");
        ps.put("whitespace-before-port", "0.0.0.0: 19070->80/tcp\n");
        for (var e : ps.entrySet()) {
            c.add("parsePublishedPorts", e.getKey()).str("output", e.getValue())
                    .out(api.valueToTree(new TreeSet<>(LocalDockerTarget.parsePublishedPorts(e.getValue()))));
        }

        // 포트 범위 설정 해석(WorkerProperties.Deploy.portFrom/portTo - 배포 때 from → to 순서로 읽는다)
        Map<String, String> ranges = new LinkedHashMap<>();
        ranges.put("default-range", "19000-19099");
        ranges.put("spaces-around-parts", " 19000 - 19099 ");
        ranges.put("single-value-range", "19000-19000");
        ranges.put("no-dash", "19000");
        ranges.put("trailing-dash", "19000-");
        ranges.put("leading-dash", "-19000");
        ranges.put("three-parts-uses-first-two", "19000-19010-19020");
        ranges.put("not-numbers", "abc-def");
        ranges.put("second-not-a-number", "19000-xyz");
        ranges.put("en-dash", "19000\u201319099");
        ranges.put("plus-signs", "+19000-+19001");
        ranges.put("fullwidth-digits-are-accepted", "\uff11\uff19\uff10\uff10\uff10-\uff11\uff19\uff10\uff10\uff11");
        ranges.put("too-big-for-int", "19000-99999999999");
        ranges.put("reversed", "19099-19000");
        ranges.put("empty-uses-default", "");
        ranges.put("blank-uses-default", "   ");
        ranges.put("null-uses-default", null);
        for (var e : ranges.entrySet()) {
            Case k = c.add("portRange", e.getKey()).str("portRange", e.getValue());
            WorkerProperties.Deploy d = new WorkerProperties.Deploy(null, e.getValue(), 0, null, null, null, null, 0, 0, null, null, 0, 0, 0, null, 0, null);
            ObjectNode out = api.createObjectNode();
            try {
                int from = d.portFrom();
                int to = d.portTo();
                out.put("from", from);
                out.put("to", to);
            } catch (RuntimeException ex) {
                out.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            k.out(out);
        }

        // 원격 데몬 판정(DOCKER_HOST)·원격 설정 경고
        Map<String, String> hosts = new LinkedHashMap<>();
        hosts.put("unset", null);
        hosts.put("empty", "");
        hosts.put("blank", "   ");
        hosts.put("windows-named-pipe", "npipe:////./pipe/docker_engine");
        hosts.put("unix-socket", "unix:///var/run/docker.sock");
        hosts.put("uppercase-scheme-is-lowered", "NPIPE:////./pipe/docker_engine");
        hosts.put("surrounding-spaces-are-trimmed", "  unix:///var/run/docker.sock  ");
        hosts.put("ssh", "ssh://worker@docker-host.example.test");
        hosts.put("tcp", "tcp://docker-host.example.test:2375");
        hosts.put("fd-is-treated-as-remote", "fd://");
        hosts.put("bare-path-is-treated-as-remote", "/var/run/docker.sock");
        for (var e : hosts.entrySet()) {
            c.add("isRemoteDaemon", e.getKey()).str("dockerHost", e.getValue()).out(LocalDockerTarget.isRemoteDaemon(e.getValue()));
        }
        record Warn(String name, boolean remote, String publicHost) {}
        List<Warn> warns = new ArrayList<>(List.of(
                new Warn("local-daemon-never-warns", false, "localhost"),
                new Warn("remote-with-real-host", true, "docker-host.example.test"),
                new Warn("remote-with-localhost", true, "localhost"),
                new Warn("remote-with-uppercase-localhost", true, "LOCALHOST"),
                new Warn("remote-with-loopback-v4", true, "127.0.0.1"),
                new Warn("remote-with-127-prefix-name", true, "127.example.test"),
                new Warn("remote-with-loopback-v6", true, "::1"),
                new Warn("remote-with-bracketed-v6-is-not-detected", true, "[::1]"),
                new Warn("remote-with-spaces-around-loopback", true, "  127.0.0.1  "),
                new Warn("remote-with-empty-host", true, ""),
                new Warn("remote-with-blank-host", true, "   "),
                new Warn("remote-with-lan-address", true, "192.0.2.10"),
                new Warn("remote-with-zero-address", true, "0.0.0.0")));
        warns.add(new Warn("remote-with-null-host", true, null));
        for (Warn w : warns) {
            c.add("remoteConfigWarning", w.name()).bool("remoteDaemon", w.remote()).str("publicHost", w.publicHost())
                    .out(LocalDockerTarget.remoteConfigWarning(w.remote(), w.publicHost()));
        }

        assertThat(c.byName("allocateFor/range-exhausted").get("error").asText()).isEqualTo("사용 가능한 포트가 범위에 없음: 19000-19002");
        assertThat(c.byName("allocateFor/skips-to-the-gap").asInt()).isEqualTo(19002);
        assertThat(c.byName("parsePublishedPorts/range-publication-is-partially-seen")).isEmpty();
        assertThat(c.byName("portRange/fullwidth-digits-are-accepted").get("from").asInt()).isEqualTo(19000);
        assertThat(c.byName("portRange/no-dash").get("error").asText()).startsWith("ArrayIndexOutOfBoundsException");
        check("ports.json", c, 70);
    }

    private static Set<Integer> rangeExcept(int from, int to, int free) {
        Set<Integer> s = new HashSet<>();
        for (int p = from; p <= to; p++) if (p != free) s.add(p);
        return s;
    }

    // ================= readiness.json =================

    @Test
    void readinessCases() throws Exception {
        Cases c = new Cases();
        @SuppressWarnings("unchecked")
        List<String> markers = (List<String>) ReflectionTestUtils.getField(LocalDockerTarget.class, "STARTUP_FAILURE_MARKERS");
        assertThat(markers).isNotNull().isNotEmpty();

        // ---- judgeReadiness: HTTP 코드 + (404일 때만 읽는) 로그
        record Judge(String name, int code, String logs) {}
        List<Judge> judges = new ArrayList<>();
        judges.add(new Judge("no-response-minus-one", -1, "One or more listeners failed to start"));
        judges.add(new Judge("no-response-zero", 0, null));
        judges.add(new Judge("ok-200", 200, "APPLICATION FAILED TO START"));
        judges.add(new Judge("redirect-302", 302, null));
        judges.add(new Judge("unauthorized-401", 401, "Context initialization failed"));
        judges.add(new Judge("server-error-500", 500, "APPLICATION FAILED TO START"));
        judges.add(new Judge("not-found-clean-logs", 404, "Server startup in 1234 ms"));
        judges.add(new Judge("not-found-empty-logs", 404, ""));
        judges.add(new Judge("not-found-null-logs", 404, null));
        judges.add(new Judge("not-found-marker-in-lowercase-is-not-a-match", 404, "application failed to start"));
        for (String m : markers) {
            judges.add(new Judge("not-found-with-marker/" + m, 404, "INFO boot\nSEVERE: " + m + "\nmore lines\n"));
        }
        judges.add(new Judge("not-found-marker-on-crlf-lines", 404, "a\r\nContext initialization failed\r\nb\r\n"));
        for (Judge j : judges) {
            AtomicInteger reads = new AtomicInteger();
            LocalDockerTarget.Readiness verdict = LocalDockerTarget.judgeReadiness(j.code(), () -> {
                reads.incrementAndGet();
                return j.logs();
            });
            ObjectNode out = api.createObjectNode();
            out.put("verdict", verdict.name());
            out.put("logsRead", reads.get() > 0);
            c.add("judgeReadiness", j.name()).num("httpStatus", j.code()).str("logs", j.logs()).out(out);
            assertThat(reads.get()).as(j.name() + " 로그 조회 횟수").isLessThanOrEqualTo(1);
        }

        // ---- startupFailureMarker: 목록 순서로 처음 맞는 것(로그 안 위치와 무관)
        Map<String, String> logs = new LinkedHashMap<>();
        logs.put("null", null);
        logs.put("empty", "");
        logs.put("clean", "Server startup in 1234 ms\n");
        for (String m : markers) logs.put("only/" + m, "xx " + m + " yy");
        logs.put("two-markers-list-order-wins-not-text-order",
                "APPLICATION FAILED TO START\nOne or more Filters failed to start\nContext initialization failed\n");
        logs.put("partial-marker", "One or more listeners failed");
        logs.put("marker-split-across-lines", "One or more listeners\nfailed to start");
        logs.put("marker-in-lowercase", "context initialization failed");
        logs.put("marker-with-extra-spaces", "Context  initialization failed");
        for (var e : logs.entrySet()) {
            c.add("startupFailureMarker", e.getKey()).str("logs", e.getValue()).out(LocalDockerTarget.startupFailureMarker(e.getValue()));
        }

        // ---- classifyManifestInspect
        record Manifest(String name, int exit, String output) {}
        List<Manifest> manifests = new ArrayList<>(List.of(
                new Manifest("exit-zero-is-present", 0, "{\"schemaVersion\":2}"),
                new Manifest("exit-zero-with-no-such-manifest-text-is-present", 0, "no such manifest"),
                new Manifest("missing-tag", 1, "no such manifest: docker.io/library/tomcat:7.0.109-jre8"),
                new Manifest("missing-tag-uppercase", 1, "ERROR: No Such Manifest"),
                new Manifest("missing-tag-mid-text", 1, "Error response from daemon: manifest unknown\nno such manifest: x:1\n"),
                new Manifest("access-denied-is-unknown", 1, "denied: requested access to the resource is denied"),
                new Manifest("not-found-wording-is-unknown", 1, "manifest unknown: manifest unknown"),
                new Manifest("network-error-is-unknown", 1, "dial tcp: lookup registry.example.test: no such host"),
                new Manifest("empty-output-is-unknown", 1, ""),
                new Manifest("null-output-is-unknown", 1, null),
                new Manifest("negative-exit", -1, "no such manifest"),
                new Manifest("large-exit", 125, "no such manifest"),
                new Manifest("no-such-manifest-with-extra-spaces-is-unknown", 1, "no such  manifest")));
        for (Manifest m : manifests) {
            c.add("classifyManifestInspect", m.name()).num("exitCode", m.exit()).str("output", m.output())
                    .out(LocalDockerTarget.classifyManifestInspect(m.exit(), m.output()).name());
        }

        // ---- 컨테이너 상태 줄: docker inspect -f '{{.State.Running}} {{.State.ExitCode}}'
        record State(String name, int exit, String stdout) {}
        List<State> states = List.of(
                new State("running-exit-zero", 0, "true 0\n"),
                new State("stopped-exit-137", 0, "false 137\n"),
                new State("stopped-exit-1-crlf", 0, "false 1\r\n"),
                new State("running-without-exit-code", 0, "true"),
                new State("empty-stdout", 0, ""),
                new State("blank-stdout", 0, "  \n"),
                new State("exit-code-not-a-number", 0, "false abc"),
                new State("extra-tokens-ignored", 0, "true 0 extra tokens"),
                new State("double-space-between", 0, "true   42"),
                new State("tab-between", 0, "false\t2"),
                new State("leading-whitespace", 0, "  true 0"),
                new State("uppercase-true-is-not-running", 0, "TRUE 0"),
                new State("plus-sign-exit", 0, "false +5"),
                new State("negative-exit", 0, "false -1"),
                new State("fullwidth-digit-exit-is-accepted", 0, "false \uff19"),
                new State("exit-code-overflow", 0, "false 99999999999"),
                new State("nbsp-is-not-a-separator", 0, "true\u00a00"),
                new State("docker-failed-exit-one", 1, "true 0"),
                new State("docker-failed-with-message", 125, "Error: No such object: netis-task-1"));
        for (State s : states) {
            ObjectNode out = api.createObjectNode();
            LocalDockerTarget.ContainerState st = LocalDockerTarget.parseContainerState(s.exit(), s.stdout());
            out.put("running", st.running());
            out.put("exitCode", st.exitCode());
            c.add("parseContainerState", s.name()).num("dockerExitCode", s.exit()).str("stdout", s.stdout()).out(out);
        }

        // ---- 컨테이너 존재/실행 상태: docker inspect -f '{{.State.Running}}|{{.State.Restarting}}'
        List<State> statuses = new ArrayList<>(List.of(
                new State("running", 0, "true|false\n"),
                new State("restarting-counts-as-running", 0, "false|true\n"),
                new State("running-and-restarting", 0, "true|true"),
                new State("stopped", 0, "false|false\n"),
                new State("only-first-field", 0, "true"),
                new State("only-first-field-false", 0, "false"),
                new State("empty-stdout", 0, ""),
                new State("space-separated-is-not-a-pair", 0, "true false"),
                new State("uppercase", 0, "TRUE|FALSE"),
                new State("trailing-pipe", 0, "false|false|"),
                new State("daemon-down-is-unknown", 1, "Cannot connect to the Docker daemon at unix:///var/run/docker.sock"),
                new State("no-such-object-is-stopped", 1, "Error: No such object: netis-task-1"),
                new State("no-such-uppercase-is-stopped", 1, "ERROR: NO SUCH CONTAINER"),
                new State("failure-with-empty-output-is-unknown", 1, ""),
                new State("failure-with-null-output-is-unknown", 1, null)));
        for (State s : statuses) {
            c.add("classifyStatus", s.name()).num("dockerExitCode", s.exit()).str("stdout", s.stdout())
                    .out(LocalDockerTarget.classifyStatus(s.exit(), s.stdout()).name());
        }

        assertThat(c.byName("judgeReadiness/not-found-null-logs").get("verdict").asText()).isEqualTo("READY");
        assertThat(c.byName("judgeReadiness/ok-200").get("logsRead").asBoolean()).isFalse();
        assertThat(c.byName("judgeReadiness/not-found-with-marker/" + markers.get(0)).get("verdict").asText()).isEqualTo("APP_FAILED");
        assertThat(c.byName("startupFailureMarker/two-markers-list-order-wins-not-text-order").asText()).isEqualTo("One or more Filters failed to start");
        assertThat(c.byName("parseContainerState/fullwidth-digit-exit-is-accepted").get("exitCode").asInt()).isEqualTo(9);
        assertThat(c.byName("classifyStatus/daemon-down-is-unknown").asText()).isEqualTo("UNKNOWN");
        check("readiness.json", c, 75);
    }

    // ================= public-route.json =================

    @Test
    void publicRouteCases() throws Exception {
        Cases c = new Cases();
        long[] ids = {0, 1, 7, 54, 123456789012L, Long.MAX_VALUE};
        String[] suffixes = {"", "-win", "-mac", null};
        for (long id : ids) {
            for (String sfx : suffixes) {
                String tag = id + "/" + (sfx == null ? "null-suffix" : sfx.isEmpty() ? "no-suffix" : sfx);
                c.add("slug", tag).num("taskId", id).str("suffix", sfx).out(PublicRoute.slug(id, sfx));
            }
        }
        c.add("slug", "single-argument-form").num("taskId", 9).str("suffix", "").out(PublicRoute.slug(9));
        c.add("slug", "negative-id").num("taskId", -3).str("suffix", "").out(PublicRoute.slug(-3, ""));

        String[] domains = {"apps.example.test", "deploy.example.test", "a.b.c.example.test"};
        for (String d : domains) {
            for (String sfx : new String[] {"", "-win"}) {
                c.add("hostname", d + "/" + (sfx.isEmpty() ? "no-suffix" : sfx)).num("taskId", 54).str("baseDomain", d).str("suffix", sfx)
                        .out(PublicRoute.hostname(54, d, sfx));
                c.add("publicUrl", d + "/" + (sfx.isEmpty() ? "no-suffix" : sfx)).num("taskId", 54).str("baseDomain", d).str("suffix", sfx)
                        .out(PublicRoute.publicUrl(54, d, sfx));
                c.add("dockerLabels", d + "/" + (sfx.isEmpty() ? "no-suffix" : sfx)).num("taskId", 54).num("containerPort", 8080)
                        .str("baseDomain", d).str("suffix", sfx).outList(PublicRoute.dockerLabels(54, 8080, d, sfx));
            }
        }
        c.add("publicUrl", "two-argument-form").num("taskId", 5).str("baseDomain", "apps.example.test").str("suffix", "")
                .out(PublicRoute.publicUrl(5, "apps.example.test"));
        c.add("dockerLabels", "three-argument-form-high-port").num("taskId", 5).num("containerPort", 65535)
                .str("baseDomain", "apps.example.test").str("suffix", "").outList(PublicRoute.dockerLabels(5, 65535, "apps.example.test"));
        c.add("dockerLabels", "null-suffix-is-no-suffix").num("taskId", 6).num("containerPort", 80)
                .str("baseDomain", "apps.example.test").str("suffix", null).outList(PublicRoute.dockerLabels(6, 80, "apps.example.test", null));

        // ---- taskIdOf: 호스트 이름 되읽기 - 형식이 정확히 맞을 때만
        record Back(String name, String host, String domain, String suffix) {}
        String dom = "apps.example.test";
        List<Back> backs = List.of(
                new Back("plain", "task-54.apps.example.test", dom, ""),
                new Back("with-suffix", "task-54-win.apps.example.test", dom, "-win"),
                new Back("suffix-expected-but-missing", "task-54.apps.example.test", dom, "-win"),
                new Back("suffix-present-but-not-expected", "task-54-win.apps.example.test", dom, ""),
                new Back("null-suffix-means-none", "task-54.apps.example.test", dom, null),
                new Back("uppercase-host-is-lowered", "TASK-54.APPS.EXAMPLE.TEST", dom, ""),
                new Back("uppercase-suffix-config-never-matches", "task-54-win.apps.example.test", dom, "-WIN"),
                new Back("uppercase-domain-config-never-matches", "task-54.apps.example.test", "APPS.EXAMPLE.TEST", ""),
                new Back("surrounding-spaces-trimmed", "  task-54.apps.example.test  ", dom, ""),
                new Back("surrounding-control-chars-trimmed", "\u0001task-54.apps.example.test\n", dom, ""),
                new Back("nbsp-around-is-not-trimmed", "\u00a0task-54.apps.example.test", dom, ""),
                new Back("leading-zeros", "task-007.apps.example.test", dom, ""),
                new Back("eighteen-digits", "task-999999999999999999.apps.example.test", dom, ""),
                new Back("nineteen-digits-do-not-match", "task-1000000000000000000.apps.example.test", dom, ""),
                new Back("one-digit", "task-0.apps.example.test", dom, ""),
                new Back("no-digits", "task-.apps.example.test", dom, ""),
                new Back("letters-after-digits", "task-54a.apps.example.test", dom, ""),
                new Back("fullwidth-digits-do-not-match", "task-\uff15\uff14.apps.example.test", dom, ""),
                new Back("other-record-auth-win", "auth-win.apps.example.test", dom, "-win"),
                new Back("other-prefix", "mytask-54.apps.example.test", dom, ""),
                new Back("extra-label-before", "x.task-54.apps.example.test", dom, ""),
                new Back("different-domain", "task-54.other.example.test", dom, ""),
                new Back("parent-domain-only", "task-54.example.test", dom, ""),
                new Back("subdomain-of-domain", "task-54.sub.apps.example.test", dom, ""),
                new Back("dot-in-domain-is-literal", "task-54.appsXexample.test", dom, ""),
                new Back("dot-in-suffix-is-literal", "task-54-aXb.apps.example.test", dom, "-a.b"),
                new Back("regex-chars-in-suffix-are-literal", "task-54-a+b.apps.example.test", dom, "-a+b"),
                new Back("trailing-dot", "task-54.apps.example.test.", dom, ""),
                new Back("no-domain-part", "task-54", dom, ""),
                new Back("empty-host", "", dom, ""),
                new Back("null-host", null, dom, ""),
                new Back("null-domain", "task-54.apps.example.test", null, ""),
                new Back("empty-domain", "task-54.", "", ""));
        for (Back b : backs) {
            var r = PublicRoute.taskIdOf(b.host(), b.domain(), b.suffix());
            Case k = c.add("taskIdOf", b.name()).str("hostname", b.host()).str("baseDomain", b.domain()).str("suffix", b.suffix());
            if (r.isPresent()) k.out(r.getAsLong());
            else k.out((String) null);
        }
        // 설정값 baseDomain은 소문자로 맞춘다(WorkerProperties.PublicAccess) - taskIdOf가 호스트를 소문자로 비교하므로
        WorkerProperties.Deploy.PublicAccess pa = new WorkerProperties.Deploy.PublicAccess(true, "Apps.Example.TEST", null, null, null);
        c.add("publicAccessBaseDomain", "configured-uppercase-is-lowered").str("configured", "Apps.Example.TEST").out(pa.baseDomain());
        assertThat(pa.baseDomain()).isEqualTo("apps.example.test");

        assertThat(c.byName("taskIdOf/leading-zeros").asLong()).isEqualTo(7);
        assertThat(c.byName("taskIdOf/eighteen-digits").asLong()).isEqualTo(999999999999999999L);
        assertThat(c.byName("taskIdOf/nineteen-digits-do-not-match").isNull()).isTrue();
        assertThat(c.byName("taskIdOf/uppercase-host-is-lowered").asLong()).isEqualTo(54);
        assertThat(c.byName("taskIdOf/uppercase-domain-config-never-matches").isNull()).isTrue();
        assertThat(c.byName("dockerLabels/apps.example.test/-win").get(1).asText())
                .isEqualTo("traefik.http.routers.task-54-win.rule=Host(`task-54-win.apps.example.test`)");
        check("public-route.json", c, 70);
    }

    // ================= prebuild.json =================

    /** 입력의 files 목록 [{path, size}] - 끝이 '/'면 폴더. */
    private record Entry(String path, int size) {
        static Entry file(String path) {
            return new Entry(path, 1);
        }

        static Entry file(String path, int size) {
            return new Entry(path, size);
        }

        static Entry dir(String path) {
            return new Entry(path.endsWith("/") ? path : path + "/", 0);
        }
    }

    private static List<Entry> files(String... paths) {
        List<Entry> l = new ArrayList<>();
        for (String p : paths) l.add(p.endsWith("/") ? Entry.dir(p) : Entry.file(p));
        return l;
    }

    private JsonNode layoutNode(List<Entry> layout) {
        ArrayNode a = api.createArrayNode();
        for (Entry e : layout) {
            ObjectNode o = a.addObject().put("path", e.path());
            if (!e.path().endsWith("/")) o.put("size", e.size());
        }
        return a;
    }

    /** 사례마다 새 임시 폴더에 레이아웃을 만든다. */
    private Path build(List<Entry> layout) throws IOException {
        Path root = Files.createTempDirectory(tmp, "wt");
        for (Entry e : layout) {
            Path p = root.resolve(e.path());
            if (e.path().endsWith("/")) {
                Files.createDirectories(p);
            } else {
                Files.createDirectories(p.getParent());
                Files.write(p, new byte[e.size()]);
            }
        }
        return root;
    }

    @Test
    void prebuildCases() throws Exception {
        Cases c = new Cases();

        // ---- toolchainEnv
        record Tc(String name, String home, String path, String current, String sep) {}
        List<Tc> tcs = List.of(
                new Tc("windows-style", "C:\\tools\\jdk8", "C:\\tools\\maven\\bin;D:\\extra", "C:\\Windows\\System32;C:\\Windows", ";"),
                new Tc("windows-trailing-backslash-home", "C:\\tools\\jdk8\\", "C:\\tools\\maven\\bin", "C:\\Windows", ";"),
                new Tc("windows-several-trailing-separators", "C:\\tools\\jdk8\\\\//", null, "C:\\Windows", ";"),
                new Tc("windows-drive-letter-not-split", "C:\\jdk", "C:\\a;;  ;D:\\b ", "C:\\Windows", ";"),
                new Tc("windows-unc-home", "\\\\server\\share\\jdk", "", "C:\\Windows", ";"),
                new Tc("windows-forward-slash-home", "C:/tools/jdk8", "C:/tools/maven/bin", "C:\\Windows", ";"),
                new Tc("mixed-separators-home-uses-forward-slash", "C:\\tools/jdk8", null, "C:\\Windows", ";"),
                new Tc("unix-style", "/opt/jdk8", "/opt/maven/bin:/opt/extra", "/usr/bin:/bin", ":"),
                new Tc("unix-trailing-slash-home", "/opt/jdk8/", "/opt/maven/bin", "/usr/bin", ":"),
                new Tc("unix-root-home-keeps-the-slash", "/", null, "/usr/bin", ":"),
                new Tc("windows-style-root-backslash-home", "\\", null, "C:\\Windows", ";"),
                new Tc("home-with-surrounding-spaces", "  /opt/jdk8  ", " /opt/maven/bin ", "/usr/bin", ":"),
                new Tc("path-is-null", "/opt/jdk8", null, "/usr/bin", ":"),
                new Tc("path-is-blank-pieces-only", "/opt/jdk8", " : : ", "/usr/bin", ":"),
                new Tc("current-path-null", "/opt/jdk8", "/opt/maven/bin", null, ":"),
                new Tc("current-path-blank", "/opt/jdk8", "/opt/maven/bin", "   ", ":"),
                new Tc("unix-path-with-semicolon-is-not-split", "/opt/jdk8", "/a;b:/c", "/usr/bin", ":"),
                new Tc("regex-special-separator-is-literal", "/opt/jdk8", "/a|/b", "/usr/bin", "|"),
                new Tc("korean-path", "/opt/자바", "/opt/메이븐", "/usr/bin", ":"),
                new Tc("space-in-path", "C:\\Program Files\\Java\\jdk8", "C:\\Program Files\\Maven\\bin", "C:\\Windows", ";"));
        for (Tc t : tcs) {
            var env = DeployPrebuilder.toolchainEnv(new PrebuildProperties.Toolchain(t.home(), t.path()), t.current(), t.sep());
            ObjectNode out = api.createObjectNode();
            env.forEach(out::put);
            assertThat(new ArrayList<>(env.keySet())).containsExactly("JAVA_HOME", "PATH");
            c.add("toolchainEnv", t.name()).str("javaHome", t.home()).str("path", t.path()).str("currentPath", t.current())
                    .str("pathSeparator", t.sep()).out(out);
        }

        // ---- shellCommand
        String[] commands = {"mvn -B package", "", "echo \"a b\" && exit 1", "\"C:\\tools\\where.exe\" \"cmd.exe\"", "a\nb", "echo 한글 \ud83d\ude00", "  padded  ", "x ^& y"};
        int i = 0;
        for (String cmd : commands) {
            for (boolean windows : new boolean[] {true, false}) {
                c.add("shellCommand", "command-" + (++i) + (windows ? "-windows" : "-unix")).str("command", cmd).bool("windows", windows)
                        .outList(DeployPrebuilder.shellCommand(cmd, windows));
            }
        }

        // ---- timeoutReason
        record Dur(String name, long seconds, long millis) {}
        for (Dur d : List.of(
                new Dur("twenty-minutes", 1200, 0), new Dur("one-minute", 60, 0), new Dur("ninety-seconds", 90, 0),
                new Dur("thirty-seconds", 30, 0), new Dur("one-second", 1, 0), new Dur("zero", 0, 0),
                new Dur("one-hour", 3600, 0), new Dur("sixty-one-seconds", 61, 0), new Dur("two-hours", 7200, 0),
                new Dur("fractional-seconds-are-floored", 1, 999), new Dur("sub-second-floors-to-zero-minutes", 0, 500),
                new Dur("minute-plus-millis-is-whole-minute", 60, 500))) {
            Duration dur = Duration.ofSeconds(d.seconds()).plusMillis(d.millis());
            c.add("timeoutReason", d.name()).num("seconds", d.seconds()).num("millis", d.millis()).out(DeployPrebuilder.timeoutReason(dur));
        }

        // ---- 화면에 남기는 산출물 줄(크기 표기: %.1f MB, 반올림 HALF_UP)
        long[] sizes = {0, 1, 52428, 52429, 262144, 524288, 786432, 1048576, 1310720, 1572864, 5242880, 10485760 + 5242, 1099511627776L};
        for (long sz : sizes) {
            c.add("artifactStagedLine", "size-" + sz).str("sourceRelative", "target/app.war").num("sizeBytes", sz).str("fileName", "app.war")
                    .out(DeployPrebuilder.artifactStagedLine("target/app.war", sz, "app.war"));
        }
        c.add("artifactStagedLine", "korean-names").str("sourceRelative", "대상/앱.war").num("sizeBytes", 3145728).str("fileName", "앱.war")
                .out(DeployPrebuilder.artifactStagedLine("대상/앱.war", 3145728, "앱.war"));

        // ---- 출력 꼬리(tail 8000자) · 버퍼 상한
        Object[][] tails = {
                {"short", new Object[] {"hello\n", 1}},
                {"empty", new Object[] {"", 0}},
                {"exactly-8000", new Object[] {"0123456789", 800}},
                {"8001-cut-one", new Object[] {"0123456789", 800, "Z", 1}},
                {"20000-keeps-last-8000", new Object[] {"line-0123\n", 2000}},
                {"korean-8001", new Object[] {"가", 8001}},
        };
        for (Object[] t : tails) {
            Object[] parts = (Object[]) t[1];
            String text = expand(parts);
            StringBuilder sb = new StringBuilder(text);
            String result = DeployPrebuilder.tail(sb);
            c.add("tail8000", (String) t[0]).repeat("text", parts).out(summaryOrText(result));
        }
        record Bounded(String name, Object[] initial, String line) {}
        for (Bounded b : List.of(
                new Bounded("empty-buffer", new Object[] {"", 0}, "first line"),
                new Bounded("just-below-the-limit", new Object[] {"0123456789", 6399}, "abcdefgh"),
                new Bounded("exactly-at-the-limit", new Object[] {"0123456789", 6399}, "abcdefghi"),
                new Bounded("one-over-the-limit-trims-to-16000", new Object[] {"0123456789", 6399}, "abcdefghij"),
                new Bounded("far-over-the-limit", new Object[] {"0123456789", 6399}, "x".repeat(5000)),
                new Bounded("line-with-newline-inside", new Object[] {"a\n", 3}, "b\nc"))) {
            StringBuilder sb = new StringBuilder(expand(b.initial()));
            DeployPrebuilder.appendBounded(sb, b.line());
            c.add("appendBounded", b.name()).repeat("buffer", b.initial()).str("line", b.line()).out(summaryOrText(sb.toString()));
        }
        // 일반 tail(문자열 길이 단위 자르기) - DeployService.tail(s, max)와 LocalDockerTarget.tail·ProcessException의 같은 규칙
        record Cut(String name, String text, int max) {}
        for (Cut k : List.of(
                new Cut("shorter-than-max", "abc", 10), new Cut("exactly-max", "abcdef", 6), new Cut("one-over", "abcdefg", 6),
                new Cut("max-zero", "abc", 0), new Cut("max-zero-empty-text", "", 0), new Cut("korean", "가나다라마바사", 3),
                new Cut("newlines-kept", "a\nb\nc\nd\n", 5), new Cut("null-text", null, 5), new Cut("max-one", "xyz", 1))) {
            c.add("tailChars", k.name()).str("text", k.text()).num("max", k.max())
                    .out((String) ReflectionTestUtils.invokeMethod(DeployService.class, "tail", k.text(), k.max()));
        }

        // ---- 프롬프트 절 · Dockerfile이 스테이징 폴더를 쓰는지
        String[][] sections = {{"app.war", "target/*.war"}, {"hm-dash-1.0.war", "target\\hm-dash*.war"}, {"앱.war", "대상/*.war"}, {"", ""}, {"a b.jar", "build/libs/*.jar"}};
        int si = 0;
        for (String[] s : sections) {
            c.add("promptSection", "section-" + (++si)).str("stagedName", s[0]).str("artifactPattern", s[1])
                    .out(DeployPrebuilder.promptSection(s[0], s[1]));
        }
        Map<String, String> uses = new LinkedHashMap<>();
        uses.put("uses-stage-dir", "COPY .netis-prebuild/app.war /x\n");
        uses.put("uses-delivery-stage-dir", "COPY .netis-prebuild/artifact/ /opt/netis-artifact/\n");
        uses.put("mentions-neither", "FROM base:1\n");
        uses.put("mention-in-comment-still-counts", "# .netis-prebuild\n");
        uses.put("different-case-does-not-count", ".NETIS-PREBUILD/x");
        uses.put("backslash-form-does-not-count", "COPY .netis-prebuild\\app.war /x\n");
        uses.put("empty", "");
        for (var e : uses.entrySet()) {
            c.add("dockerfileUsesStage", e.getKey()).str("dockerfile", e.getValue()).out(DeployPrebuilder.dockerfileUsesStage(e.getValue()));
            c.add("dockerfileUsesDeliveryStage", e.getKey()).str("dockerfile", e.getValue()).out(DeployPrebuilder.dockerfileUsesDeliveryStage(e.getValue()));
        }
        c.add("dockerfileUsesStage", "null-input").str("dockerfile", null).out(false);
        c.add("dockerfileUsesDeliveryStage", "null-input").str("dockerfile", null).out(false);

        // ---- resolveArtifact: 레이아웃(임시 폴더에 만들 파일 목록)과 카탈로그 산출물 패턴 → 고른 상대 경로 | 오류 문구
        record Art(String name, List<Entry> layout, String pattern) {}
        List<Art> arts = new ArrayList<>();
        arts.add(new Art("exact-path", files("target/app.war", "target/other.txt"), "target/app.war"));
        arts.add(new Art("star-single-match", files("target/app-1.0.war", "target/app-1.0.war.original", "target/x.jar"), "target/*.war"));
        arts.add(new Art("star-two-matches-sorted", files("target/b.war", "target/a.war"), "target/*.war"));
        arts.add(new Art("uppercase-sorts-before-lowercase", files("target/B.war", "target/a.war"), "target/*.war"));
        arts.add(new Art("five-matches-listed-fully", files("t/1.war", "t/2.war", "t/3.war", "t/4.war", "t/5.war"), "t/*.war"));
        arts.add(new Art("six-matches-listed-with-ellipsis", files("t/1.war", "t/2.war", "t/3.war", "t/4.war", "t/5.war", "t/6.war"), "t/*.war"));
        arts.add(new Art("no-match", files("target/app.jar"), "target/*.war"));
        arts.add(new Art("directory-and-file-both-match-picks-the-file", files("target/app/", "target/app.war"), "target/app*"));
        arts.add(new Art("only-a-directory-matches", files("target/hm-dash/"), "target/hm-dash"));
        arts.add(new Art("only-directories-match-star", files("target/a/", "target/b/"), "target/*"));
        arts.add(new Art("backslash-pattern", files("target/app.war"), "target\\*.war"));
        arts.add(new Art("pattern-is-trimmed", files("target/app.war"), "  target/*.war \t"));
        arts.add(new Art("parent-missing", files("other/app.war"), "target/*.war"));
        arts.add(new Art("parent-is-a-file", files("target"), "target/*.war"));
        arts.add(new Art("empty-pattern", files("a.war"), ""));
        arts.add(new Art("blank-pattern", files("a.war"), "   "));
        arts.add(new Art("trailing-slash", files("target/a.war"), "target/"));
        arts.add(new Art("root-level-glob", files("a.war", "sub/b.war"), "*.war"));
        arts.add(new Art("dot-slash-prefix", files("target/a.war"), "./target/a.war"));
        arts.add(new Art("dotdot-inside-stays-inside", files("target/a.war"), "target/../target/a.war"));
        arts.add(new Art("dotdot-escapes-the-root", files("a.war"), "../a.war"));
        arts.add(new Art("absolute-parent-is-outside", files("a.war"), "/abs/dir/a.war"));
        arts.add(new Art("question-mark-glob", files("t/a1.war", "t/a22.war"), "t/a?.war"));
        arts.add(new Art("character-class-glob", files("t/a.war", "t/b.war", "t/c.war"), "t/[ab].war"));
        arts.add(new Art("negated-class-glob", files("t/a.war", "t/b.war"), "t/[!a].war"));
        arts.add(new Art("range-class-glob", files("t/a.war", "t/m.war"), "t/[a-c].war"));
        arts.add(new Art("brace-alternation-glob", files("t/a.war", "t/a.jar", "t/a.zip"), "t/a.{war,jar}"));
        arts.add(new Art("brace-alternation-one-match", files("t/a.war", "t/b.war"), "t/{a,x}.war"));
        arts.add(new Art("invalid-glob-unclosed-class", files("t/[x.war"), "t/[x.war"));
        arts.add(new Art("invalid-glob-unclosed-brace", files("t/a.war"), "t/{a.war"));
        arts.add(new Art("star-does-not-cross-dirs-in-parent", files("target/sub/a.war"), "target/*/a.war"));
        arts.add(new Art("glob-chars-in-parent-are-literal", files("tar/a.war"), "tar*/a.war"));
        arts.add(new Art("double-star-name-matches-any-file", files("t/a.war", "t/b.txt"), "t/**"));
        arts.add(new Art("hidden-file-matches-star", files("t/.hidden.war"), "t/*.war"));
        arts.add(new Art("space-in-name", files("t/my app.war"), "t/my app.war"));
        arts.add(new Art("korean-name", files("대상/앱.war"), "대상/*.war"));
        arts.add(new Art("zero-byte-file-is-fine", List.of(Entry.file("t/a.war", 0)), "t/a.war"));
        arts.add(new Art("nested-parent", files("a/b/c/app.war"), "a/b/c/*.war"));
        arts.add(new Art("name-only-dot", files("a.war"), "."));
        arts.add(new Art("sorted-by-utf16-not-code-point", List.of(Entry.file("t/\uff5e.war"), Entry.file("t/\ud83d\ude00.war")), "t/*.war"));
        for (Art a : arts) {
            Path root = build(a.layout());
            Case k = c.add("resolveArtifact", a.name()).node("files", layoutNode(a.layout())).str("pattern", a.pattern());
            ObjectNode out = api.createObjectNode();
            try {
                Path r = DeployPrebuilder.resolveArtifact(root, a.pattern());
                out.put("path", root.toAbsolutePath().normalize().relativize(r).toString().replace('\\', '/'));
            } catch (DeployPrebuilder.PrebuildException e) {
                out.put("error", e.getMessage());
            }
            k.out(out);
        }
        c.add("resolveArtifact", "null-pattern").node("files", layoutNode(files("a.war"))).str("pattern", null)
                .out(resolveOutcome(files("a.war"), null));

        // ---- stageDelivery: .netis-artifact/ 아래 납품 파일 → 이름 + 화면 줄 | 오류 문구
        record Del(String name, List<Entry> layout) {}
        List<Del> dels = new ArrayList<>();
        dels.add(new Del("no-delivery-folder", files("target/app.war")));
        dels.add(new Del("empty-delivery-folder", files(".netis-artifact/")));
        dels.add(new Del("single-war", List.of(Entry.file(".netis-artifact/delivery-1.0.war", 1572864))));
        dels.add(new Del("single-zip-quarter-megabyte-rounds-half-up", List.of(Entry.file(".netis-artifact/pack.zip", 262144))));
        dels.add(new Del("single-tar-gz", List.of(Entry.file(".netis-artifact/pack.tar.gz", 1310720))));
        dels.add(new Del("single-tgz", List.of(Entry.file(".netis-artifact/pack.tgz", 0))));
        dels.add(new Del("single-jar", List.of(Entry.file(".netis-artifact/tool.jar", 5242880))));
        dels.add(new Del("uppercase-extension-is-allowed", List.of(Entry.file(".netis-artifact/APP.WAR", 10))));
        dels.add(new Del("dot-war-only-name", List.of(Entry.file(".netis-artifact/.war", 10))));
        dels.add(new Del("extension-not-allowed", files(".netis-artifact/notes.txt")));
        dels.add(new Del("no-extension", files(".netis-artifact/README")));
        dels.add(new Del("tar-without-gz-not-allowed", files(".netis-artifact/pack.tar")));
        dels.add(new Del("two-files", files(".netis-artifact/b.war", ".netis-artifact/a.war")));
        dels.add(new Del("two-files-uppercase-sorts-first", files(".netis-artifact/b.war", ".netis-artifact/A.war")));
        dels.add(new Del("five-files-listed-fully", files(".netis-artifact/1.war", ".netis-artifact/2.war", ".netis-artifact/3.war",
                ".netis-artifact/4.war", ".netis-artifact/5.war")));
        dels.add(new Del("six-files-listed-with-ellipsis", files(".netis-artifact/1.war", ".netis-artifact/2.war", ".netis-artifact/3.war",
                ".netis-artifact/4.war", ".netis-artifact/5.war", ".netis-artifact/6.war")));
        dels.add(new Del("only-a-subfolder", files(".netis-artifact/sub/inner.war")));
        dels.add(new Del("file-plus-subfolder-ignores-the-subfolder", files(".netis-artifact/a.war", ".netis-artifact/sub/inner.war")));
        dels.add(new Del("files-sorted-by-utf16", List.of(Entry.file(".netis-artifact/\uff5e.war"), Entry.file(".netis-artifact/\ud83d\ude00.war"))));
        dels.add(new Del("korean-name", List.of(Entry.file(".netis-artifact/납품.war", 3145728))));
        dels.add(new Del("delivery-path-is-a-file", files(".netis-artifact")));
        for (Del d : dels) {
            Path root = build(d.layout());
            List<String> sink = new ArrayList<>();
            ObjectNode out = api.createObjectNode();
            try {
                var name = DeployPrebuilder.stageDelivery(root, sink::add);
                out.put("name", name.orElse(null));
                out.set("sink", api.valueToTree(sink));
                if (name.isPresent()) {
                    assertThat(root.resolve(".netis-prebuild/artifact").resolve(name.get())).exists();
                }
            } catch (DeployPrebuilder.PrebuildException e) {
                out.put("error", e.getMessage());
                assertThat(sink).isEmpty();
            }
            c.add("stageDelivery", d.name()).node("files", layoutNode(d.layout())).out(out);
        }

        assertThat(c.byName("resolveArtifact/directory-and-file-both-match-picks-the-file").get("path").asText()).isEqualTo("target/app.war");
        assertThat(c.byName("resolveArtifact/only-a-directory-matches").get("error").asText()).startsWith("미리 빌드 산출물이 일반 파일이 아님");
        assertThat(c.byName("resolveArtifact/six-matches-listed-with-ellipsis").get("error").asText()).endsWith("5.war, …");
        assertThat(c.byName("resolveArtifact/dotdot-inside-stays-inside").get("path").asText()).isEqualTo("target/a.war");
        assertThat(c.byName("resolveArtifact/invalid-glob-unclosed-class").has("error")).isTrue();
        assertThat(c.byName("stageDelivery/single-zip-quarter-megabyte-rounds-half-up").get("sink").get(0).asText()).contains("(0.3MB)");
        assertThat(c.byName("artifactStagedLine/size-1310720").asText()).contains("(1.3MB)");
        assertThat(c.byName("stageDelivery/delivery-path-is-a-file").get("name").isNull()).isTrue();
        assertThat(c.byName("tail8000/8001-cut-one").get("length").asInt()).isEqualTo(8001);
        assertThat(c.byName("appendBounded/one-over-the-limit-trims-to-16000").get("length").asInt()).isEqualTo(16000);
        assertThat(c.byName("appendBounded/exactly-at-the-limit").get("length").asInt()).isEqualTo(64000);
        check("prebuild.json", c, 160);
    }

    private ObjectNode resolveOutcome(List<Entry> layout, String pattern) throws IOException {
        Path root = build(layout);
        ObjectNode out = api.createObjectNode();
        try {
            out.put("path", root.toAbsolutePath().normalize().relativize(DeployPrebuilder.resolveArtifact(root, pattern)).toString().replace('\\', '/'));
        } catch (DeployPrebuilder.PrebuildException e) {
            out.put("error", e.getMessage());
        }
        return out;
    }

    /** 8000자 안팎 결과는 길이·앞뒤로 줄이고, 짧으면 그대로 적는다. */
    private JsonNode summaryOrText(String s) {
        if (s.length() <= 200) return api.getNodeFactory().textNode(s);
        return summary(s);
    }

    // ================= process-errors.json =================

    @Test
    void processErrorCases() throws Exception {
        Cases c = new Cases();
        List<String> docker = List.of("docker", "run", "-d", "--name", "netis-task-1", "-e", "DB_PASSWORD=fake-password-123", "img:1");
        List<String> git = List.of("git", "fetch", "https://oauth2:tok@host.example.test/acme/widgets.git");

        record Fail(String name, List<String> command, int exit, Object[] stdout, String stdoutText, boolean useText) {}
        List<Fail> fails = new ArrayList<>();
        fails.add(new Fail("null-output", docker, 1, null, null, true));
        fails.add(new Fail("empty-output", docker, 1, null, "", true));
        fails.add(new Fail("blank-output", docker, 2, null, "  \n\t", true));
        fails.add(new Fail("short-output", docker, 125, null, "docker: Error response from daemon: conflict.\n", true));
        fails.add(new Fail("negative-exit-code", docker, -1, null, "killed", true));
        fails.add(new Fail("exit-137", git, 137, null, "Killed\n", true));
        fails.add(new Fail("empty-command-list", List.of(), 1, null, "boom", true));
        fails.add(new Fail("credentials-in-command-and-output", git, 128,
                null, "fatal: unable to access 'https://oauth2:tok@host.example.test/acme/widgets.git/': Could not resolve host\n", true));
        fails.add(new Fail("env-values-masked-in-command", List.of("docker", "run", "--env=A=1", "-eB=2", "--env", "C=3", "img"), 1, null, "x", true));
        fails.add(new Fail("korean-output", docker, 1, null, "오류: 컨테이너를 만들 수 없습니다\n", true));
        fails.add(new Fail("output-exactly-2000-chars", docker, 1, new Object[] {"0123456789", 200}, null, false));
        fails.add(new Fail("output-2001-chars-is-cut-with-ellipsis", docker, 1, new Object[] {"0123456789", 200, "Z", 1}, null, false));
        fails.add(new Fail("output-6000-chars-keeps-last-2000", docker, 1, new Object[] {"line-0123\n", 600}, null, false));
        fails.add(new Fail("credential-cut-in-half-by-the-tail-is-not-masked", git, 1,
                new Object[] {"https://oauth2:abcdefghijklmnopqrstuvwxyz@host.example.test/x.git", 1, "B", 1960}, null, false));
        fails.add(new Fail("credential-inside-the-kept-tail-is-masked", git, 1,
                new Object[] {"A", 2500, " https://oauth2:tok@host.example.test/x.git\n", 1}, null, false));
        for (Fail f : fails) {
            String stdout = f.useText() ? f.stdoutText() : expand(f.stdout());
            Case k = c.add("processException", f.name()).list("command", f.command()).num("exitCode", f.exit());
            if (f.useText()) k.str("stdout", f.stdoutText());
            else k.repeat("stdout", f.stdout());
            k.out(new ProcessRunner.ProcessException(f.command(), f.exit(), stdout).getMessage());
        }

        for (long secs : new long[] {1, 30, 120, 1200}) {
            c.add("timeoutMessage", "seconds-" + secs).num("seconds", secs).list("command", docker).out(ProcessRunner.timeoutMessage(secs, docker));
        }
        c.add("timeoutMessage", "git-url-masked").num("seconds", 60).list("command", git).out(ProcessRunner.timeoutMessage(60, git));
        c.add("timeoutMessage", "empty-command").num("seconds", 60).list("command", List.of()).out(ProcessRunner.timeoutMessage(60, List.of()));
        c.add("timeoutMessage", "shell-command-from-prebuild").num("seconds", 1200)
                .list("command", DeployPrebuilder.shellCommand("mvn -B package -DskipTests", false))
                .out(ProcessRunner.timeoutMessage(1200, DeployPrebuilder.shellCommand("mvn -B package -DskipTests", false)));

        assertThat(c.byName("processException/blank-output").asText()).doesNotContain("--- output ---");
        assertThat(c.byName("processException/env-values-masked-in-command").asText()).doesNotContain("A=1").doesNotContain("B=2").doesNotContain("C=3");
        assertThat(c.byName("processException/credentials-in-command-and-output").asText()).doesNotContain("tok@");
        assertThat(c.byName("processException/output-2001-chars-is-cut-with-ellipsis").asText()).contains("--- output ---\n…");
        assertThat(c.byName("processException/output-exactly-2000-chars").asText()).doesNotContain("…");
        assertThat(c.byName("timeoutMessage/seconds-30").asText()).startsWith("process timeout (30s): docker run");
        check("process-errors.json", c, 20);
    }
}
