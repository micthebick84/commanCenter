package com.hamonsoft.netismaker.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.entity.TaskMcpSpec;
import com.hamonsoft.netismaker.git.RepoRef;

import java.util.List;
import java.util.Map;

/**
 * 워커가 인터뷰를 claim했을 때 받는 페이로드 (canonical — plan 02/03가 그대로 재사용).
 * claudeSessionId null → brainstorming 신규 시작, 있으면 resume.
 * workDir = resume 시 반드시 동일하게 써야 하는 cwd(레포 체크아웃 경로, 스파이크 02).
 * lastAnswer = resume 시 주입할 마지막 사용자 답변, replyToSeq = 그 답변이 응답한 question seq.
 * turns = 누적 컨텍스트.
 */
public record InterviewClaimResponse(
        long sessionId,
        String githubRepo,
        String githubBranch,
        String title,
        String description,
        String claudeSessionId,
        String currentPhase,
        String workDir,
        String lastAnswer,
        Integer replyToSeq,
        List<TaskMcpSpec> mcpsExtra,
        List<Turn> turns,
        String model,
        String effort,
        /** 세션 누적 SHADOW 비용. 인터뷰 서비스가 resume 턴의 SDK 누적 비용에서 이 값을 빼 이번 턴 비용을 구한다(2026-10-15). */
        double totalCostUsd,
        /**
         * 등록 시 업로드된 첨부(절대경로 — work_dir과 동일한 단일 호스트 전제). 항상 non-null.
         * INTERVIEW = 소유 task의 첨부, QUESTION = turn_seq null(킥오프) 첨부 (스펙 2026-09-13 §5.1).
         */
        List<AttachmentRef> attachments,
        /** 세션 종류 'INTERVIEW' | 'QUESTION' (InterviewKind.name()). 인터뷰 서비스가 Q&A 모드 판정에 사용. */
        String kind,
        /**
         * 질문 세션 첨부 루트 절대경로({dir}/question-{sid}) — 러너의 Read 게이트 두 번째 허용 루트.
         * INTERVIEW면 null (스펙 2026-09-13 §5.1).
         */
        String attachmentRoot,
        /** 정식 Git URL 스냅샷. null이면 GitHub로 간주(구버전 세션). */
        String gitUrl,
        /** "github" | "gitlab". */
        String repoHost,
        /** 세션이 선택한 DB 접속정보 id (스펙 2026-10-02 §5.4, 2026-10-14 §5 — INTERVIEW도). */
        List<Long> dbConnectionIds,
        /** 복호화된 접속정보 — InterviewWorkerController가 withDb로 채운다. ⚠️ 평문 비밀번호 포함, 로그 금지. */
        List<DbConnectionRef> dbConnections,
        /** 사용할 수 없는 연결 등 프롬프트에 붙일 안내 (비밀번호 없음). */
        List<String> dbNotices,
        /**
         * 질문·인터뷰 세션의 읽기 전용 참조 repo (스펙 2026-10-22 §4.4, 2026-10-24 §4.4) — InterviewService.claim이
         * withRefRepos로 채운다. 항상 non-null, 참조가 없으면 [].
         */
        List<ClaimRefRepo> refRepos,
        /**
         * 작업 인터뷰에서 참조를 대화 중 모두 뺐는지 (스펙 2026-10-24 §4.4·§5.2) — 마지막 참조 변경 메모가
         * '없음(전부 해제)'이고 지금 참조가 없을 때만 true. 그 밖(참조를 고른 적 없음·질문 세션 포함)은 false라
         * 프롬프트가 그대로다. InterviewService.claim이 withRefsCleared로 채운다.
         */
        boolean refsCleared,
        /**
         * 작업 타입 (스펙 2026-11-03 §5.1) — {@code TaskType} enum 이름('NEW_FEATURE'|'FEATURE_CHANGE'|'BUG_FIX'|'DB_WORK'),
         * 타입 없음·질문 세션은 null(키는 항상 나간다). 세션에 칸을 두지 않고 claim 때 작업 행에서 읽는다 —
         * InterviewService.claim이 withTaskType으로 채운다. 인터뷰 서비스는 모르는 값을 타입 없음으로 읽는다.
         */
        String taskType,
        /**
         * 구현 단계에서 개발 DB 쓰기가 열릴 연결의 표시 이름(claim DB 절과 같은 label) (스펙 2026-11-03 §5.1) — 쓰기 조건 1·3·4·5를 claim 시점에
         * 계산한 것이라 목록이 비면 인터뷰는 지금처럼 읽기 전용을 전제로 둔다. 항상 non-null, 질문 세션·쓸 연결이 없으면 [].
         * InterviewService.claim이 withWritableDbConnections로 채운다.
         */
        List<String> writableDbConnections,
        /**
         * 인터뷰 방식 (설계 2026-11-03-interview-superpowers-toggle §4) — false면 간단 인터뷰(superpowers 끔), 그 밖은 켬.
         * 세션의 {@code superpowers_enabled}를 {@code of}가 싣고, 컴팩트 생성자가 null을 TRUE로 읽는다(칸이 없는 쪽은 켬이다).
         * 아래 with* 사본 다섯 곳은 값을 그대로 실어 나른다 — 따로 with*는 없다(세션 값이 곧 claim 값).
         * 인터뷰 서비스는 QUESTION 세션에서 이 값을 보지 않는다.
         */
        Boolean superpowersEnabled,
        /**
         * 질문 세션 대화 중 제안 후보 — QuestionSuggestService.claimCandidates 결과를 컨트롤러가 withSuggest로 채운다.
         * null이면 제안할 것이 없다(기능 꺼짐·후보 없음·옛 API와 같은 뜻).
         */
        Suggest suggest,
        /** 질문 세션에 붙은 배포 작업 중 지금 쓸 수 있는 것 — 컨트롤러가 withDeploy로 채운다. 항상 non-null. 러너가 작업마다 deploy-<id> 서버를 만든다. */
        List<DeployTargetRef> deployTargets,
        /** 빼거나 못 불러온 배포 작업 안내(프롬프트에 붙일 문장). 항상 non-null. */
        List<String> deployNotices,
        /** 이번 claim의 순번(세션의 claim_seq) — 보고 엔드포인트가 되돌려 보내 지난 claim의 늦은 보고를 거른다. */
        int claimSeq,
        /**
         * claim을 보낸 인터뷰 서비스가 API와 같은 PC인지 (스펙 2026-12-18 §5.1) — API가 TCP 상대 주소(루프백)로 정해
         * InterviewService.claim이 withPlacement로 싣는다. 서비스는 이 값으로 경로·첨부·DB 도구를 고른다.
         * 평문 DB 접속정보를 실을지는 이 칸이 아니라 컨트롤러가 상대 주소로 직접 정한다.
         */
        boolean sameHost,
        /**
         * 대상 체크아웃의 루트 아래 폴더 키(InterviewWorkPaths.localKeyFor — workDir의 가운데 부분과 같은 값) (스펙 2026-12-18 §5.4).
         * 다른 PC의 서비스가 workDir 문자열을 잘라 쓰지 않고 자기 루트 아래 같은 규칙으로 경로를 만들게 한다.
         */
        String localKey,
        /**
         * 이어받은 질문 세션인지 (스펙 2026-12-18 §5.3) — 고정된 PC의 하트비트가 끊겨 다른 PC가 가져갔다. claudeSessionId는 비어 있고
         * 앞 문답(Claude 답변 턴)이 있다. 서비스는 resume하지 않고 첫 질문을 다시 묻지 않으며 description·turns·lastAnswer로 앞 문답을
         * 다시 조립한다. 이번 claim이 바꾼 것이 아니라 남은 상태로 정하므로, 이어받은 턴이 보고 전에 재큐돼 다시 claim돼도 참이다.
         */
        boolean takeover,
        /**
         * 이번 claim이 이어받기 안내 턴을 새로 남겼을 때만 그 턴의 seq, 아니면 null — 컨트롤러가 안내를 화면에 한 번만 밀 때 쓴다.
         * API 안에서만 쓰는 값이라 JSON에는 싣지 않는다(인터뷰 서비스 claim 모양은 그대로).
         */
        @JsonIgnore Integer takeoverNoteSeq,
        /**
         * 다른 PC의 인터뷰 서비스가 API의 읽기 전용 DB MCP(POST /mcp/db/{connectionId})를 부르는 데 쓰는 세션 단위 토큰과 연결 목록
         * (스펙 2026-12-18 §5.7). 루프백이 아닌 claim이고 쓸 수 있는 DB 연결이 하나 이상일 때만 non-null이다. 접속정보(host·user·password)는
         * 싣지 않는다. ⚠️ token은 평문이라 이 응답을 로그로 남기지 말 것. toString은 가린다.
         */
        RemoteDb dbMcp
) {
    /** 어느 경로로 생성돼도 non-null 계약 유지 (스펙 §5.4). */
    public InterviewClaimResponse {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        dbConnectionIds = dbConnectionIds == null ? List.of() : ((List<?>) dbConnectionIds).stream()
                .map(o -> ((Number) o).longValue()).toList();
        dbConnections = dbConnections == null ? List.of() : List.copyOf(dbConnections);
        dbNotices = dbNotices == null ? List.of() : List.copyOf(dbNotices);
        refRepos = refRepos == null ? List.of() : List.copyOf(refRepos);
        writableDbConnections = writableDbConnections == null ? List.of() : List.copyOf(writableDbConnections);
        superpowersEnabled = superpowersEnabled == null ? Boolean.TRUE : superpowersEnabled;
        deployTargets = deployTargets == null ? List.of() : List.copyOf(deployTargets);
        deployNotices = deployNotices == null ? List.of() : List.copyOf(deployNotices);
    }

    public RepoRef repoRef() {
        return RepoRef.fromSnapshot(githubRepo, gitUrl);
    }

    /** 제안 후보 묶음 — DB 연결(id·name·dbType)과 참조 repo(id·alias·hint)만, 접속정보·description은 싣지 않는다. */
    public record Suggest(List<DbCandidate> dbCandidates, List<RefCandidate> refCandidates) {
        public Suggest {
            dbCandidates = dbCandidates == null ? List.of() : List.copyOf(dbCandidates);
            refCandidates = refCandidates == null ? List.of() : List.copyOf(refCandidates);
        }
    }

    /** claim에 실리는 배포 작업 1개 — serverName은 deploy-<taskId>. headBranch·headSha는 null 가능. */
    public record DeployTargetRef(String serverName, long taskId, String label, String status,
                                  String headBranch, String headSha) {}

    /** 원격 DB 도구용 — 세션 단위 읽기 전용 토큰과 그 세션이 고른 연결(접속정보 없음). */
    public record RemoteDb(String token, List<RemoteDbRef> connections) {
        public RemoteDb {
            connections = connections == null ? List.of() : List.copyOf(connections);
        }

        @Override
        public String toString() {
            return "RemoteDb[token=**** connections=" + connections + "]";
        }
    }

    /** 원격 DB 연결 1개 — serverName은 db-<connectionId>. host·username·password는 없다. */
    public record RemoteDbRef(long connectionId, String serverName, String label, String dbType) {}

    public record DbCandidate(long id, String name, String dbType) {}

    /** 기본 브랜치는 러너에 필요 없다 — 제안 보고 검증은 API가 후보를 다시 계산해서 한다. */
    public record RefCandidate(long catalogId, String alias, String hint) {}

    /** attachments = 이 턴(user answer)에 첨부된 파일. 항상 non-null (QUESTION 외엔 []). */
    public record Turn(int seq, String role, String kind, String content, Integer replyToSeq,
                       List<AttachmentRef> attachments) {
        public Turn {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }
    }

    /**
     * contentType만 null 가능 — TS 타입도 string | null (스펙 §5.4).
     * extractedTextPath = Tika sidecar(.txt) 절대경로, 오피스 문서 + 추출 성공 시만 (그 외 null).
     * 슬라이드 그림(스펙 2026-10-27 §7): slideImagePaths = slide-001.png부터 렌더한 장수만큼의 절대경로,
     * slideTotalPages = 원본 장수(렌더 상한으로 잘렸으면 slideImagePaths보다 크다), mediaImagePaths = 원본 그림(이름순),
     * renderNote = 그림이 없는 이유(실패·정리됨·대기 시간 초과 — 없으면 null), inheritedFromQuestionId = 질문에서 이어받은
     * 작업 첨부면 그 질문 id. 두 목록은 항상 non-null.
     */
    public record AttachmentRef(long id, String fileName, String absolutePath,
                                String contentType, long sizeBytes, String extractedTextPath,
                                List<String> slideImagePaths, Integer slideTotalPages,
                                List<String> mediaImagePaths, String renderNote, Long inheritedFromQuestionId) {
        public AttachmentRef {
            slideImagePaths = slideImagePaths == null ? List.of() : List.copyOf(slideImagePaths);
            mediaImagePaths = mediaImagePaths == null ? List.of() : List.copyOf(mediaImagePaths);
        }

        /** 추출본 없는 첨부(작업 첨부·비오피스) — 기존 호출처 호환. */
        public AttachmentRef(long id, String fileName, String absolutePath, String contentType, long sizeBytes) {
            this(id, fileName, absolutePath, contentType, sizeBytes, null);
        }

        /** 슬라이드 그림 없는 첨부 — 기존 호출처 호환. */
        public AttachmentRef(long id, String fileName, String absolutePath, String contentType, long sizeBytes,
                             String extractedTextPath) {
            this(id, fileName, absolutePath, contentType, sizeBytes, extractedTextPath,
                    List.of(), null, List.of(), null, null);
        }
    }

    /**
     * 복호화된 DB 접속정보 (스펙 2026-10-02 §5.4) — 질문·인터뷰 세션 claim에서만, 내부 워커 API로만 나간다.
     * ⚠️ password 평문 포함: 이 레코드(와 이를 담은 claim 응답)를 로그·예외 메시지에 넣지 말 것. toString은 가린다.
     */
    public record DbConnectionRef(String serverName, String label, String dbType, String host, int port,
                                  String database, String username, String password) {
        @Override
        public String toString() {
            return "DbConnectionRef[" + serverName + " " + dbType + " " + host + ":" + port + "/" + database
                    + " user=" + username + " password=****]";
        }
    }

    /**
     * 질문·인터뷰 세션 참조 repo 1개 (스펙 2026-10-22 §4.4, 2026-10-24 §4.4) — 인터뷰 서비스(TS)가 이 필드 이름 그대로 읽는다.
     * githubRepo = GitHub owner/repo 또는 GitLab 프로젝트 전체 경로(RefRepo.path), repoHost = "github" | "gitlab",
     * dir = 체크아웃 절대경로({루트}/_refs/{세션 id}/{카탈로그 id} — 저장하지 않고 claim마다 같은 규칙으로 계산),
     * sha = 처음 받아 고정한 커밋(아직 안 받았으면 null).
     */
    public record ClaimRefRepo(Long catalogId, String alias, String githubRepo, String gitUrl, String repoHost,
                               String branch, String dir, String sha) {}

    /** 레거시 3-arg — 턴별 첨부 없음, attachmentRoot null (INTERVIEW 경로와 동일 형태). */
    public static InterviewClaimResponse of(InterviewSession s, List<InterviewTurn> turns,
                                            List<AttachmentRef> attachments) {
        return of(s, turns, attachments, Map.of(), null);
    }

    /** sameHost·localKey·takeover·takeoverNoteSeq는 예전 모양(같은 PC·키 없음·이어받기 아님·안내 없음) — InterviewService.claim이 withPlacement로 채운다. */
    public static InterviewClaimResponse of(InterviewSession s, List<InterviewTurn> turns,
                                            List<AttachmentRef> attachments,
                                            Map<Integer, List<AttachmentRef>> turnAttachments,
                                            String attachmentRoot) {
        String lastAnswer = null;
        Integer replyToSeq = null;
        for (int i = turns.size() - 1; i >= 0; i--) {
            InterviewTurn t = turns.get(i);
            if ("user".equals(t.getRole()) && "answer".equals(t.getKind())) {
                lastAnswer = t.getContent();
                replyToSeq = t.getReplyToSeq();
                break;
            }
        }
        Map<Integer, List<AttachmentRef>> byTurn = turnAttachments == null ? Map.of() : turnAttachments;
        List<Turn> mapped = turns.stream()
                .map(t -> new Turn(t.getSeq(), t.getRole(), t.getKind(), t.getContent(), t.getReplyToSeq(),
                        byTurn.get(t.getSeq())))
                .toList();
        double totalCostUsd = s.getTotalCostUsd() == null ? 0.0 : s.getTotalCostUsd().doubleValue();
        return new InterviewClaimResponse(
                s.getId(), s.getGithubRepo(), s.getGithubBranch(), s.getTitle(), s.getDescription(),
                s.getClaudeSessionId(), s.getCurrentPhase(), s.getWorkDir(),
                lastAnswer, replyToSeq,
                s.getMcpsExtra() == null ? List.of() : List.copyOf(s.getMcpsExtra()),
                mapped, s.getModel(), s.getEffort(), totalCostUsd, attachments, s.getKind().name(),
                attachmentRoot,
                s.getGitUrl(), RepoRef.fromSnapshot(s.getGithubRepo(), s.getGitUrl()).host(),
                s.getDbConnectionIds() == null ? List.of() : List.copyOf(s.getDbConnectionIds()), List.of(), List.of(),
                List.of(), false, null, List.of(), s.isSuperpowersEnabled(), null, List.of(), List.of(),
                s.getClaimSeq(), true, null, false, null, null);
    }

    /** DB 접속정보만 채운 사본 (스펙 §5.4). 참조 repo·refsCleared·taskType·writableDbConnections·superpowersEnabled는 그대로 실어 나른다. */
    public InterviewClaimResponse withDb(List<DbConnectionRef> refs, List<String> notices) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, refs, notices, refRepos,
                refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** 참조 repo만 채운 사본 (스펙 2026-10-22 §4.4). DB 접속정보·refsCleared·taskType·writableDbConnections·superpowersEnabled는 그대로 실어 나른다. */
    public InterviewClaimResponse withRefRepos(List<ClaimRefRepo> refs) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices, refs,
                refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** refsCleared만 바꾼 사본 (스펙 2026-10-24 §4.4). 나머지는 그대로 실어 나른다. */
    public InterviewClaimResponse withRefsCleared(boolean cleared) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, cleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** taskType만 바꾼 사본 (스펙 2026-11-03 §5.1). 나머지는 그대로 실어 나른다. */
    public InterviewClaimResponse withTaskType(String taskType) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** writableDbConnections만 바꾼 사본 (스펙 2026-11-03 §5.1). 나머지는 그대로 실어 나른다. null은 빈 목록. */
    public InterviewClaimResponse withWritableDbConnections(List<String> labels) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, labels, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** suggest만 바꾼 사본. 나머지는 그대로 실어 나른다. */
    public InterviewClaimResponse withSuggest(Suggest suggest) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** 같은 PC 여부·폴더 키·이어받기 표지·이번 claim의 안내 턴 seq만 바꾼 사본 (스펙 2026-12-18 §5.1~§5.4). 나머지는 그대로 실어 나른다. */
    public InterviewClaimResponse withPlacement(boolean sameHost, String localKey, boolean takeover, Integer takeoverNoteSeq) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets, deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** 배포 작업 대상·안내만 바꾼 사본. 나머지는 그대로 실어 나른다. null은 빈 목록. */
    public InterviewClaimResponse withDeploy(List<DeployTargetRef> targets, List<String> notices) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, targets, notices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }

    /** dbMcp만 바꾼 사본 (스펙 2026-12-18 §5.7). 나머지는 그대로 실어 나른다. */
    public InterviewClaimResponse withRemoteDbMcp(RemoteDb dbMcp) {
        return new InterviewClaimResponse(sessionId, githubRepo, githubBranch, title, description, claudeSessionId,
                currentPhase, workDir, lastAnswer, replyToSeq, mcpsExtra, turns, model, effort, totalCostUsd,
                attachments, kind, attachmentRoot, gitUrl, repoHost, dbConnectionIds, dbConnections, dbNotices,
                refRepos, refsCleared, taskType, writableDbConnections, superpowersEnabled, suggest, deployTargets,
                deployNotices, claimSeq, sameHost, localKey, takeover, takeoverNoteSeq, dbMcp);
    }
}
