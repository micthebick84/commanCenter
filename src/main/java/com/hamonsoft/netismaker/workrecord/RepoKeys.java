package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.util.RepoUrlParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PC가 보낸 레포 표시(원격 주소를 {@code 호스트/경로}로 줄인 글의 SHA-256)로 카탈로그 행을 찾는다.
 * 줄이는 규칙은 플러그인과 같아야 한다(claude-plugin/symphony-record/contract/repo-hash.json).
 */
@Component
@Profile("api")
public class RepoKeys {

    private static final Pattern URL =
            Pattern.compile("(?:https?|ssh|git)://(?:[^/]*@)?([a-z0-9._-]+)(?::[0-9]*)?(/.*)");
    /** {@code [사용자@]호스트:경로}. 호스트가 두 글자 이상이라 Windows 드라이브 글자는 걸리지 않는다. */
    private static final Pattern SCP = Pattern.compile("(?:[^/:\\\\]*@)?([a-z0-9._-]{2,}):(.*)");
    /** 경로에 둘 수 있는 글자 — 공백·{@code ?#\}를 뺀 ASCII. */
    private static final Pattern PATH = Pattern.compile("[!-~&&[^?#\\\\]]+");

    private final RepoCatalogRepository catalog;
    private final String gitlabBaseUrl;

    public RepoKeys(RepoCatalogRepository catalog, @Value("${app.gitlab.base-url:}") String gitlabBaseUrl) {
        this.catalog = catalog;
        this.gitlabBaseUrl = gitlabBaseUrl;
    }

    /** 켜진 GitLab 카탈로그만. 같은 레포를 가리키는 행이 여럿이면 id가 가장 작은 것. */
    public Optional<RepoCatalogEntry> find(String hash) {
        return catalog.findByEnabledTrueOrderByAlias().stream()
                .filter(RepoCatalogEntry::isEnabled)
                .filter(e -> {
                    String key = gitlabKey(e.getGitUrl());
                    return key != null && WorkRecordDeviceService.sha256Hex(key).equals(hash);
                })
                .min(Comparator.comparing(RepoCatalogEntry::getId));
    }

    /** 저장된 host는 올릴 때의 해석이라 낡을 수 있어 지금 설정으로 다시 해석한다. GitLab이 아니면 null. */
    private String gitlabKey(String gitUrl) {
        try {
            RepoUrlParser.Parsed p = RepoUrlParser.parse(gitUrl, gitlabBaseUrl);
            return "gitlab".equals(p.host()) ? normalize(p.canonicalUrl()) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 사용자 정보·프로토콜·포트·{@code .git}·끝 슬래시를 뺀 소문자 {@code 호스트/경로}. 셀 수 없는 주소는 null. */
    public static String normalize(String url) {
        if (url == null) return null;
        String s = url.strip().toLowerCase(Locale.ROOT);
        Matcher m = (s.contains("://") ? URL : SCP).matcher(s);
        if (!m.matches()) return null;
        String path = trimSlashes(m.group(2));
        if (path.endsWith(".git")) path = trimSlashes(path.substring(0, path.length() - ".git".length()));
        return PATH.matcher(path).matches() ? m.group(1) + "/" + path : null;
    }

    private static String trimSlashes(String path) {
        int from = 0;
        int to = path.length();
        while (from < to && path.charAt(from) == '/') from++;
        while (to > from && path.charAt(to - 1) == '/') to--;
        return path.substring(from, to);
    }
}
