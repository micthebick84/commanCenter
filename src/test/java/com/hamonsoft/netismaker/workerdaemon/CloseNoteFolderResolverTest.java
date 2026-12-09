package com.hamonsoft.netismaker.workerdaemon;

import com.hamonsoft.netismaker.dto.CloseContext;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 종료 노트 폴더 결정 (스펙 2026-10-28 close-note-folder §3). */
class CloseNoteFolderResolverTest {

    @TempDir Path tmp;
    private Path vault;
    private ClaudeExecAdapter claude;
    private CloseNoteFolderResolver resolver;
    private static final ClaudeExecAdapter.Usage USAGE =
            new ClaudeExecAdapter.Usage(new BigDecimal("0.01"), 100, 5, 0, 0);

    @BeforeEach
    void setUp() throws Exception {
        vault = tmp.resolve("vault");
        Files.createDirectories(vault.resolve("HamonSoft/동부병원"));
        Files.createDirectories(vault.resolve("HamonSoft/Netis-플랫폼공통/netisweb_v6.8/깊은폴더"));
        Files.createDirectories(vault.resolve("HamonSoft/.trash"));
        Files.writeString(vault.resolve("HamonSoft/메모.md"), "x");
        claude = mock(ClaudeExecAdapter.class);
        CloseProperties cp = new CloseProperties(vault.toString(), "HamonSoft/netisMaker", "merge",
                "sonnet", Duration.ofMinutes(1), null);
        resolver = new CloseNoteFolderResolver(claude, cp);
    }

    private static WorkerTaskResponse task(String alias, String noteFolder) {
        CloseContext ctx = new CloseContext(null, null, null, null, null, null, List.of(), List.of(),
                null, null, false, null, alias, "레포 설명", noteFolder);
        return new WorkerTaskResponse(7L, "product/netis/web/dashboard/netisdash_linaems_v6.8", "main", "대시보드 6.8 마이그레이션",
                "d", WorkerTaskResponse.Kind.CLOSE, List.of(), null, null, "netismaker/task-7", "abc", List.of(), null, null,
                null, null, null, null, null, null, "https://oauth2:tok@gitlab.hamon.vip/product/netis/web/dashboard/netisdash_linaems_v6.8.git",
                "gitlab", null, 3, "https://gitlab.hamon.vip/x/-/merge_requests/3", null, ctx);
    }

    private void answer(int exit, String stdout) throws Exception {
        when(claude.execWithoutTools(anyString(), any(), any(), anyString()))
                .thenReturn(new ClaudeExecAdapter.ExecResult(exit, stdout, 10, USAGE));
    }

    private CloseNoteFolderResolver.Resolved resolve(WorkerTaskResponse t) throws Exception {
        return resolver.resolve(vault, t, tmp.resolve("work"));
    }

