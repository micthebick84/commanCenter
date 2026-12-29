package com.hamonsoft.netismaker.dto;

import com.hamonsoft.netismaker.entity.DeployConfig;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;

public class RepoCatalogDto {

    /** 사용자/관리자 조회 응답. */
    public record View(
            Long id,
            String alias,
            String gitUrl,
            String host,
            String ownerRepo,
            String defaultBranch,
            String description,
            boolean enabled,
            String createdBy,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            boolean artifactEnabled,
            String artifactPath,
            boolean prebuildEnabled,
            /** 미리 빌드 명령(관리자 입력). 일반 사용자 목록에서는 withoutPrebuildCommand()로 비운다. */
            String prebuildCommand,
            String prebuildArtifact,
            String prebuildToolchain,
            String noteFolder,
            boolean dbMigrationManaged,
            String dbScriptDir,
            boolean patchEnabled,
            /** 질문 레포 추천용 키워드(관리자 입력). 일반 사용자 목록에서는 withoutRouteHint()로 비운다. */
            String routeHint,
            /** 배포 설정(관리자 입력). 일반 사용자 목록에서는 withoutDeployConfig()로 비운다. */
            DeployConfig deployConfig,
            /** 공용 레포 표시 — 켜면 종료 때마다 작업 내용을 보고 노트 폴더를 고른다(스펙 2026-12-09). */
            boolean noteFolderPerTask
    ) {
        public static View of(RepoCatalogEntry e) {
            return new View(e.getId(), e.getAlias(), e.getGitUrl(), e.getHost(), e.getOwnerRepo(),
                    e.getDefaultBranch(), e.getDescription(), e.isEnabled(),
                    e.getCreatedBy(), e.getCreatedAt(), e.getUpdatedAt(), e.isArtifactEnabled(), e.getArtifactPath(),
                    e.isPrebuildEnabled(), e.getPrebuildCommand(), e.getPrebuildArtifact(), e.getPrebuildToolchain(),
                    e.getNoteFolder(), e.isDbMigrationManaged(), e.getDbScriptDir(), e.isPatchEnabled(),
                    e.getRouteHint(), e.getDeployConfig(), e.isNoteFolderPerTask());
        }

        /** 일반 사용자 목록용 — 관리자만 보는 추천 키워드를 비운 사본. */
        public View withoutRouteHint() {
            return new View(id, alias, gitUrl, host, ownerRepo, defaultBranch, description, enabled,
                    createdBy, createdAt, updatedAt, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain,
                    noteFolder, dbMigrationManaged, dbScriptDir, patchEnabled, null, deployConfig, noteFolderPerTask);
        }

        /** 일반 사용자 목록용 — 관리자만 보는 배포 설정을 비운 사본. */
        public View withoutDeployConfig() {
            return new View(id, alias, gitUrl, host, ownerRepo, defaultBranch, description, enabled,
                    createdBy, createdAt, updatedAt, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain,
                    noteFolder, dbMigrationManaged, dbScriptDir, patchEnabled, routeHint, null, noteFolderPerTask);
        }

        /** 일반 사용자 목록용 — 관리자가 입력하는 미리 빌드 명령을 비운 사본. 배포 로그에는 명령이 그대로 나온다. */
        public View withoutPrebuildCommand() {
            return new View(id, alias, gitUrl, host, ownerRepo, defaultBranch, description, enabled,
                    createdBy, createdAt, updatedAt, artifactEnabled, artifactPath,
                    prebuildEnabled, null, prebuildArtifact, prebuildToolchain,
                    noteFolder, dbMigrationManaged, dbScriptDir, patchEnabled, routeHint, deployConfig, noteFolderPerTask);
        }

        /** host/ownerRepo를 저장값 대신 현재 설정으로 재해석한 값으로 내보낸다(스펙 §3.3). */
        public static View of(RepoCatalogEntry e, String host, String ownerRepo) {
            return new View(e.getId(), e.getAlias(), e.getGitUrl(), host, ownerRepo,
                    e.getDefaultBranch(), e.getDescription(), e.isEnabled(),
                    e.getCreatedBy(), e.getCreatedAt(), e.getUpdatedAt(), e.isArtifactEnabled(), e.getArtifactPath(),
                    e.isPrebuildEnabled(), e.getPrebuildCommand(), e.getPrebuildArtifact(), e.getPrebuildToolchain(),
                    e.getNoteFolder(), e.isDbMigrationManaged(), e.getDbScriptDir(), e.isPatchEnabled(),
                    e.getRouteHint(), e.getDeployConfig(), e.isNoteFolderPerTask());
        }
    }

