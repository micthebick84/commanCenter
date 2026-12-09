package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

/**
 * 관리자 큐레이션 레포 카탈로그 엔트리.
 *
 * alias = 사용자에게 보일 한글 표시명. git_url = 정식 식별자(전체 Git URL).
 * owner_repo/host 는 업서트 시 RepoUrlParser 로 파싱해 박제.
 * 사용자는 작업/인터뷰 등록 시 활성(enabled=true) 엔트리만 선택 가능.
 */
@Entity
@Table(name = "repo_catalog", schema = "com")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RepoCatalogEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 100)
    private String alias;

    @Column(name = "git_url", nullable = false, unique = true, columnDefinition = "TEXT")
    private String gitUrl;

    @Column(nullable = false, length = 30)
    private String host;   // github | other

    @Column(name = "owner_repo", length = 255)
    private String ownerRepo;   // 비-GitHub면 null

    @Column(name = "default_branch", length = 255)
    private String defaultBranch;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false)
    private boolean enabled;

    /**
     * 예전 Claude Design 디자인 시스템 프로젝트 ID. 2026-10-31부터 새 워커는 이 값을 쓰지 않는다
     * (스펙 2026-10-31-design-phase-without-claude-design-design.md) — 기존 값은 보존만 한다.
     */
    @Column(name = "design_system_project_id", length = 100)
    private String designSystemProjectId;

    /**
     * 예전 Claude Design 목업 출력 프로젝트 ID. 2026-10-31부터 새 워커는 업로드도 박제도 하지 않는다
     * (같은 스펙) — 기존 값은 보존만 한다.
     */
    @Column(name = "design_output_project_id", length = 100)
    private String designOutputProjectId;

    /** 종료 때 배포 이미지에서 산출물을 꺼내 보관할지 (스펙 2026-10-14 §3). */
    @Column(name = "artifact_enabled", nullable = false)
    private boolean artifactEnabled;

    /** 이미지 안 산출물 경로. null이면 워커가 후보 폴더에서 하나일 때만 자동 선택. */
    @Column(name = "artifact_path", length = 500)
    private String artifactPath;

    /** 배포 전 워커가 레포 명령으로 먼저 빌드할지 (스펙 2026-10-28 §4). 꺼져 있어도 아래 값은 보존한다. */
    @Column(name = "prebuild_enabled", nullable = false)
    private boolean prebuildEnabled;

    /** 미리 빌드 명령(한 줄). */
    @Column(name = "prebuild_command", columnDefinition = "TEXT")
    private String prebuildCommand;

    /** 빌드 뒤 가져올 산출물 경로(레포 안 상대, 마지막 이름에만 *). */
    @Column(name = "prebuild_artifact", length = 500)
    private String prebuildArtifact;

    /** 워커 설정의 도구 이름(JDK·Maven 묶음). null이면 워커 환경 그대로. */
    @Column(name = "prebuild_toolchain", length = 50)
    private String prebuildToolchain;

    /** 종료 노트를 쓸 볼트 상대 폴더 (스펙 2026-10-28 close-note-folder). null이면 첫 종료 때 워커가 정해 기록한다. */
    @Column(name = "note_folder", length = 500)
    private String noteFolder;

    /**
     * 공용 레포 표시 (스펙 2026-12-09 close-note-folder-per-task). 켜면 종료 때마다 작업 내용을 보고 노트 폴더를 고르고
     * (카탈로그에 기록하지 않는다), {@link #noteFolder}는 고르지 못했을 때의 대체값이 된다.
     */
    @Column(name = "note_folder_per_task", nullable = false)
    private boolean noteFolderPerTask;

    /** 구현 단계 DB 쓰기의 SQL 스크립트 폴더(레포 안 상대 경로, 스펙 2026-11-03 §6.6). null이면 기본 `db/symphony`. */
    @Column(name = "db_script_dir", length = 255)
    private String dbScriptDir;

    /** 앱이 뜰 때 테이블 스크립트를 자동 실행하는 레포(Flyway 등)인지 (스펙 2026-11-03 §6.8). 켜면 구현 단계에 쓰기 도구를 주지 않는다. */
    @Column(name = "db_migration_managed", nullable = false)
    private boolean dbMigrationManaged;

    /** 종료 부분 패치 켜기 (스펙 2026-11-10). 켜려면 prebuildCommand가 있어야 한다. */
    @Column(name = "patch_enabled", nullable = false)
    private boolean patchEnabled;

    /** 질문 레포 추천 때 모델에 함께 보낼 관리자 입력 키워드 (스펙 2026-11-20 §6.4). null 가능. */
    @Column(name = "route_hint", columnDefinition = "TEXT")
    private String routeHint;

    /** 배포 설정(DB 슬롯·변수 목록, 스펙 2026-11-24). null이면 설정 없음. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "deploy_config", columnDefinition = "jsonb")
    private DeployConfig deployConfig;

    @Column(name = "created_by", length = 20)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    public static RepoCatalogEntry create(String alias, String gitUrl, String host, String ownerRepo,
                                          String defaultBranch, String description, String createdBy) {
        RepoCatalogEntry e = new RepoCatalogEntry();
        e.alias = alias;
        e.gitUrl = gitUrl;
        e.host = host;
        e.ownerRepo = ownerRepo;
        e.defaultBranch = defaultBranch;
        e.description = description;
        e.enabled = true;
        e.createdBy = createdBy;
        OffsetDateTime now = OffsetDateTime.now();
        e.createdAt = now;
        e.updatedAt = now;
        return e;
    }
}
