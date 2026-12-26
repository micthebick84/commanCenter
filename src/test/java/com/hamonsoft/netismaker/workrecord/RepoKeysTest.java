package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RepoKeysTest {

    private static final String BASE = "https://git.example.com";
    private static final String HASH = WorkRecordDeviceService.sha256Hex("git.example.com/group/sub/repo");

    private final RepoCatalogRepository catalog = mock(RepoCatalogRepository.class);

    @TestFactory
    Stream<DynamicTest> 계약_파일의_주소를_같은_해시로_줄인다() throws IOException {
        JsonNode cases = new ObjectMapper().readTree(
                Path.of("claude-plugin", "symphony-record", "contract", "repo-hash.json").toFile());
        assertThat(cases.size()).isGreaterThan(20);
        return StreamSupport.stream(cases.spliterator(), false).map(c -> DynamicTest.dynamicTest(
                c.get("name").asText(), () -> {
                    String normalized = RepoKeys.normalize(c.get("url").asText());
                    assertThat(normalized).isEqualTo(c.get("normalized").textValue());
                    assertThat(normalized == null ? null : WorkRecordDeviceService.sha256Hex(normalized))
                            .isEqualTo(c.get("sha256").textValue());
                }));
    }

    @Test
    void null_주소는_셀_수_없다() {
        assertThat(RepoKeys.normalize(null)).isNull();
    }

    @Test
    void 켜진_GitLab_카탈로그를_찾는다() {
        RepoCatalogEntry e = entry(5, "git@git.example.com:group/sub/repo.git", true);
        rows(e);

        assertThat(keys(BASE).find(HASH)).containsSame(e);
        assertThat(keys(BASE).find(WorkRecordDeviceService.sha256Hex("git.example.com/group/other"))).isEmpty();
        assertThat(keys(BASE).find(null)).isEmpty();
    }

    @Test
    void 저장된_host가_낡아도_지금_설정으로_다시_해석한다() {
        RepoCatalogEntry e = entry(5, BASE + "/group/sub/repo.git", true);
        e.setHost("other");
        e.setOwnerRepo(null);
        rows(e);

        assertThat(keys(BASE).find(HASH)).containsSame(e);
    }

    @Test
    void 깃허브_카탈로그는_찾지_않는다() {
        rows(entry(1, "https://github.com/group/repo.git", true));

        assertThat(keys(BASE).find(WorkRecordDeviceService.sha256Hex("github.com/group/repo"))).isEmpty();
    }

    @Test
    void GitLab_기준_주소가_비면_아무것도_없다() {
        rows(entry(1, BASE + "/group/sub/repo.git", true));

        assertThat(keys("").find(HASH)).isEmpty();
    }

    @Test
    void 꺼진_행은_찾지_않는다() {
        rows(entry(1, BASE + "/group/sub/repo.git", false));

        assertThat(keys(BASE).find(HASH)).isEmpty();
    }

    @Test
    void 해석할_수_없는_행은_건너뛴다() {
        RepoCatalogEntry ok = entry(2, BASE + "/group/sub/repo.git", true);
        rows(entry(1, "???", true), ok);

        assertThat(keys(BASE).find(HASH)).containsSame(ok);
    }

    @Test
    void 겹치면_작은_id() {
        RepoCatalogEntry small = entry(3, "git@git.example.com:group/sub/repo.git", true);
        rows(entry(9, BASE + "/group/sub/repo.git", true), small,
                entry(7, "ssh://git@git.example.com:2222/Group/Sub/Repo.git", true));

        assertThat(keys(BASE).find(HASH)).containsSame(small);
    }

    private RepoKeys keys(String base) {
        return new RepoKeys(catalog, base);
    }

    private void rows(RepoCatalogEntry... entries) {
        List<RepoCatalogEntry> list = Arrays.asList(entries);
        when(catalog.findByEnabledTrueOrderByAlias()).thenReturn(list);
    }

    private static RepoCatalogEntry entry(long id, String gitUrl, boolean enabled) {
        RepoCatalogEntry e = RepoCatalogEntry.create("별칭" + id, gitUrl, "gitlab", "group/sub/repo",
                "main", null, "admin");
        e.setEnabled(enabled);
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }
}
