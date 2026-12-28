package com.hamonsoft.netismaker.workrecord;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** DB 시험에 필요한 사용자·기기·레포 행. 시험 클래스끼리 DB를 나눠 쓰므로 번호로 이름을 달리하고 끝나면 모두 지운다. */
final class WorkRecordRows {

    private static final AtomicInteger NUMBER = new AtomicInteger();

    private final JdbcTemplate jdbc;
    private final List<String> users = new ArrayList<>();
    private final List<Long> repos = new ArrayList<>();

    WorkRecordRows(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    String user() {
        String id = "work-record-" + NUMBER.incrementAndGet();
        jdbc.update("INSERT INTO com.\"user\" (user_id, user_name, password) VALUES (?, ?, 'x')", id, id);
        users.add(id);
        return id;
    }

    long device(String user, String pcName) {
        return jdbc.queryForObject("INSERT INTO com.work_record_device (user_id, pc_name, token_hash)"
                + " VALUES (?, ?, ?) RETURNING id", Long.class, user, pcName, WorkRecordDeviceService.sha256Hex(user + pcName));
    }

    /** 켜져 있고 기본 브랜치가 main인 GitLab 카탈로그. */
    CardRepo repo() {
        int number = NUMBER.incrementAndGet();
        String alias = "직접 작업 시험 " + number;
        String path = "acme/work-record-" + number;
        String url = "https://git.example.com/" + path + ".git";
        long id = jdbc.queryForObject("INSERT INTO com.repo_catalog (alias, git_url, host, owner_repo, default_branch, created_by)"
                + " VALUES (?, ?, 'gitlab', ?, 'main', 'admin1') RETURNING id", Long.class, alias, url, path);
        repos.add(id);
        return new CardRepo(id, alias, path, url, "main");
    }

    /** PC가 그 레포를 부르는 표시. */
    static String hash(CardRepo repo) {
        return WorkRecordDeviceService.sha256Hex(RepoKeys.normalize(repo.gitUrl()));
    }

    void deleteAll() {
        for (String user : users) {
            jdbc.update("DELETE FROM com.task WHERE requester_id = ?", user); // 이력·기록·줄은 CASCADE
            jdbc.update("DELETE FROM com.work_record_session WHERE device_id IN"
                    + " (SELECT id FROM com.work_record_device WHERE user_id = ?)", user);
            jdbc.update("DELETE FROM com.work_record_device WHERE user_id = ?", user);
            jdbc.update("DELETE FROM com.\"user\" WHERE user_id = ?", user);
        }
        repos.forEach(id -> jdbc.update("DELETE FROM com.repo_catalog WHERE id = ?", id));
        users.clear();
        repos.clear();
    }
}
