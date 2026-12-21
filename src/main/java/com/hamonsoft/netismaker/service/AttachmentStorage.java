package com.hamonsoft.netismaker.service;

import com.hamonsoft.netismaker.util.FileDeletion;
import com.hamonsoft.netismaker.util.FileTrees;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 첨부파일의 파일시스템 전담 컴포넌트 (스펙 §6). DB 메타는 TaskService가,
 * 디스크(검증·경로·쓰기·resolve·삭제)는 여기서만 다룬다.
 *
 * 저장 상대경로 = task-{taskId}/{ordinal}-{sanitized}. ordinal은 업로드 순번(1..N) —
 * 첨부는 등록 트랜잭션에서만 생성되고 추가/삭제가 없어(스펙 §2) 순번이 영구히 유일하다.
 */
@Slf4j
@Component
@Profile("api")
public class AttachmentStorage {

    /** 실행파일류만 차단 — 종류 제한 없음이 요구사항 (스펙 §2). */
    static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "dll", "so", "dylib", "bat", "cmd", "sh", "ps1",
            "msi", "scr", "com", "pif", "vbs", "app");

    private final Path root;
    private final int maxFiles;
    private final int maxFileSizeMb;
    private final int maxTotalSizeMb;

    public AttachmentStorage(
            @Value("${app.attachment.dir:${user.home}/netis-maker/attachments}") String dir,
            @Value("${app.attachment.max-files:10}") int maxFiles,
            @Value("${app.attachment.max-file-size-mb:20}") int maxFileSizeMb,
            @Value("${app.attachment.max-total-size-mb:50}") int maxTotalSizeMb) {
        this.root = Path.of(dir).toAbsolutePath().normalize();
        this.maxFiles = maxFiles;
        this.maxFileSizeMb = maxFileSizeMb;
        this.maxTotalSizeMb = maxTotalSizeMb;
    }

    /** 한도·확장자·빈파일 검증. 위반 시 400 + 한국어 메시지 (스펙 §6.1 순서). */
    public void validate(List<MultipartFile> files) {
        validate(files, 0);
    }

    /** keptCount = 이미 붙어 있고 남는 첨부 수 — 개수 한도는 (남는 수 + 새 파일 수)로 본다(요청 수정). */
    public void validate(List<MultipartFile> files, int keptCount) {
        if (keptCount + files.size() > maxFiles) {
            throw new TaskException(HttpStatus.BAD_REQUEST,
                    "첨부는 최대 " + maxFiles + "개까지 가능합니다");
        }
        long totalBytes = 0;
        for (MultipartFile f : files) {
            String name = f.getOriginalFilename();
            if (f.isEmpty()) {
                throw new TaskException(HttpStatus.BAD_REQUEST,
                        "빈 파일(0바이트)은 첨부할 수 없습니다: " + name);
            }
            if (f.getSize() > (long) maxFileSizeMb * 1024 * 1024) {
                throw new TaskException(HttpStatus.BAD_REQUEST,
                        "파일당 " + maxFileSizeMb + "MB 이하만 첨부할 수 있습니다: " + name);
            }
            // 검증은 반드시 "디스크에 실제로 남을 이름"에서 확장자를 뽑는다. 원본 이름으로
            // 뽑으면 "evil.sh " / "evil.exe<제어문자>" / "evil.sh." 처럼 sanitize가 되살리는
            // 차단 확장자가 검증을 통과해 버린다(우회).
            String ext = extensionOf(sanitize(name));
            if (BLOCKED_EXTENSIONS.contains(ext)) {
                throw new TaskException(HttpStatus.BAD_REQUEST,
                        "허용되지 않는 파일 형식입니다: ." + ext);
            }
            totalBytes += f.getSize();
        }
        if (totalBytes > (long) maxTotalSizeMb * 1024 * 1024) {
            throw new TaskException(HttpStatus.BAD_REQUEST,
                    "첨부 합계는 " + maxTotalSizeMb + "MB 이하여야 합니다");
        }
    }

    private static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        // Locale.ROOT 고정 — 기본 로케일이 터키어면 'I'가 점 없는 'ı'로 내려가
        // "MSI"/"PIF"/"DYLIB"가 블록리스트와 어긋나 통과한다.
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * 파일명 정리: 경로 구분자 뒤만 취하고, '..'/제어문자 제거, 뒤쪽 공백·마침표 제거,
     * UTF-8 240바이트 제한(확장자가 뒤에 있으므로 뒤쪽 보존), 빈 결과는 "file".
     */
    static String sanitize(String name) {
        String base = name == null ? "" : name;
        base = base.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.replace("..", "");
        base = base.replaceAll("\\p{Cntrl}", "");
        base = base.trim();
        // 끝의 공백·마침표는 함께 제거 — "evil.sh." 처럼 확장자를 감추는 형태를 없애고,
        // Windows에서 실제 파일명이 되지 못하는 표기도 정리한다. 마침표만 떼면 그 밑에 깔린
        // 공백이 다시 꼬리로 드러나("evil.exe ." → "evil.exe ") 확장자가 "exe "가 되어
        // 블록리스트를 빠져나가므로, 둘을 한 번에 제거해야 한다.
        base = stripTrailingBlanksAndDots(base);
        base = truncateTailToBytes(base, MAX_FILENAME_BYTES);
        if (base.isBlank()) base = "file";
        return base;
    }

    /**
     * 꼬리의 공백·마침표를 제거한다. 정규식 "[\s.]+$" 와 결과는 같지만 시간이 선형이다.
     *
     * 정규식을 쓰면 안 되는 이유: 매치에 실패할 때마다 시작 위치를 한 칸 옮겨 런 전체를 다시
     * 훑어 2차식이 된다. 파일명 길이는 multipart part 헤더 상한(10,240바이트)까지 열려 있고
     * 첨부 1건당 sanitize 가 3회 호출되므로(TaskService: validate/relativePath/저장명), 최대
     * 10개 첨부면 30회 — 공백을 길게 채운 요청 하나로 워커 스레드를 수 초 점유할 수 있다.
     *
     * 문자 집합은 Java 정규식 \s 와 동일하게 유지한다([ \t\n\x0B\f\r]).
     * NBSP(U+00A0) 같은 비ASCII 공백은 여기서도, \p{Cntrl} 치환에서도 걸리지 않는다 —
     * 수정 전부터 같았고 이 메서드로 좁히거나 넓히지 않는다(후속 하드닝 대상).
     */
    private static String stripTrailingBlanksAndDots(String s) {
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '.' || c == ' ' || c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r') {
                end--;
            } else {
                break;
            }
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    /** 파일명 상한(바이트). ext4/xfs는 255바이트 — "{ordinal}-" 접두사 여유를 두고 240. */
    static final int MAX_FILENAME_BYTES = 240;

    /**
     * UTF-8 바이트 기준으로 뒤쪽(확장자 포함)을 보존하며 자른다. 글자수가 아니라 바이트여야
     * 하는 이유: 한글은 UTF-8 3바이트라 200"자"는 최대 600바이트 — Linux(ext4) 255바이트
     * 한도를 넘어 macOS 개발기에서만 통과하고 서버에서 500이 난다.
     * 코드포인트 경계에서만 잘라 서로게이트 페어(이모지 등)가 쪼개지지 않는다.
     */
    private static String truncateTailToBytes(String s, int maxBytes) {
        if (s.getBytes(StandardCharsets.UTF_8).length <= maxBytes) return s;
        int bytes = 0;
        int idx = s.length();
        while (idx > 0) {
            int cp = s.codePointBefore(idx);
            int cpBytes = utf8Length(cp);
            if (bytes + cpBytes > maxBytes) break;
            bytes += cpBytes;
            idx -= Character.charCount(cp);
        }
        return s.substring(idx);
    }

    private static int utf8Length(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        if (codePoint < 0x10000) return 3;
        return 4;
    }

    public String relativePath(long taskId, int ordinal, String originalFilename) {
        return "task-" + taskId + "/" + ordinal + "-" + sanitize(originalFilename);
    }

    // ── 요청 게시판 개발 요청 첨부 ──

    /** 요청 첨부 루트(상대) = request-{id}. 요청 취소 때 통째로 지운다. */
    public String requestRootRelative(long requestId) {
        return "request-" + requestId;
    }

    /** 요청 첨부 상대경로 = request-{id}/{ordinal}-{sanitized}. 순번은 그 요청의 최대 순번 + 1부터. */
    public String relativePathForRequest(long requestId, int ordinal, String originalFilename) {
        return requestRootRelative(requestId) + "/" + ordinal + "-" + sanitize(originalFilename);
    }

    // ── 질문 세션 첨부 (스펙 2026-09-13 §5.2) ──────────────────────────────────

    /** 질문 세션 첨부 루트(상대) = question-{sid}. claim의 attachmentRoot(절대)는 absolutePathOf(이 값). */
    public String questionRootRelative(long sessionId) {
        return "question-" + sessionId;
    }

    /**
     * 질문 첨부 상대경로 = question-{sid}/{create|turnSeq}/{ordinal}-{sanitized}.
     * 순번은 메시지(등록=create, 추가 질문=그 답변 turn seq) 하위 디렉터리로 격리 → 턴을 넘나드는 충돌 없음.
     */
    public String relativePathForQuestion(long sessionId, Integer turnSeq, int ordinal, String originalFilename) {
        String message = turnSeq == null ? "create" : String.valueOf(turnSeq);
        return questionRootRelative(sessionId) + "/" + message + "/" + ordinal + "-" + sanitize(originalFilename);
    }

    /** Tika sidecar 경로 = 원본 상대경로 + ".txt" (원본 옆에 나란히 — 정리 시 함께 삭제). */
    public String extractedTextRelativePath(String relativePath) {
        return relativePath + ".txt";
    }

    /** 추출 텍스트(sidecar) 기록 — UTF-8. 루트 탈출은 resolve가 404로 막는다. */
    public void writeText(String relativePath, String text) {
        Path target = resolve(relativePath);
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(target, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new TaskException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "첨부 추출 텍스트 저장에 실패했습니다: " + e.getMessage());
        }
    }

    public void write(String relativePath, MultipartFile file) {
        Path target = resolve(relativePath);
        try {
            Files.createDirectories(target.getParent());
            file.transferTo(target);
        } catch (IOException e) {
            throw new TaskException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "첨부 파일 저장에 실패했습니다: " + e.getMessage());
        }
    }

    /** 슬라이드 그림 폴더 상대경로 = 원본 상대경로 + ".render" (원본 옆 — 소유자 폴더 정리 때 함께 지워진다, 스펙 2026-10-27 §5.1). */
    public String renderDirRelativePath(String relativePath) {
        return relativePath + ".render";
    }

    /** 슬라이드 렌더링 작업 폴더의 부모 — {첨부 루트}/.render-work (스펙 2026-10-27 §6). 변환마다 하위에 uuid 폴더를 만들고 지운다. */
    public Path renderWorkRoot() {
        return root.resolve(".render-work");
    }

    /**
     * 링크가 아닌 일반 파일이나 폴더가 있는지 (질문 → 작업 승계의 원본·sidecar·.render 확인, 스펙 2026-10-27 §7.5).
     * 심볼릭 링크·정션이면 거짓 — 따라가서 복사하지 않는다. 루트를 벗어나는 경로도 거짓.
     */
    public boolean exists(String relativePath) {
        Path p;
        try {
            p = resolve(relativePath);
        } catch (TaskException e) {
            return false;
        }
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isRegularFile() || isPlainDirectory(a);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 파일 또는 폴더를 새 경로로 복사한다 (질문 → 작업 승계, 스펙 2026-10-27 §7.5). 대상은 아직 없어야 하고(덮어쓰지 않음),
     * 링크·정션은 따라가지 않고 건너뛴다(일반 파일·폴더만 복사). 실패하면 500 — 반쯤 복사된 대상은 호출자가
     * 정리 목록으로 지운다(deleteQuietly는 폴더도 트리째 지운다).
     */
    public void copyTree(String fromRelativePath, String toRelativePath) {
        Path from = resolve(fromRelativePath);
        Path to = resolve(toRelativePath);
        try {
            Files.createDirectories(to.getParent());
            BasicFileAttributes rootAttrs = Files.readAttributes(from, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (rootAttrs.isRegularFile()) {
                Files.copy(from, to, LinkOption.NOFOLLOW_LINKS);
                return;
            }
            if (!isPlainDirectory(rootAttrs)) {
                throw new IOException("일반 파일·폴더가 아님(심볼릭 링크·정션 등): " + fromRelativePath);
            }
            Files.walkFileTree(from, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                    if (a.isOther() || a.isSymbolicLink()) {
                        log.warn("첨부 복사: 링크·정션은 건너뜀: {}", d);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Files.createDirectory(to.resolve(from.relativize(d).toString()));   // 대상이 이미 있으면 실패
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes a) throws IOException {
                    if (a.isRegularFile()) {
                        Files.copy(file, to.resolve(from.relativize(file).toString()), LinkOption.NOFOLLOW_LINKS);
                    } else {
                        log.warn("첨부 복사: 일반 파일이 아니라 건너뜀(링크 등): {}", file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                    // 대상이 없는 정션은 walker가 대상 쪽 폴더를 열다 실패해 여기로 온다(FileTrees.deleteTree 주석) — 링크면 건너뛴다
                    BasicFileAttributes a;
                    try {
                        a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException e) {
                        throw exc;
                    }
                    if (a.isSymbolicLink() || a.isOther()) {
                        log.warn("첨부 복사: 링크·정션은 건너뜀: {}", file);
                        return FileVisitResult.CONTINUE;
                    }
                    throw exc;
                }
            });
        } catch (IOException e) {
            throw new TaskException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "첨부 파일 복사에 실패했습니다: " + e.getMessage());
        }
    }

    /** 루트 하위임을 재확인(디렉터리 탈출 이중 방어, 스펙 §5.3). */
    public Path resolve(String relativePath) {
        Path p = root.resolve(relativePath).normalize();
        if (!p.startsWith(root)) throw TaskException.notFound();
        return p;
    }

    /**
     * 첨부 루트 안의 일반 파일인가 — 원격 PC 내려받기용 (스펙 2026-12-18 §5.5). 정규화한 절대경로가 루트 아래이고, 링크가 아닌
     * 일반 파일이며, 중간 폴더가 링크여도 실제 경로가 루트 밖으로 나가지 않을 때만 true. 어느 쪽이든 이유는 알리지 않는다.
     */
    public boolean isRegularFileUnderRoot(Path p) {
        try {
            Path n = p.toAbsolutePath().normalize();
            if (!n.startsWith(root)) return false;
            if (!Files.isRegularFile(n, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
            return n.toRealPath().startsWith(root.toRealPath());
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    public String absolutePathOf(String relativePath) {
        return resolve(relativePath).toString();
    }

    /**
     * 롤백 시 best-effort 정리 — 실패는 무시하되 원인은 남긴다 (tx는 이미 롤백 경로).
     * 파일만 지우고 상위 디렉터리는 남긴다 — 소유 행까지 롤백된 task-{id}/·question-{sid}/는
     * AttachmentCleanupJob이 고아로 회수한다. 대상이 폴더(슬라이드 그림 ….render 등)면 트리째 지운다 — 링크·정션은
     * 따라가지 않는다(FileTrees.deleteTree).
     */
    public void deleteQuietly(String relativePath) {
        try {
            Path target = resolve(relativePath);
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                FileTrees.DeleteResult r = FileTrees.deleteTree(target);
                if (r.failures() > 0) {
                    log.warn("첨부 폴더 일부 삭제 실패(무시): relativePath={}, 실패 {}개", relativePath, r.failures());
                }
                return;
            }
            Files.deleteIfExists(target);
        } catch (IOException | RuntimeException e) {
            // best-effort: 잔존 파일은 무해(메타가 롤백되어 참조 불가)하지만, 운영자가
            // 고아 파일을 추적할 수 있도록 원인은 로그로 남긴다.
            log.warn("첨부 파일 삭제 실패(무시): relativePath={}", relativePath, e);
        }
    }

    // ── 보존 기간 정리 (AttachmentCleanupJob) ──────────────────────────────────

    /**
     * 루트 바로 아래 스캔 결과. dirs = 정규형 이름(task-{id}/question-{id})의 실제 디렉터리,
     * skipped = 그 밖의 항목 수(패턴 불일치·심볼릭 링크·정션·일반 파일).
     */
    public record OwnerDirScan(List<AttachmentCleanupPlanner.OwnerDir> dirs, int skipped) {}

    /** 루트가 없으면(첨부가 한 번도 없었음) 빈 결과. 링크·정션은 따라가지 않는다 — 이름이 맞아도 링크·정션이면 skipped. */
    public OwnerDirScan scanOwnerDirectories() throws IOException {
        if (!Files.isDirectory(root)) return new OwnerDirScan(List.of(), 0);
        List<AttachmentCleanupPlanner.OwnerDir> dirs = new ArrayList<>();
        int skipped = 0;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException e) {
                    // 스캔 도중 사라졌거나 권한 문제 — 이 항목만 건너뛴다(다음 주기에 재판정).
                    skipped++;
                    log.warn("첨부 정리: 속성 조회 실패 — 건너뜀: {} ({})", child, e.toString());
                    continue;
                }
                Optional<AttachmentCleanupPlanner.OwnerDir> dir =
                        AttachmentCleanupPlanner.parse(name, attrs.lastModifiedTime().toInstant());
                if (dir.isEmpty()) {
                    skipped++;
                    log.debug("첨부 정리: 대상 패턴 아님 — 건너뜀: {}", name);
                } else if (!isPlainDirectory(attrs)) {
                    skipped++;
                    log.warn("첨부 정리: 디렉터리가 아님(심볼릭 링크·정션 등) — 건너뜀: {}", child);
                } else {
                    dirs.add(dir.get());
                }
            }
        }
        return new OwnerDirScan(dirs, skipped);
    }

    /**
     * 소유 디렉터리를 통째로 지우고 해제한 바이트(일반 파일 합계)를 돌려준다.
     * 방어: 정규형 이름 재확인 + 루트 직속 containment + 삭제 직전 링크/정션/디렉터리 재검사.
     * walkFileTree는 FOLLOW_LINKS 없이 돌므로 하위의 심볼릭 링크는 visitFile로 와서 링크 자체만 지워진다.
     * 하위의 Windows 정션(mklink /J)은 NOFOLLOW_LINKS로도 isDirectory라 그대로 두면 안으로 내려가 대상(루트 밖)을
     * 지우므로, preVisitDirectory에서 isOther면 링크만 지우고 SKIP_SUBTREE 한다(RepoCacheCleanupJob.deleteTree와 같은 규칙).
     * Windows 읽기 전용 속성이 붙은 항목은 FileDeletion이 속성을 풀고 지운다(RepoCacheCleanupJob과 같은 규칙).
     */
    public long deleteOwnerDirectory(AttachmentCleanupPlanner.OwnerDir dir) throws IOException {
        if (AttachmentCleanupPlanner.parse(dir.name(), null).isEmpty()) {
            throw new IllegalArgumentException("정리 대상 이름이 아닙니다: " + dir.name());
        }
        Path target = root.resolve(dir.name()).normalize();
        if (!target.startsWith(root) || !root.equals(target.getParent())) {
            throw new IllegalArgumentException("첨부 루트 직속 경로가 아닙니다: " + target);
        }
        BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!isPlainDirectory(attrs)) {
            throw new IOException("디렉터리가 아님(심볼릭 링크·정션 등) — 삭제 거부: " + target);
        }
        long[] freed = {0};
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                if (a.isOther()) {
                    // Windows 정션 등 리파스 포인트 — 대상 쪽으로 내려가지 않고 링크 자체만 지운다
                    FileDeletion.deleteClearingReadOnly(d);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes a) throws IOException {
                if (a.isRegularFile()) freed[0] += a.size();
                FileDeletion.deleteClearingReadOnly(file);   // Windows 읽기 전용 속성이면 풀고 지운다
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                if (exc != null) throw exc;
                FileDeletion.deleteClearingReadOnly(d);
                return FileVisitResult.CONTINUE;
            }
        });
        return freed[0];
    }

    /**
     * NOFOLLOW_LINKS로 읽은 속성이 링크가 아닌 실제 디렉터리인지. Windows 정션은 isSymbolicLink=false·isDirectory=true라
     * isOther(리파스 포인트)까지 봐야 걸러진다.
     */
    private static boolean isPlainDirectory(BasicFileAttributes attrs) {
        return attrs.isDirectory() && !attrs.isSymbolicLink() && !attrs.isOther();
    }
}
