package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.LineSignal;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.SessionSignal;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** 하루 흐름 시험의 PC 한 대. 폴더마다 git에 보일 줄 값을 쥐고, 신호가 나면 그때 본 것을 토막으로 쌓는다. */
final class FakePc {

    enum Signal {
        LOOK, INTERVIEW, PLAN, EXEC, NEWJOB, REPORT;

        /** 앞일과 한 토막에 실리면 서버가 어디까지가 앞일인지 가를 수 없는 신호. */
        private boolean startsChunk() {
            return this == INTERVIEW || this == EXEC || this == NEWJOB;
        }
    }

    private final String shaPrefix;
    private final Outbox outbox;
    private final Map<String, Folder> folders = new HashMap<>();
    private int shas;

    /** @param name 16진수 한 글자. 커밋 번호 앞에 붙어 두 PC의 커밋이 겹치지 않는다 */
    FakePc(String name, String repo) {
        shaPrefix = name.toLowerCase(Locale.ROOT);
        outbox = new Outbox(repo);
    }

    Folder folder(String name) {
        return folders.computeIfAbsent(name, Folder::new);
    }

    /** @param folder 신호가 난 폴더. git을 보지 않는 신호면 null */
    void signal(OffsetDateTime at, String session, Signal signal, WorkActivity activity, Folder folder) {
        outbox.add(at, session, signal, activity, folder == null ? List.of() : folder.observe(session));
    }

    List<Item> drain() {
        return outbox.drain();
    }

    /** 이 PC의 모든 폴더에서 그 브랜치에 있는 커밋. */
    List<String> commitsOn(String branch) {
        return folders.values().stream().flatMap(folder -> folder.commitsOn(branch).stream()).toList();
    }

    private record Commit(String sha, OffsetDateTime at) {}

    /** 한 폴더의 한 브랜치에서 한 일. */
    private static final class Work {
        private OffsetDateTime editedAt;
        private boolean dirty;
        private String session;
        private final Deque<Commit> commits = new ArrayDeque<>();
        private Integer stepsDone;
        private Integer stepsTotal;
        private OffsetDateTime stepsAt;
    }

    /** 체크아웃 폴더 하나. 여기서 달라진 것은 이 폴더의 다음 신호 때 보인다. */
    final class Folder {

        private final String name;
        private final Map<String, Work> works = new HashMap<>();
        private final Set<String> reported = new HashSet<>();
        /** 앞 신호 뒤에 떠나온 브랜치. 다음 신호가 지금 브랜치보다 먼저 싣는다. */
        private final Set<String> left = new LinkedHashSet<>();
        private String branch = "main";

        private Folder(String name) {
            this.name = name;
        }

        void edit(String session, OffsetDateTime at) {
            Work work = work(branch);
            work.editedAt = at;
            work.dirty = true;
            work.session = session;
        }

        void commit(OffsetDateTime at) {
            Work work = work(branch);
            work.commits.addLast(new Commit("%s%039x".formatted(shaPrefix, ++shas), at));
            work.dirty = false;
        }

        void undo() {
            work(branch).dirty = false;
        }

        void drop() {
            work(branch).commits.pollLast();
        }

        void steps(int done, int total, OffsetDateTime at) {
            Work work = work(branch);
            work.stepsDone = done;
            work.stepsTotal = total;
            work.stepsAt = at;
        }

        /** 커밋하지 않은 수정은 옮겨 간 브랜치로 따라간다. 한 일도 알린 적도 없는 브랜치는 떠나도 알리지 않는다. */
        void switchTo(String to) {
            if (to.equals(branch)) return;
            Work from = work(branch);
            if (from.editedAt != null || !from.commits.isEmpty() || reported.contains(branch)) left.add(branch);
            if (from.dirty) {
                Work after = work(to);
                after.editedAt = from.editedAt;
                after.dirty = true;
                after.session = from.session;
                from.editedAt = null;
                from.dirty = false;
            }
            branch = to;
        }

        /** 지금 브랜치의 커밋. */
        List<String> commits() {
            return commitsOn(branch);
        }

        private List<String> commitsOn(String branch) {
            return work(branch).commits.stream().map(Commit::sha).toList();
        }

        private List<LineSignal> observe(String observer) {
            left.remove(branch);
            List<String> branches = new ArrayList<>(left);
            branches.add(branch);
            left.clear();
            reported.addAll(branches);
            return branches.stream().map(b -> line(b, observer)).toList();
        }

        /** 고친 세션을 모르는 줄에는 본 세션을 적는다. */
        private LineSignal line(String branch, String observer) {
            Work work = work(branch);
            Commit own = work.commits.peekLast();
            return new LineSignal(0, null, name, branch, work.session == null ? observer : work.session,
                    work.editedAt, work.dirty, own == null ? null : own.sha(), own == null ? null : own.at(), null,
                    work.stepsDone, work.stepsTotal, work.stepsAt);
        }

        private Work work(String branch) {
            return works.computeIfAbsent(branch, b -> new Work());
        }
    }