    @Test
    void 후보는_루트_아래_두_단계_폴더다() {
        assertThat(CloseNoteFolderResolver.candidates(vault, "HamonSoft")).containsExactly(
                "HamonSoft/Netis-플랫폼공통", "HamonSoft/Netis-플랫폼공통/netisweb_v6.8", "HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.candidates(vault, "없음")).isEmpty();
    }

    @Test
    void 카탈로그_값이_있으면_그대로_쓰고_기록하지_않는다() throws Exception {
        CloseNoteFolderResolver.Resolved r = resolve(task("동부병원 대시보드", "HamonSoft\\동부병원"));
        assertThat(r.folder()).isEqualTo("HamonSoft/동부병원");
        assertThat(r.record()).isFalse();
        verifyNoInteractions(claude);
    }

    @Test
    void 카탈로그_값이_잘못됐으면_실패한다() {
        assertThatThrownBy(() -> resolve(task("동부병원 대시보드", "../x")))
                .isInstanceOf(CloseNoteFolderResolver.ResolveFailed.class)
                .hasMessageStartingWith("노트: 카탈로그 노트 폴더 값이 잘못됐습니다")
                .hasMessageContaining("레포 카탈로그에서 고친 뒤 재시도");
    }

    @Test
    void 클로드가_고른_후보를_쓰고_기록한다() throws Exception {
        answer(0, "`HamonSoft/동부병원/`\n");
        CloseNoteFolderResolver.Resolved r = resolve(task("동부병원 대시보드", null));
        assertThat(r.folder()).isEqualTo("HamonSoft/동부병원");
        assertThat(r.record()).isTrue();
        assertThat(r.usage()).isEqualTo(USAGE);
    }

    @Test
    void 목록표시_코드펜스_끝마침표_대소문자_NFD도_후보로_맞춘다() {
        List<String> c = List.of("HamonSoft/Netis-플랫폼공통", "HamonSoft/Netis-플랫폼공통/netisweb_v6.8", "HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.parseAnswer("- HamonSoft/동부병원", c)).isEqualTo("HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.parseAnswer("```\nHamonSoft/동부병원\n```", c)).isEqualTo("HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.parseAnswer("HamonSoft/동부병원.", c)).isEqualTo("HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.parseAnswer("hamonsoft/netis-플랫폼공통/NETISWEB_V6.8", c))
                .isEqualTo("HamonSoft/Netis-플랫폼공통/netisweb_v6.8");
        String nfd = java.text.Normalizer.normalize("HamonSoft/동부병원", java.text.Normalizer.Form.NFD);
        assertThat(CloseNoteFolderResolver.parseAnswer(nfd, c)).isEqualTo("HamonSoft/동부병원");
    }

    @Test
    void 답에서_후보가_둘이면_고르지_않는다() {
        List<String> c = List.of("HamonSoft/동부병원", "HamonSoft/제2철도");
        assertThat(CloseNoteFolderResolver.parseAnswer("HamonSoft/동부병원\nHamonSoft/제2철도", c)).isNull();
        assertThat(CloseNoteFolderResolver.parseAnswer("NONE", c)).isNull();
    }

    @Test
    void NONE이면_별칭_폴더를_만든다() throws Exception {
        answer(0, "NONE");
        CloseNoteFolderResolver.Resolved r = resolve(task("라이나생명 대시보드 v6.8", null));
        assertThat(r.folder()).isEqualTo("HamonSoft/라이나생명 대시보드 v6.8");
        assertThat(r.record()).isTrue();
    }

    @Test
    void 후보에_없는_답은_별칭_폴더로() throws Exception {
        answer(0, "HamonSoft/없는폴더");
        CloseNoteFolderResolver.Resolved r = resolve(task("라이나생명 대시보드 v6.8", null));
        assertThat(r.folder()).isEqualTo("HamonSoft/라이나생명 대시보드 v6.8");
        assertThat(r.record()).isTrue();
    }

    @Test
    void 후보가_없으면_클로드_없이_별칭_폴더() throws Exception {
        CloseProperties cp = new CloseProperties(vault.toString(), "Other/netisMaker", "merge",
                "sonnet", Duration.ofMinutes(1), null);
        CloseNoteFolderResolver.Resolved r = new CloseNoteFolderResolver(claude, cp)
                .resolve(vault, task("제2철도 대시보드", null), tmp.resolve("work"));
        assertThat(r.folder()).isEqualTo("Other/제2철도 대시보드");
        verifyNoInteractions(claude);
    }

    @Test
    void 별칭의_경로_문자는_바꾼다() {
        assertThat(CloseNoteFolderResolver.aliasFolder("HamonSoft", " A/B: 대시보드. ")).isEqualTo("HamonSoft/A-B- 대시보드");
        assertThat(CloseNoteFolderResolver.aliasFolder("HamonSoft", " .. ")).isNull();
    }

    @Test
    void 별칭이_없으면_기본_폴더에_기록_없이() throws Exception {
        CloseNoteFolderResolver.Resolved r = resolve(task(null, null));
        assertThat(r.folder()).isEqualTo("HamonSoft/netisMaker");
        assertThat(r.record()).isFalse();
        verifyNoInteractions(claude);
    }

    @Test
    void 클로드_실패는_예외() throws Exception {
        answer(1, "boom");
        assertThatThrownBy(() -> resolve(task("동부병원 대시보드", null)))
                .isInstanceOf(CloseNoteFolderResolver.ResolveFailed.class)
                .hasMessageStartingWith("노트 폴더 고르기 실패(exit=1)");
    }

    @Test
    void 프롬프트에_재료와_후보가_있고_자격증명은_없다() {
        String p = CloseNoteFolderResolver.render(task("라이나생명 대시보드 v6.8", null),
                List.of("HamonSoft/동부병원", "HamonSoft/Netis-플랫폼공통/netisweb_v6.8"));
        assertThat(p).contains("라이나생명 대시보드 v6.8", "레포 설명", "대시보드 6.8 마이그레이션",
                "- HamonSoft/동부병원", "- HamonSoft/Netis-플랫폼공통/netisweb_v6.8", "NONE",
                "product/netis/web/dashboard/netisdash_linaems_v6.8");
        assertThat(p).doesNotContain("oauth2", "tok@");
    }

    // ---------- 공용 레포: 종료마다 작업을 보고 폴더 고르기 (스펙 2026-12-09 close-note-folder-per-task) ----------

    private static WorkerTaskResponse perTaskTask(String alias, String noteFolder, String title, String description, String plan) {
        CloseContext ctx = new CloseContext(plan, null, null, null, null, null, List.of(), List.of(),
                null, null, false, null, alias, "공용 제품 레포", noteFolder, true);
        return new WorkerTaskResponse(62L, "product/netis/web/netis6.8", "main", title,
                description, WorkerTaskResponse.Kind.CLOSE, List.of(), null, null, "netismaker/task-62", "abc", List.of(), null, null,
                null, null, null, null, null, null, "https://oauth2:tok@gitlab.hamon.vip/product/netis/web/netis6.8.git",
                "gitlab", null, 19, "https://gitlab.hamon.vip/x/-/merge_requests/19", null, ctx);
    }

    private static WorkerTaskResponse perTaskTask(String noteFolder) {
        return perTaskTask("Netis6.8", noteFolder, "[JEJU-1] 제주도청 2차인증(구글 OTP)", "d", "## 계획\n제주도청 wnms");
    }

    @Test
    void 작업별_모드는_카탈로그_값이_있어도_클로드가_후보를_고르고_기록하지_않는다() throws Exception {
        answer(0, "HamonSoft/동부병원");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask("HamonSoft/라이나생명"));
        assertThat(r.folder()).isEqualTo("HamonSoft/동부병원");
        assertThat(r.record()).isFalse();
        assertThat(r.usage()).isEqualTo(USAGE);
        verify(claude).execWithoutTools(contains("공용 레포"), any(), any(), anyString());
    }

