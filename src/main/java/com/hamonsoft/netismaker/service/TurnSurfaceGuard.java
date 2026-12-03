package com.hamonsoft.netismaker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 워커가 질문 보고에 실어 온 입력 폼(A2UI {@code createSurface} 메시지)의 상한 가드 (스펙 2026-12-03 §6).
 *
 * <p>크기·컴포넌트 수·깊이·선택지 수와 "걸어 볼 수 있는 모양"만 확인한다 — 부품 종류나 속성 같은 <b>의미는 검증하지 않는다</b>
 * (렌더러가 최종 방어선, §7). 통과하면 받은 맵을 그대로 돌려주고, 그렇지 않으면 경고 로그 한 줄을 남기고 null을 돌려준다.
 * 호출자(recordQuestion)는 null이면 surface만 버리고 질문 턴은 정상 저장한다.
 *
 * <p>상한: UTF-8 직렬화 16KB · 컴포넌트 40개 · 깊이 4(root = 0, {@code children} id 배열과 {@code child} id 하나를 따라 센 간선 수) ·
 * ChoicePicker 하나당 선택지 12개. 모양: {@code createSurface}가 객체, {@code components}가 객체 배열(각각 문자열 {@code id}, 중복 없음),
 * {@code root} 존재, 모든 {@code children}·{@code child}가 존재하는 id를 가리키고 순환이 없다.
 * 어떤 모양이 와도 던지지 않는다 — 이 검사가 던지면 질문 턴 전체가 사라지므로 걸어 볼 수 없으면 null이다.
 */
@Slf4j
public final class TurnSurfaceGuard {

    static final int MAX_BYTES = 16 * 1024;
    static final int MAX_COMPONENTS = 40;
    static final int MAX_DEPTH = 4;
    static final int MAX_OPTIONS = 12;

    private static final ObjectMapper JSON = new ObjectMapper();

    private TurnSurfaceGuard() {}

    /** 상한 안이면 받은 맵 그대로, null·모양 불량·상한 초과·순환이면 null(경고 로그 한 줄). null 입력은 로그 없이 null — 보통의 질문이다. */
    public static Map<String, Object> sanitize(Map<String, Object> raw) {
        if (raw == null) return null;
        try {
            check(raw);
            return raw;
        } catch (Reject e) {
            log.warn("질문 턴 surface를 버립니다: {}", e.getMessage());
        } catch (Exception e) {
            log.warn("질문 턴 surface를 버립니다: 검사 중 예외 {}", e.toString());
        }
        return null;
    }

    /** 거절 사유 — 던지는 쪽은 {@link #check} 안뿐이고 {@link #sanitize}가 잡아 로그만 남긴다. */
    private static final class Reject extends Exception {
        Reject(String reason) {
            super(reason, null, false, false);
        }
    }

    private static void check(Map<String, Object> raw) throws Exception {
        byte[] bytes = JSON.writeValueAsBytes(raw);
        if (bytes.length > MAX_BYTES) throw new Reject("크기 " + bytes.length + "B (상한 " + MAX_BYTES + "B)");

        if (!(raw.get("createSurface") instanceof Map<?, ?> create)) throw new Reject("createSurface가 객체가 아님");
        if (!(create.get("components") instanceof List<?> components)) throw new Reject("components가 배열이 아님");
        if (components.size() > MAX_COMPONENTS) {
            throw new Reject("컴포넌트 " + components.size() + "개 (상한 " + MAX_COMPONENTS + "개)");
        }

        Map<String, Map<?, ?>> byId = new HashMap<>();
        for (Object o : components) {
            if (!(o instanceof Map<?, ?> c)) throw new Reject("컴포넌트가 객체가 아님");
            if (!(c.get("id") instanceof String id)) throw new Reject("컴포넌트 id가 문자열이 아님");
            if (byId.put(id, c) != null) throw new Reject("컴포넌트 id 중복: " + id);
            if ("ChoicePicker".equals(c.get("component")) && c.get("options") instanceof List<?> options
                    && options.size() > MAX_OPTIONS) {
                throw new Reject("ChoicePicker " + id + " 선택지 " + options.size() + "개 (상한 " + MAX_OPTIONS + "개)");
            }
        }
        if (!byId.containsKey("root")) throw new Reject("root 컴포넌트가 없음");

        // 모든 컴포넌트에서 걸어 순환·없는 id를 잡는다(root에서 닿지 않는 것 포함). 깊이는 root 기준.
        Map<String, Integer> heights = new HashMap<>();
        for (String id : byId.keySet()) height(id, byId, heights, new HashSet<>());
        int depth = heights.get("root");
        if (depth > MAX_DEPTH) throw new Reject("깊이 " + depth + " (상한 " + MAX_DEPTH + ")");
    }

    /** id에서 가장 깊은 자손까지의 간선 수(메모). 길 위에 다시 만나면 순환, 없는 id를 가리키면 거절. 컴포넌트가 40개 이하라 재귀가 얕다. */
    private static int height(String id, Map<String, Map<?, ?>> byId, Map<String, Integer> heights, Set<String> path)
            throws Reject {
        Integer known = heights.get(id);
        if (known != null) return known;
        if (!path.add(id)) throw new Reject("children·child 순환: " + id);
        int height = 0;
        for (String childId : childIds(id, byId.get(id))) {
            if (!byId.containsKey(childId)) throw new Reject("없는 id를 가리킴: " + id + " → " + childId);
            height = Math.max(height, 1 + height(childId, byId, heights, path));
        }
        path.remove(id);
        heights.put(id, height);
        return height;
    }

    /** 컴포넌트가 가리키는 자식 id — {@code children}(문자열 배열)과 {@code child}(문자열). 그 밖의 모양(템플릿 자식 등)은 걸을 수 없어 거절. */
    private static List<String> childIds(String id, Map<?, ?> component) throws Reject {
        List<String> ids = new ArrayList<>();
        Object children = component.get("children");
        if (children != null) {
            if (!(children instanceof List<?> list)) throw new Reject("children가 배열이 아님: " + id);
            for (Object o : list) {
                if (!(o instanceof String s)) throw new Reject("children 원소가 id 문자열이 아님: " + id);
                ids.add(s);
            }
        }
        Object child = component.get("child");
        if (child != null) {
            if (!(child instanceof String s)) throw new Reject("child가 id 문자열이 아님: " + id);
            ids.add(s);
        }
        return ids;
    }
}