    /** 신호와 그때 git에서 본 줄 값을 보낼 토막으로 나눈다. 규칙은 계약 파일 outbox.json이 정한다. */
    static final class Outbox {

        private record Place(String checkout, String branch) {}

        private static final class Chunk {
            private long seq;
            private SessionSignal session;
            private final Map<Place, LineSignal> lines = new LinkedHashMap<>();

            /** 이 토막을 연 신호 뒤에 한 일의 값인가. */
            private boolean isAfterSignal(LineSignal line) {
                OffsetDateTime worked = workedAt(line);
                return worked != null && Stream.of(session.interviewAt(), session.planExecAt(), session.newJobAt())
                        .filter(Objects::nonNull).allMatch(worked::isAfter);
            }
        }

        private final String repo;
        private final List<Chunk> waiting = new ArrayList<>();
        private final Map<String, Map<Signal, OffsetDateTime>> heard = new HashMap<>();
        private long seq;

        Outbox(String repo) {
            this.repo = repo;
        }

        /** @param observed 순번과 레포는 여기서 채운다. git을 보지 않는 신호면 빈다 */
        void add(OffsetDateTime at, String session, Signal signal, WorkActivity activity, List<LineSignal> observed) {
            List<LineSignal> seen = observed.stream().map(this::numbered).toList();
            Chunk chunk = lastOf(session);
            if (signal.startsChunk()) {
                // 이 신호 앞에 한 커밋까지는 앞 토막의 일이다. 앞 토막의 세션 값은 그대로 둔다
                if (chunk != null && !seen.isEmpty()) put(chunk, seen);
                chunk = null;
            }
            if (chunk == null) {
                chunk = new Chunk();
                waiting.add(chunk);
            }
            Map<Signal, OffsetDateTime> times = heard.computeIfAbsent(session, id -> new EnumMap<>(Signal.class));
            times.put(signal, at);
            chunk.session = new SessionSignal(session, repo, activity, at, times.get(Signal.INTERVIEW),
                    times.get(Signal.PLAN), times.get(Signal.EXEC), null, null, times.get(Signal.REPORT),
                    times.get(Signal.NEWJOB), null, null, null);
            put(chunk, seen);
        }

        /** 쌓인 토막을 만들어진 순서로 내주고 비운다. */
        List<Item> drain() {
            List<Item> items = waiting.stream()
                    .map(chunk -> new Item(chunk.seq, chunk.session, List.copyOf(chunk.lines.values()))).toList();
            waiting.clear();
            return items;
        }

        /** 줄 값이 말하는 일을 한 때. 아무 근거도 없으면 null. */
        private static OffsetDateTime workedAt(LineSignal line) {
            return Stream.of(line.editedAt(), line.ownAt()).filter(Objects::nonNull)
                    .max(Comparator.naturalOrder()).orElse(null);
        }

        /** 한 번 본 값은 두 토막에 실려도 번호가 하나다. */
        private LineSignal numbered(LineSignal l) {
            return new LineSignal(++seq, repo, l.checkout(), l.branch(), l.session(), l.editedAt(), l.dirty(),
                    l.ownSha(), l.ownAt(), l.ownTitle(), l.stepsDone(), l.stepsTotal(), l.stepsAt());
        }

        private Chunk lastOf(String session) {
            return waiting.stream().filter(chunk -> chunk.session.id().equals(session))
                    .reduce((earlier, later) -> later).orElse(null);
        }

        /** 앞일의 끝을 이 토막만 알면 새 일의 값으로 덮지 않고 다음 토막을 연다. */
        private void put(Chunk chunk, List<LineSignal> seen) {
            chunk.seq = ++seq;
            List<LineSignal> newWork = seen.stream().filter(line -> closesEarlierWork(chunk, line)).toList();
            List<Chunk> after = waiting.subList(waiting.indexOf(chunk) + 1, waiting.size());
            for (LineSignal line : seen) {
                if (newWork.contains(line)) continue;
                Place place = new Place(line.checkout(), line.branch());
                chunk.lines.put(place, line);
                // 뒤에 나갈 토막의 옛 값이 새 값 다음에 닿으면 서버가 새 일로 본다
                after.forEach(later -> later.lines.computeIfPresent(place,
                        (key, old) -> old.seq() < line.seq() ? null : old));
            }
            if (newWork.isEmpty()) return;
            Chunk next = new Chunk();
            next.session = chunk.session;
            waiting.add(next);
            put(next, newWork);
        }

        /** 덮일 값이 이 토막을 연 신호 앞의 일이고, 먼저 나갈 토막에는 없는가. */
        private boolean closesEarlierWork(Chunk chunk, LineSignal line) {
            LineSignal old = chunk.lines.get(new Place(line.checkout(), line.branch()));
            return old != null && workedAt(old) != null && !chunk.isAfterSignal(old) && chunk.isAfterSignal(line)
                    && waiting.subList(0, waiting.indexOf(chunk)).stream()
                            .noneMatch(front -> front.lines.containsValue(old));
        }
    }
}
