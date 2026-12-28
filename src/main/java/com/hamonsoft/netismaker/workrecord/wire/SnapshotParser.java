package com.hamonsoft.netismaker.workrecord.wire;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.WorkRecordLimits;
import com.hamonsoft.netismaker.workrecord.WorkRecordMasker;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 수신 본문을 읽는다. PC를 믿지 않는다 — 모양이 틀린 토막은 그것만 버리고(BAD_ITEM), 글은 여기서 다시 가리고 자른다.
 * 본문 전체를 거절하는 것은 어느 토막이 틀렸는지 답할 수 없거나 형식 자체가 다를 때뿐이다({@link BadBody}).
 */
public final class SnapshotParser {

    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern REPO = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    /** 9999-12-31T23:59:59.999Z — 그 뒤는 DB에 못 넣어 같은 토막이 계속 실패한다. */
    private static final long MAX_TIME = 253_402_300_799_999L;
    private static final int FORMAT = 1;
    private static final int MAX_BRANCH = 255;
    private static final int MAX_STEPS = 999;

    /**
     * badItems의 토막은 snapshot.items에 없다.
     *
     * @param order 본문의 모든 토막(틀린 것 포함)의 seq, 온 순서대로. seq 크기는 보낸 순서가 아니다
     */
    public record Parsed(Snapshot snapshot, List<IngestReply.Result> badItems, List<Long> order) {}

    /** 본문 전체를 받지 않는다(400). reason은 기기의 마지막 거절 이유로 남는 값이다. */
    public static final class BadBody extends RuntimeException {
        private final String reason;

        BadBody(String reason) {
            super(reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    private static final class BadItem extends RuntimeException {
        BadItem() {
            super(null, null, false, false);
        }
    }

    private SnapshotParser() {}

    public static Parsed parse(byte[] body) {
        JsonNode root = tree(body);
        if (!root.isObject()) throw new BadBody("BAD_SHAPE");
        Long format = whole(root.get("format"));
        if (format == null || format != FORMAT) throw new BadBody("BAD_FORMAT");

        JsonNode rawItems = array(root.get("items"), "BAD_SHAPE");
        if (rawItems.size() > WorkRecordLimits.MAX_ITEMS) throw new BadBody("TOO_MANY");

        List<Snapshot.Item> items = new ArrayList<>();
        List<IngestReply.Result> bad = new ArrayList<>();
        // 넣은 순서를 지킨다 — 겹침 검사와 보낸 순서를 함께 맡는다
        Set<Long> seqs = new LinkedHashSet<>();
        for (JsonNode raw : rawItems) {
            // 답은 seq로 토막을 가리키므로, 읽을 수 없거나 겹치면 답할 수 없다
            Long seq = whole(raw.get("seq"));
            if (seq == null || seq <= 0 || !seqs.add(seq)) throw new BadBody("BAD_SEQ");
            try {
                items.add(item(seq, raw));
            } catch (BadItem e) {
                bad.add(new IngestReply.Result(seq, IngestReply.Code.BAD_ITEM));
            }
        }

        JsonNode plugin = root.path("plugin");
        String version = plugin.isTextual()
                ? WorkRecordMasker.clean(plugin.textValue(), WorkRecordLimits.PLUGIN_VERSION_MAX) : null;
        return new Parsed(new Snapshot(FORMAT, version, List.copyOf(items), probe(root.get("probe"))),
                List.copyOf(bad), List.copyOf(seqs));
    }

    private static JsonNode tree(byte[] body) {
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null || root.isMissingNode()) throw new BadBody("BAD_JSON");
            return root;
        } catch (IOException e) {
            throw new BadBody("BAD_JSON");
        }
    }

    private static List<String> probe(JsonNode raw) {
        JsonNode array = array(raw, "BAD_PROBE");
        if (array.size() > WorkRecordLimits.MAX_PROBES) throw new BadBody("BAD_PROBE");
        List<String> hashes = new ArrayList<>();
        for (JsonNode hash : array) {
            if (!hash.isTextual() || !REPO.matcher(hash.textValue()).matches()) throw new BadBody("BAD_PROBE");
            hashes.add(hash.textValue());
        }
        return List.copyOf(hashes);
    }

    /** 없거나 null이면 빈 배열. */
    private static JsonNode array(JsonNode raw, String reason) {
        if (absent(raw)) return JSON.createArrayNode();
        if (!raw.isArray()) throw new BadBody(reason);
        return raw;
    }