    @Test
    void 작업별_모드에서_NONE이면_카탈로그_폴더로_돌아간다() throws Exception {
        answer(0, "NONE");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask("HamonSoft/라이나생명"));
        assertThat(r.folder()).isEqualTo("HamonSoft/라이나생명");
        assertThat(r.record()).isFalse();
        assertThat(r.usage()).isEqualTo(USAGE);
    }

    @Test
    void 작업별_모드에서_카탈로그_값이_없으면_별칭_폴더로_돌아가되_기록하지_않는다() throws Exception {
        answer(0, "NONE");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask(null));
        assertThat(r.folder()).isEqualTo("HamonSoft/Netis6.8");
        assertThat(r.record()).isFalse();
    }

    @Test
    void 작업별_모드에서_별칭도_없으면_기본_폴더로_돌아간다() throws Exception {
        answer(0, "NONE");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask(null, null, "t", "d", "p"));
        assertThat(r.folder()).isEqualTo("HamonSoft/netisMaker");
        assertThat(r.record()).isFalse();
    }

    @Test
    void 작업별_모드는_NEW_줄로_루트_아래_새_폴더를_만든다() throws Exception {
        answer(0, "NEW: 제주도청 공공와이파이\n");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask("HamonSoft/라이나생명"));
        assertThat(r.folder()).isEqualTo("HamonSoft/제주도청 공공와이파이");
        assertThat(r.record()).isFalse();
    }

    @Test
    void NEW_이름이_기존_후보와_같으면_기존_폴더를_쓴다() {
        List<String> c = List.of("HamonSoft/Netis-플랫폼공통", "HamonSoft/Netis-플랫폼공통/netisweb_v6.8", "HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: 동부병원", "HamonSoft", c)).isEqualTo("HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.proposedFolder("`new : NETISWEB_V6.8`", "HamonSoft", c))
                .isEqualTo("HamonSoft/Netis-플랫폼공통/netisweb_v6.8");
        String nfd = java.text.Normalizer.normalize("동부병원", java.text.Normalizer.Form.NFD);
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: " + nfd, "HamonSoft", c)).isEqualTo("HamonSoft/동부병원");
        // 같은 이름의 후보가 둘이면 어느 쪽인지 알 수 없다
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: x", "HamonSoft",
                List.of("HamonSoft/a/x", "HamonSoft/b/x"))).isNull();
    }

    @Test
    void NEW_이름이_경로이거나_정리하고_남는_게_없거나_길면_버린다() {
        List<String> c = List.of("HamonSoft/동부병원");
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: a/b", "HamonSoft", c)).isNull();
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: ../밖", "HamonSoft", c)).isNull();
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW:  . ", "HamonSoft", c)).isNull();
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: " + "가".repeat(61), "HamonSoft", c)).isNull();
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: " + "가".repeat(60), "HamonSoft", c))
                .isEqualTo("HamonSoft/" + "가".repeat(60));
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: 가\nNEW: 나", "HamonSoft", c)).isNull();
        assertThat(CloseNoteFolderResolver.proposedFolder("NONE", "HamonSoft", c)).isNull();
        // 경로 문자(`:`·`?` 등)는 `-`로 바뀐다 — 폴더 이름으로만 쓰인다
        assertThat(CloseNoteFolderResolver.proposedFolder("NEW: 제주: 공공?", "HamonSoft", c)).isEqualTo("HamonSoft/제주- 공공-");
    }

    @Test
    void 작업별_모드에서_클로드가_실패해도_종료를_멈추지_않고_대체_폴더를_쓴다() throws Exception {
        answer(1, "boom");
        CloseNoteFolderResolver.Resolved r = resolve(perTaskTask("HamonSoft/라이나생명"));
        assertThat(r.folder()).isEqualTo("HamonSoft/라이나생명");
        assertThat(r.record()).isFalse();
        assertThat(r.usage()).isEqualTo(USAGE);

        when(claude.execWithoutTools(anyString(), any(), any(), anyString())).thenThrow(new java.io.IOException("spawn"));
        CloseNoteFolderResolver.Resolved r2 = resolve(perTaskTask("HamonSoft/라이나생명"));
        assertThat(r2.folder()).isEqualTo("HamonSoft/라이나생명");
        assertThat(r2.usage()).isNull();
    }

    @Test
    void 작업별_모드에서_인터럽트는_그대로_전파한다() throws Exception {
        when(claude.execWithoutTools(anyString(), any(), any(), anyString())).thenThrow(new InterruptedException());
        assertThatThrownBy(() -> resolve(perTaskTask("HamonSoft/라이나생명"))).isInstanceOf(InterruptedException.class);
    }

    @Test
    void 작업별_모드에서_후보_폴더가_없으면_클로드_없이_대체_폴더() throws Exception {
        CloseProperties cp = new CloseProperties(vault.toString(), "Other/netisMaker", "merge",
                "sonnet", Duration.ofMinutes(1), null);
        CloseNoteFolderResolver.Resolved r = new CloseNoteFolderResolver(claude, cp)
                .resolve(vault, perTaskTask("Other/라이나생명"), tmp.resolve("work"));
        assertThat(r.folder()).isEqualTo("Other/라이나생명");
        assertThat(r.record()).isFalse();
        verifyNoInteractions(claude);
    }

    @Test
    void 작업별_모드에서도_카탈로그_값이_잘못됐으면_실패한다() {
        assertThatThrownBy(() -> resolve(perTaskTask("../x")))
                .isInstanceOf(CloseNoteFolderResolver.ResolveFailed.class)
                .hasMessageStartingWith("노트: 카탈로그 노트 폴더 값이 잘못됐습니다");
        verifyNoInteractions(claude);
    }

    @Test
    void 표시가_꺼져_있으면_예전과_같다() throws Exception {
        CloseContext ctx = new CloseContext(null, null, null, null, null, null, List.of(), List.of(),
                null, null, false, null, "동부병원 대시보드", "d", "HamonSoft/동부병원", false);
        WorkerTaskResponse t = new WorkerTaskResponse(7L, "a/b", "main", "t", "d", WorkerTaskResponse.Kind.CLOSE, List.of(),
                null, null, "x", "abc", List.of(), null, null, null, null, null, null, null, null, null,
                "github", null, 3, "u", null, ctx);
        CloseNoteFolderResolver.Resolved r = resolve(t);
        assertThat(r.folder()).isEqualTo("HamonSoft/동부병원");
        verifyNoInteractions(claude);
    }

    @Test
    void 작업별_프롬프트에_작업_제목_설명_계획_앞부분과_후보가_있고_자격증명은_없다() {
        String plan = "## 계획\n" + "가".repeat(2000);
        String p = CloseNoteFolderResolver.renderPerTask(
                perTaskTask("Netis6.8", "HamonSoft/라이나생명", "[JEJU-1] 제주도청 2차인증",
                        "설명 본문 https://oauth2:tok@gitlab.hamon.vip/x.git", plan),
                List.of("HamonSoft/동부병원", "HamonSoft/제주도청 공공와이파이"));
        assertThat(p).contains("- 별칭: Netis6.8\n", "- 경로: product/netis/web/netis6.8\n", "- 설명: 공용 제품 레포\n",
                "- 제목: [JEJU-1] 제주도청 2차인증\n", "- 설명: 설명 본문 ", "- 확정 계획(앞부분): ## 계획\n",
                "NEW: 폴더이름", "NONE")
                .endsWith("- HamonSoft/동부병원\n- HamonSoft/제주도청 공공와이파이\n");
        // 계획은 1500자까지만, 넘으면 생략 표시
        assertThat(p).contains("가".repeat(1400)).doesNotContain("가".repeat(1600)).contains("…(이하 생략)");
        assertThat(p).doesNotContain("oauth2", "tok@");
    }

    @Test
    void 작업별_프롬프트는_기존_프롬프트와_다르고_기존_프롬프트는_그대로다() {
        List<String> c = List.of("HamonSoft/동부병원");
        WorkerTaskResponse t = perTaskTask("HamonSoft/라이나생명");
        assertThat(CloseNoteFolderResolver.render(t, c)).doesNotContain("NEW:").doesNotContain("공용 레포")
                .contains("- 이번 작업 제목: ");
        assertThat(CloseNoteFolderResolver.renderPerTask(t, c)).contains("NEW:").contains("공용 레포");
    }

    @Test
    void 글_자르기는_서로게이트_쌍을_쪼개지_않는다() {
        assertThat(CloseNoteFolderResolver.cut(null, 5)).isEmpty();
        assertThat(CloseNoteFolderResolver.cut("  짧은 글  ", 20)).isEqualTo("짧은 글");
        assertThat(CloseNoteFolderResolver.cut("abcdef", 3)).isEqualTo("abc…(이하 생략)");
        // 😀 = 서로게이트 쌍(UTF-16 2칸) — 두 번째 칸에서 자르면 쌍을 버린다
        assertThat(CloseNoteFolderResolver.cut("ab😀cd", 3)).isEqualTo("ab…(이하 생략)");
        assertThat(CloseNoteFolderResolver.cut("ab😀cd", 4)).isEqualTo("ab😀…(이하 생략)");
    }
}