    /** 관리자 등록/수정 요청. gitUrl 은 전체 URL / owner/repo / scp-ssh 모두 허용(서버가 정규화). */
    public record UpsertRequest(
            @NotBlank
            @Size(max = 100)
            String alias,

            @NotBlank
            @Size(max = 1000)
            String gitUrl,

            @Size(max = 255)
            String defaultBranch,

            String description,

            Boolean enabled,

            /** 종료 산출물 보관 (스펙 2026-10-14 §3). null이면 산출물 설정(경로 포함)을 바꾸지 않는다. */
            Boolean artifactEnabled,

            @Size(max = 500)
            String artifactPath,

            /** 배포 전 미리 빌드 (스펙 2026-10-28 §4). null이면 미리 빌드 4개 값을 바꾸지 않는다. */
            Boolean prebuildEnabled,

            @Size(max = 4000)
            String prebuildCommand,

            @Size(max = 500)
            String prebuildArtifact,

            @Size(max = 50)
            String prebuildToolchain,

            /** 종료 노트 폴더 (스펙 2026-10-28 close-note-folder §3-1). 수정 때 null이면 그대로, 공백이면 비움. */
            @Size(max = 500)
            String noteFolder,

            /** 자동 마이그레이션 레포 표시 (스펙 2026-11-03 task-type-db-write §6.8). null이면 그대로 둔다. */
            Boolean dbMigrationManaged,

            /** 구현 단계 DB 쓰기 SQL 스크립트 폴더 (같은 스펙 §6.6). 수정 때 null이면 그대로, 빈 문자열이면 비움(기본 폴더). */
            @Size(max = 255)
            String dbScriptDir,

            /** 종료 부분 패치 (스펙 2026-11-10). null이면 그대로 둔다. 켜려면 미리 빌드 명령이 있어야 한다. */
            Boolean patchEnabled,

            /** 질문 레포 추천용 키워드 (스펙 2026-11-20 §6.4). 수정 때 null이면 그대로, 공백이면 비움. */
            @Size(max = 500)
            String routeHint,

            /** 배포 설정 (스펙 2026-11-24 §9). 수정 때 null이면 그대로, 비어 있으면 비움. */
            DeployConfig deployConfig,

            /** 공용 레포 표시 — 종료 때마다 노트 폴더를 작업별로 고른다 (스펙 2026-12-09). null이면 그대로 둔다(등록은 꺼짐). */
            Boolean noteFolderPerTask
    ) {
        /** 공용 레포 표시 칸 도입 전 17개 인자 — 기존 호출부·테스트 호환(표시 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain,
                             String noteFolder, Boolean dbMigrationManaged, String dbScriptDir,
                             Boolean patchEnabled, String routeHint, DeployConfig deployConfig) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, noteFolder,
                    dbMigrationManaged, dbScriptDir, patchEnabled, routeHint, deployConfig, null);
        }

        /** 배포 설정 칸 도입 전 16개 인자 — 기존 호출부·테스트 호환(배포 설정 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain,
                             String noteFolder, Boolean dbMigrationManaged, String dbScriptDir,
                             Boolean patchEnabled, String routeHint) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, noteFolder,
                    dbMigrationManaged, dbScriptDir, patchEnabled, routeHint, null);
        }

        /** 추천 키워드 칸 도입 전 15개 인자 — 기존 호출부·테스트 호환(추천 키워드 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain,
                             String noteFolder, Boolean dbMigrationManaged, String dbScriptDir,
                             Boolean patchEnabled) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, noteFolder,
                    dbMigrationManaged, dbScriptDir, patchEnabled, null);
        }

        /** 부분 패치 칸 도입 전 14개 인자 — 기존 호출부·테스트 호환(부분 패치 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain,
                             String noteFolder, Boolean dbMigrationManaged, String dbScriptDir) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, noteFolder,
                    dbMigrationManaged, dbScriptDir, null);
        }

        /** DB 쓰기 칸 도입 전 12개 인자 — 기존 호출부·테스트 호환(자동 마이그레이션 표시·스크립트 폴더 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain,
                             String noteFolder) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, noteFolder, null, null, null);
        }

        /** 노트 폴더 도입 전 11개 인자 — 기존 호출부·테스트 호환(노트 폴더 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath, Boolean prebuildEnabled,
                             String prebuildCommand, String prebuildArtifact, String prebuildToolchain) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    prebuildEnabled, prebuildCommand, prebuildArtifact, prebuildToolchain, null);
        }

        /** 미리 빌드 설정 도입 전 7개 인자 — 기존 호출부·테스트 호환(미리 빌드 설정 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled,
                             Boolean artifactEnabled, String artifactPath) {
            this(alias, gitUrl, defaultBranch, description, enabled, artifactEnabled, artifactPath,
                    null, null, null, null);
        }

        /** 산출물 설정 도입 전 5개 인자 — 기존 호출부·테스트 호환(산출물·미리 빌드 설정 유지). */
        public UpsertRequest(String alias, String gitUrl, String defaultBranch, String description, Boolean enabled) {
            this(alias, gitUrl, defaultBranch, description, enabled, null, null);
        }
    }

    /** 라이브 도달성 체크 결과(비영속 — DB에 헬스 저장 안 함). */
    public record CheckResult(boolean reachable, String defaultBranch, int branchCount, String error) {}
}