    private static Snapshot.Item item(long seq, JsonNode raw) {
        JsonNode session = raw.path("session");
        JsonNode lines = raw.path("lines");
        check(session.isObject());
        check(absent(lines) || lines.isMissingNode() || lines.isArray());
        check(lines.size() <= WorkRecordLimits.MAX_LINES);

        List<Snapshot.LineSignal> parsed = new ArrayList<>();
        for (JsonNode line : lines) parsed.add(line(line));
        return new Snapshot.Item(seq, session(session), List.copyOf(parsed));
    }

    private static Snapshot.SessionSignal session(JsonNode s) {
        return new Snapshot.SessionSignal(
                required(s, "id", ID), optional(s, "repo", REPO), activity(s),
                time(s, "activityAt"), time(s, "interviewAt"), time(s, "planWrittenAt"), time(s, "planExecAt"),
                time(s, "designAt"), time(s, "planApprovedAt"), time(s, "reportAt"), time(s, "newJobAt"),
                text(s, "docTitle", WorkRecordLimits.TITLE_MAX), text(s, "reportTitle", WorkRecordLimits.TITLE_MAX),
                text(s, "reportSummary", WorkRecordLimits.SUMMARY_MAX));
    }

    private static Snapshot.LineSignal line(JsonNode l) {
        check(l.isObject());
        Long seq = whole(l.get("seq"));
        check(seq != null && seq > 0);
        JsonNode dirty = l.path("dirty");
        check(dirty.isBoolean());
        Integer done = steps(l, "stepsDone");
        Integer total = steps(l, "stepsTotal");
        check((done == null) == (total == null));
        check(done == null || done <= total);
        return new Snapshot.LineSignal(seq, required(l, "repo", REPO), required(l, "checkout", ID), branch(l),
                required(l, "session", ID), time(l, "editedAt"), dirty.booleanValue(), optional(l, "ownSha", SHA),
                time(l, "ownAt"), text(l, "ownTitle", WorkRecordLimits.TITLE_MAX), done, total, time(l, "stepsAt"));
    }

    private static String branch(JsonNode line) {
        JsonNode v = line.path("branch");
        check(v.isTextual());
        String branch = v.textValue();
        int length = branch.codePointCount(0, branch.length());
        check(length >= 1 && length <= MAX_BRANCH);
        // git은 브랜치 이름에 제어 문자를 허용하지 않는다. NUL과 짝 없는 대리 문자는 DB에도 못 넣는다
        check(branch.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE));
        return branch;
    }

    private static WorkActivity activity(JsonNode session) {
        JsonNode v = session.get("activity");
        if (absent(v)) return null;
        for (WorkActivity activity : WorkActivity.values()) {
            if (v.isTextual() && activity.name().equals(v.textValue())) return activity;
        }
        throw new BadItem();
    }

    private static String required(JsonNode obj, String name, Pattern shape) {
        String value = optional(obj, name, shape);
        check(value != null);
        return value;
    }

    private static String optional(JsonNode obj, String name, Pattern shape) {
        JsonNode v = obj.get(name);
        if (absent(v)) return null;
        check(v.isTextual() && shape.matcher(v.textValue()).matches());
        return v.textValue();
    }

    private static String text(JsonNode obj, String name, int max) {
        JsonNode v = obj.get(name);
        if (absent(v)) return null;
        check(v.isTextual());
        return WorkRecordMasker.clean(v.textValue(), max);
    }

    private static OffsetDateTime time(JsonNode obj, String name) {
        JsonNode v = obj.get(name);
        if (absent(v)) return null;
        Long millis = whole(v);
        check(millis != null && millis >= 0 && millis <= MAX_TIME);
        return Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC);
    }

    private static Integer steps(JsonNode obj, String name) {
        JsonNode v = obj.get(name);
        if (absent(v)) return null;
        Long n = whole(v);
        check(n != null && n >= 0 && n <= MAX_STEPS);
        return n.intValue();
    }

    /** 정수 값만. 글자·소수는 바꿔 읽지 않는다. */
    private static Long whole(JsonNode v) {
        return v != null && v.isIntegralNumber() && v.canConvertToLong() ? v.longValue() : null;
    }

    private static boolean absent(JsonNode v) {
        return v == null || v.isNull();
    }

    private static void check(boolean ok) {
        if (!ok) throw new BadItem();
    }
}
