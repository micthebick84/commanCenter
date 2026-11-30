package com.hamonsoft.netismaker.workerdaemon.deploy;

import com.hamonsoft.netismaker.workerdaemon.ProcessRunner;
import com.hamonsoft.netismaker.workerdaemon.WorkerProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.File;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * docker CLI로 build/run/stop. DeployTarget MVP 구현.
 *
 *  target=local 일 때만 빈 등록 (기본값). 멀티 워커가 같은 머신이면 docker 데몬을
 *  공유하므로 컨테이너 stop/replace가 어느 워커에서나 일관 동작.
 *
 *  원격 데몬: 워커 프로세스 환경에 DOCKER_HOST(예 ssh://Administrator@10.1.1.75)를 두면 docker CLI가
 *  모든 명령을 그 데몬으로 보낸다(build 컨텍스트는 worktree에서 전송). 이 클래스가 달리 하는 것은 두 가지 —
 *  포트 할당의 로컬 bind 시험 생략, 그리고 readiness·deploy_url이 쓰는 publicHost(DEPLOY_PUBLIC_HOST)를
 *  원격 PC 주소로 둬야 한다는 기동 경고.
 */
@Component
@Profile("worker")
@ConditionalOnProperty(prefix = "netis-maker.worker.deploy", name = "target",
        havingValue = "local", matchIfMissing = true)
@Slf4j
public class LocalDockerTarget implements DeployTarget {

    private static final String DOCKER = "docker";

    private final WorkerProperties.Deploy cfg;
    private final long buildTimeoutSec;
    /** DOCKER_HOST가 원격 전송(ssh/tcp)이면 true — docker CLI가 읽는 바로 그 값. */
    private final boolean remoteDaemon;

    public LocalDockerTarget(WorkerProperties props) {
        this.cfg = props.deploy();
        this.buildTimeoutSec = cfg.buildTimeout().toSeconds();
        this.remoteDaemon = isRemoteDaemon(System.getenv("DOCKER_HOST"));
        if (remoteDaemon) {
            log.info("배포 docker 데몬: 원격 DOCKER_HOST 사용, publicHost={}", cfg.publicHost());
        }
        String warning = remoteConfigWarning(remoteDaemon, cfg.publicHost());
        if (warning != null) log.warn(warning);
    }

    /** 비었거나 로컬 전송(npipe/unix)이면 로컬 데몬, 그 외(ssh://, tcp:// …)는 원격. */
    public static boolean isRemoteDaemon(String dockerHost) {
        if (dockerHost == null || dockerHost.isBlank()) return false;
        String h = dockerHost.trim().toLowerCase(java.util.Locale.ROOT);
        return !(h.startsWith("npipe://") || h.startsWith("unix://"));
    }

    /** 원격 데몬인데 publicHost가 루프백이면 readiness·deploy_url이 워커 PC를 가리킨다 — 경고 문구, 문제없으면 null. */
    public static String remoteConfigWarning(boolean remoteDaemon, String publicHost) {
        if (!remoteDaemon) return null;
        String h = publicHost == null ? "" : publicHost.trim().toLowerCase(java.util.Locale.ROOT);
        if (h.isEmpty() || h.equals("localhost") || h.startsWith("127.") || h.equals("::1")) {
            return "DOCKER_HOST가 원격인데 DEPLOY_PUBLIC_HOST=" + publicHost
                    + " — readiness 확인과 deploy_url이 워커 PC를 가리켜 배포가 실패한다. 원격 PC 주소로 설정할 것";
        }
        return null;
    }

    /**
     * docker run 인자 빌드 (docker 미실행 환경에서도 검증 가능하도록 분리).
     * 공개 모드면 공유 네트워크 합류 + Traefik 라우팅 라벨 부착. host-port 발행은 모드 무관 유지.
     * NOTE: --restart는 여기서 붙이지 않는다 — run 시점에 붙이면 기동 크래시가
     * restarting(State.Running=true) 루프로 위장되어 헬스체크의 !running 감지가 무력화된다.
     * 재시작 정책은 헬스체크 통과 후 deploy()가 docker update로 부여한다.
     */
    public static List<String> buildRunArgs(DeployTarget.DeploySpec spec, int hostPort,
                                            boolean publicMode, String network, String baseDomain,
                                            String slugSuffix) {
        return buildContainerArgs(List.of(DOCKER, "run", "-d"), spec, hostPort, publicMode, network, baseDomain, slugSuffix);
    }

    /** docker create 인자 — buildRunArgs와 같고 `run -d` 대신 `create`(설정 사본을 cp한 뒤 start하는 경로). */
    public static List<String> buildCreateArgs(DeployTarget.DeploySpec spec, int hostPort,
                                               boolean publicMode, String network, String baseDomain,
                                               String slugSuffix) {
        return buildContainerArgs(List.of(DOCKER, "create"), spec, hostPort, publicMode, network, baseDomain, slugSuffix);
    }

    /** 컨테이너 안 설정 사본 위치(끝의 /가 있어야 cp가 폴더 안으로 넣는다). */
    static final String OVERRIDE_CONTAINER_DIR = "/opt/netis-override/";

    /** docker cp 인자 — 끝 `<구분자>.`는 폴더 자체가 아니라 그 내용을 복사한다는 뜻. */
    static List<String> buildCopyArgs(java.nio.file.Path overrideDir, String containerName) {
        return buildCopyArgs(overrideDir.toAbsolutePath().toString(), File.separator, containerName);
    }

    /** buildCopyArgs의 OS 비의존 본체 — 절대 경로 문자열과 구분자를 받는다(worker-rs 계약 사례가 두 OS 모양을 모두 만든다). */
    public static List<String> buildCopyArgs(String overrideDirAbsolute, String separator, String containerName) {
        return List.of(DOCKER, "cp",
                overrideDirAbsolute + separator + ".",
                containerName + ":" + OVERRIDE_CONTAINER_DIR);
    }

    private static List<String> buildContainerArgs(List<String> head, DeployTarget.DeploySpec spec, int hostPort,
                                                   boolean publicMode, String network, String baseDomain,
                                                   String slugSuffix) {
        List<String> run = new ArrayList<>(head);
        run.addAll(List.of(
                "--name", spec.containerName(),
                "-p", hostPort + ":" + spec.containerPort()));
        spec.labels().forEach((k, v) -> { run.add("--label"); run.add(k + "=" + v); });
        spec.env().forEach((k, v) -> { run.add("-e"); run.add(k + "=" + v); });
        if (publicMode) {
            run.add("--network"); run.add(network);
            for (String label : PublicRoute.dockerLabels(spec.taskId(), spec.containerPort(), baseDomain, slugSuffix)) {
                run.add("--label"); run.add(label);
            }
        }
        run.add(spec.imageName());
        return run;
    }

    /**
     * 배포 로그에 남기는 run/create 명령 되비침 — {@code -e} 값은 항상 {@code •••}로 가린다(키만 노출).
     * 실제 실행 인자는 {@link #buildRunArgs}/{@link #buildCreateArgs}가 만든다.
     */
    public static String buildRunEcho(DeploySpec spec, int hostPort, boolean publicMode, String network,
                                      String baseDomain, String slugSuffix, boolean withOverride) {
        StringBuilder runEcho = new StringBuilder(DOCKER + (withOverride ? " create" : " run -d") + " --name " + spec.containerName()
                + " -p " + hostPort + ":" + spec.containerPort());
        spec.labels().forEach((k, v) -> runEcho.append(" --label ").append(k).append('=').append(v));
        spec.env().forEach((k, v) -> runEcho.append(" -e ").append(k).append("=•••"));
        if (publicMode) {
            runEcho.append(" --network ").append(network);
            for (String label : PublicRoute.dockerLabels(spec.taskId(), spec.containerPort(), baseDomain, slugSuffix))
                runEcho.append(" --label ").append(label);
        }
        runEcho.append(' ').append(spec.imageName());
        return runEcho.toString();
    }

    /** docker build -t 이미지 + 라벨 + 빌드 인자(맵 순서) + 컨텍스트 ".". */
    public static List<String> buildCommand(DeploySpec spec) {
        List<String> build = new ArrayList<>(List.of(DOCKER, "build", "-t", spec.imageName()));
        spec.labels().forEach((k, v) -> { build.add("--label"); build.add(k + "=" + v); });
        spec.buildArgs().forEach((k, v) -> { build.add("--build-arg"); build.add(k + "=" + v); });
        build.add(".");
        return build;
    }

    @Override
    public DeployResult deploy(DeploySpec spec, java.util.function.Consumer<String> logSink) throws Exception {
        StringBuilder logBuf = new StringBuilder();
        java.util.function.Consumer<String> sink = logSink == null ? (s -> {}) : logSink;

        // 1. build (이미지에도 라벨 부착 → GC가 소유 이미지를 식별 가능)
        List<String> build = buildCommand(spec);
        logBuf.append("$ ").append(String.join(" ", build)).append('\n');
        sink.accept("$ " + String.join(" ", build));
        ProcessRunner.Result buildRes = ProcessRunner.runStreaming(
                spec.contextDir().toFile(), build, buildTimeoutSec, line -> { logBuf.append(line).append('\n'); sink.accept(line); });
        if (buildRes.exitCode() != 0) {
            throw new DeployFailedException("docker build 실패 (exit=" + buildRes.exitCode() + ")",
                    tail(logBuf.toString(), 8000));
        }

        // 2. 기존 동일 컨테이너 제거 (교체)
        try {
            ProcessRunner.run(spec.contextDir().toFile(),
                    List.of(DOCKER, "rm", "-f", spec.containerName()), 60);
        } catch (Exception ignore) { /* 없으면 무시 */ }

        // 3. 포트 할당
        int hostPort = PortAllocator.allocateFor(cfg.portFrom(), cfg.portTo(), dockerPublishedPorts(), remoteDaemon);

        // 4. run (공개 모드면 Traefik 네트워크/라벨 포함 — buildRunArgs 참조)
        boolean publicMode = cfg.publicAccess().enabled();
        String pubNetwork = cfg.publicAccess().network();
        String pubBaseDomain = cfg.publicAccess().baseDomain();
        String pubSuffix = cfg.publicAccess().slugSuffix();
        boolean withOverride = spec.overrideDir() != null;
        List<String> run = withOverride
                ? buildCreateArgs(spec, hostPort, publicMode, pubNetwork, pubBaseDomain, pubSuffix)
                : buildRunArgs(spec, hostPort, publicMode, pubNetwork, pubBaseDomain, pubSuffix);

        // run 명령 echo는 env 시크릿 값이 로그/SSE 스트림에 노출되지 않도록 -e 값을 마스킹한다.
        // (정책: 주입 env 값은 출력하지 않고 키만 노출 — UI 마스킹과 일관). 실행 커맨드 run은 실제 값 유지.
        String runEcho = buildRunEcho(spec, hostPort, publicMode, pubNetwork, pubBaseDomain, pubSuffix, withOverride);
        logBuf.append("\n$ ").append(runEcho).append('\n');
        sink.accept("\n$ " + runEcho);
        String runOut = ProcessRunner.requireSuccess(spec.contextDir().toFile(), run, 120);
        logBuf.append(runOut);
        sink.accept(runOut);
        String containerId = runOut.trim();
        if (withOverride) {
            // 설정 사본: create(위) → cp → start. 이미지·WAR는 건드리지 않는다.
            File dir = spec.contextDir().toFile();
            List<String> cp = buildCopyArgs(spec.overrideDir(), spec.containerName());
            logBuf.append("$ ").append(String.join(" ", cp)).append('\n');
            sink.accept("$ " + String.join(" ", cp));
            String cpFail = null;
            try {
                ProcessRunner.Result cpRes = ProcessRunner.run(dir, cp, 120);
                if (cpRes.exitCode() != 0) cpFail = cpRes.stdout() == null ? "" : cpRes.stdout();
            } catch (Exception e) {
                cpFail = String.valueOf(e.getMessage());
            }
            if (cpFail != null) {
                try {
                    ProcessRunner.run(dir, List.of(DOCKER, "rm", "-f", spec.containerName()), 60);
                } catch (Exception ignore) { /* best-effort */ }
                logBuf.append(cpFail).append('\n');
                sink.accept(cpFail);
                throw new DeployFailedException("설정 파일 사본을 컨테이너에 넣지 못했습니다",
                        tail(logBuf.toString(), 8000));
            }
            List<String> start = List.of(DOCKER, "start", spec.containerName());
            logBuf.append("$ ").append(String.join(" ", start)).append('\n');
            sink.accept("$ " + String.join(" ", start));
            String startOut = ProcessRunner.requireSuccess(dir, start, 120);
            logBuf.append(startOut);
            sink.accept(startOut);
        }

        // 5. 헬스체크: (a) 컨테이너 생존(크래시 감지) + (b) HTTP readiness(실제 서빙 확인).
        //    매초 컨테이너 생존을 확인하다 기동 직후 종료되면 배포실패로 간주하고 로그를 첨부한다.
        //    동시에 readinessPath로 HTTP 요청을 보내, 응답이 오면 즉시 배포완료 — 단 404면 컨테이너 로그에
        //    앱 기동 실패 흔적이 없을 때만(judgeReadiness). 서블릿 컨테이너는 웹앱 기동이 실패해도 살아서
        //    모든 경로를 404로 답한다(2026-10-13 작업 10, Tomcat 리스너 기동 실패가 배포완료로 처리됨).
        //    NOTE: bare TCP 연결 체크가 아니라 실제 HTTP 라운드트립을 쓴다 — docker-proxy가 컨테이너
        //    앱 LISTEN 전에 호스트 포트를 바인딩해도, 업스트림 포트가 닫혀 있으면 HTTP는 reset되어
        //    false-positive가 아니다. 끝까지 HTTP 응답이 없어도 컨테이너가 살아있으면(비-HTTP 앱
        //    가능성) liveness 기준으로 배포완료 처리한다(false-negative 회피) — 이때도 기동 실패 흔적은 본다.
        int graceSec = cfg.healthCheckSeconds();
        int readySec = cfg.readinessSeconds();
        String readyPath = cfg.readinessPath();
        int limitSec = Math.max(graceSec, readySec);
        if (limitSec > 0) {
            String healthStart = "\n[헬스체크: 최대 " + limitSec
                    + "초 — 생존 확인 + HTTP readiness(" + readyPath + ")]\n";
            logBuf.append(healthStart);
            sink.accept(healthStart);
            boolean httpReady = false;
            for (int i = 0; i < limitSec; i++) {
                Thread.sleep(1000);
                ContainerState st = inspectState(spec.containerName());
                if (!st.running()) {
                    String clog = dockerLogsTail(spec.containerName(), 4000);
                    String failMsg = "[헬스체크 실패: 컨테이너가 기동 직후 종료 (exit="
                            + st.exitCode() + ", " + (i + 1) + "초)]\n"
                            + "--- container logs ---\n" + clog + '\n';
                    logBuf.append(failMsg);
                    sink.accept(failMsg);
                    throw new DeployFailedException(
                            "컨테이너가 기동 직후 종료됨 (exit=" + st.exitCode()
                                    + "). 앱 부팅 실패 가능 — 컨테이너 로그 확인.",
                            tail(logBuf.toString(), 8000));
                }
                int code = httpStatus(hostPort, readyPath);
                Readiness verdict = judgeReadiness(code, () -> dockerLogsForScan(spec.containerName()));
                if (verdict == Readiness.APP_FAILED) {
                    failAppStartup(spec.containerName(), "HTTP " + code + ", " + (i + 1) + "초", logBuf, sink);
                }
                if (verdict == Readiness.READY) {
                    httpReady = true;
                    String passMsg = "[헬스체크 통과: " + (i + 1)
                            + "초 — HTTP readiness 확인(" + readyPath + " → " + code + ")]\n";
                    logBuf.append(passMsg);
                    sink.accept(passMsg);
                    break;
                }
            }
            if (!httpReady) {
                if (startupFailureMarker(dockerLogsForScan(spec.containerName())) != null) {
                    failAppStartup(spec.containerName(), "HTTP 응답 없음, " + limitSec + "초", logBuf, sink);
                }
                String liveMsg = "[헬스체크: " + limitSec
                        + "초간 생존했으나 HTTP 응답 미확인 — liveness 기준으로 배포완료 처리(비-HTTP 앱 가능)]\n";
                logBuf.append(liveMsg);
                sink.accept(liveMsg);
            }
        }

        // 헬스체크 통과 후에만 재시작 정책 부여 — 도커 데몬 재시작/앱 크래시에도 자동 복구
        // (traefik과 동일 정책). run 시점이 아니라 여기서 붙이는 이유는 buildRunArgs NOTE 참조.
        // 부여 실패는 배포 실패로 보지 않는다(컨테이너는 정상 — 데몬 재시작 생존만 포기, reconcile이 감지).
        try {
            ProcessRunner.Result upd = ProcessRunner.run(spec.contextDir().toFile(),
                    List.of(DOCKER, "update", "--restart", "unless-stopped", spec.containerName()), 30);
            String updMsg = upd.exitCode() == 0
                    ? "[재시작 정책 부여: --restart unless-stopped]\n"
                    : "[경고: 재시작 정책 부여 실패 (exit=" + upd.exitCode() + ") — 데몬 재시작 시 자동 복구 안 됨]\n";
            logBuf.append(updMsg);
            sink.accept(updMsg);
        } catch (Exception e) {
            log.warn("docker update --restart 실패 (배포는 계속): {}", e.getMessage());
        }

        // 헬스 성공 종료 직후 앱 기동 로그 1회 push
        String startupLog = dockerLogsTail(spec.containerName(), 4000);
        sink.accept("--- container logs ---\n" + startupLog);

        String url = publicMode
                ? PublicRoute.publicUrl(spec.taskId(), pubBaseDomain, pubSuffix)
                : "http://" + cfg.publicHost() + ":" + hostPort;
        log.info("배포 완료: container={} url={}", spec.containerName(), url);
        return new DeployResult(url, containerId, hostPort, spec.imageName(),
                tail(logBuf.toString(), 8000));
    }

    @Override
    public void stop(String containerName) throws Exception {
        ProcessRunner.run(new File("."),
                List.of(DOCKER, "rm", "-f", containerName), 60);
        log.info("컨테이너 중지/제거: {}", containerName);
    }

    @Override
    public void gc(int orphanGraceMinutes, int keepImagesPerTask,
                   java.util.Set<String> protectedContainers) {
        try {
            List<DockerGcPlanner.ContainerInfo> containers = listOwnedContainers();
            List<DockerGcPlanner.ImageInfo> images = listOwnedImages();
            DockerGcPlanner.GcPlan plan = DockerGcPlanner.plan(
                    containers, images, OffsetDateTime.now(), orphanGraceMinutes, keepImagesPerTask,
                    protectedContainers);
            for (String name : plan.containersToRemove()) {
                // TOCTOU 재확인: 계획 수립 후 재배포 등으로 같은 이름의 컨테이너가 살아났으면 스킵
                // (STOPPED 확인 시에만 제거 — UNKNOWN도 fail-closed로 보존)
                if (status(name) != DeployStatus.STOPPED) {
                    log.info("GC 스킵: {} 가 계획 수립 후 다시 활성화됨", name);
                    continue;
                }
                safeRun(List.of(DOCKER, "rm", "-f", name), "컨테이너 제거 " + name);
            }
            for (String img : plan.imagesToRemove()) {
                safeRun(List.of(DOCKER, "rmi", img), "이미지 제거 " + img);
            }
            // owned dangling 이미지 prune (build 태그 재사용으로 남은 것)
            safeRun(List.of(DOCKER, "image", "prune", "-f", "--filter", "label=netis-maker.task"), "dangling prune");
            log.info("GC: 컨테이너 {}개, 이미지 {}개 제거", plan.containersToRemove().size(), plan.imagesToRemove().size());
        } catch (Exception e) {
            log.warn("GC 실패 (다음 주기 재시도): {}", e.getMessage());
        }
    }

    /** label=netis-maker.task 컨테이너 목록 (비실행은 inspect로 grace 기준 시각 보강). */
    private List<DockerGcPlanner.ContainerInfo> listOwnedContainers() {
        List<DockerGcPlanner.ContainerInfo> out = new ArrayList<>();
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "ps", "-a", "--filter", "label=netis-maker.task",
                            "--format", "{{.Names}}|{{.State}}|{{.Image}}"), 30);
            if (r.exitCode() != 0) return out;
            for (String line : r.stdout().split("\\R")) {
                if (line.isBlank()) continue;
                String[] p = line.split("\\|", -1);
                if (p.length < 3) continue;
                String name = p[0].trim(), state = p[1].trim(), image = p[2].trim();
                OffsetDateTime graceRef = "running".equalsIgnoreCase(state) ? null : inspectGraceRef(name);
                out.add(new DockerGcPlanner.ContainerInfo(name, state, graceRef, image));
            }
        } catch (Exception e) {
            log.warn("docker ps 조회 실패: {}", e.getMessage());
        }
        return out;
    }

    /** netis-task-* 이미지 목록 (docker 기본 최신순 유지). */
    private List<DockerGcPlanner.ImageInfo> listOwnedImages() {
        List<DockerGcPlanner.ImageInfo> out = new ArrayList<>();
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "images", "--format", "{{.Repository}}:{{.Tag}}|{{.ID}}"), 30);
            if (r.exitCode() != 0) return out;
            for (String line : r.stdout().split("\\R")) {
                if (line.isBlank()) continue;
                String[] p = line.split("\\|", -1);
                if (p.length < 2) continue;
                String repoTag = p[0].trim();
                if (!repoTag.startsWith(DockerGcPlanner.OWN_PREFIX)) continue;
                out.add(new DockerGcPlanner.ImageInfo(repoTag, p[1].trim()));
            }
        } catch (Exception e) {
            log.warn("docker images 조회 실패: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 비실행 컨테이너의 grace 판정 기준 시각: 종료 시각(FinishedAt) 우선, 한 번도 안 돌았으면
     * (FinishedAt이 zero value "0001-01-01…") 생성 시각으로 폴백.
     * 생성 시각 기준이면 오래 돌다 방금 죽은 컨테이너가 grace 없이 즉시 제거되는 버그가 있었다.
     */
    private OffsetDateTime inspectGraceRef(String name) {
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "inspect", "-f", "{{.State.FinishedAt}}|{{.Created}}", name), 30);
            if (r.exitCode() != 0) return null;
            String[] p = r.stdout().trim().split("\\|", -1);
            OffsetDateTime finished = parseTimeSafe(p.length > 0 ? p[0] : null);
            if (finished != null && finished.getYear() > 2000) return finished;
            return parseTimeSafe(p.length > 1 ? p[1] : null); // RFC3339
        } catch (Exception e) {
            return null;
        }
    }

    private static OffsetDateTime parseTimeSafe(String s) {
        if (s == null || s.isBlank()) return null;
        try { return OffsetDateTime.parse(s.trim()); } catch (Exception e) { return null; }
    }

    private void safeRun(List<String> cmd, String what) {
        try {
            ProcessRunner.run(new File("."), cmd, 60);
        } catch (Exception e) {
            log.warn("GC {} 실패: {}", what, e.getMessage());
        }
    }

    @Override
    public DeployStatus status(String containerName) {
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "inspect", "-f",
                            "{{.State.Running}}|{{.State.Restarting}}", containerName), 30);
            return classifyStatus(r.exitCode(), r.stdout());
        } catch (Exception e) {
            return DeployStatus.UNKNOWN;
        }
    }

    /** `docker inspect -f {{.State.Running}}|{{.State.Restarting}}` 결과 → 상태(순수 판정). */
    public static DeployStatus classifyStatus(int exitCode, String stdout) {
        if (exitCode != 0) {
            // 컨테이너 부재('No such object')만 STOPPED. 데몬 접근 불가('Cannot connect' 등)
            // 는 UNKNOWN — 데몬 재시작 중 reconcile 틱이 전 배포를 배포중단됨으로 오탐하지 않게.
            // (stderr는 redirectErrorStream으로 stdout에 합본됨)
            String out = stdout == null ? "" : stdout.toLowerCase();
            return out.contains("no such") ? DeployStatus.STOPPED : DeployStatus.UNKNOWN;
        }
        // restarting(재시작 백오프 중)은 docker가 살리는 중 — RUNNING 취급해 상태 플래핑 방지
        String[] p = stdout.trim().split("\\|", -1);
        boolean running = p.length > 0 && p[0].equals("true");
        boolean restarting = p.length > 1 && p[1].equals("true");
        return (running || restarting) ? DeployStatus.RUNNING : DeployStatus.STOPPED;
    }

    /**
     * 데몬에 이미 있으면(빌드 캐시·로컬 전용 이미지) 레지스트리를 묻지 않는다. 없으면 `docker manifest inspect`로
     * 레지스트리에 묻는다 — 이미지를 받지 않는 조회라 빠르고, 데몬(DOCKER_HOST)이 아니라 워커 PC에서 바로 나간다.
     */
    @Override
    public ImageAvailability checkImage(String image) {
        try {
            ProcessRunner.Result local = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "image", "inspect", "--format", "{{.Id}}", image), 60);
            if (local.exitCode() == 0) return ImageAvailability.PRESENT;
            ProcessRunner.Result remote = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "manifest", "inspect", image), 60);
            return classifyManifestInspect(remote.exitCode(), remote.stdout());
        } catch (Exception e) {
            log.warn("베이스 이미지 확인 실패 (빌드에 맡김): {} — {}", image, e.getMessage());
            return ImageAvailability.UNKNOWN;
        }
    }

    /**
     * `docker manifest inspect` 결과 판정. 없는 태그는 레지스트리가 `no such manifest`로 답한다 — 없는 저장소·비공개
     * 저장소는 둘 다 인증 거부로 보여 구별할 수 없으니 UNKNOWN(stderr는 redirectErrorStream으로 stdout에 합본됨).
     */
    public static ImageAvailability classifyManifestInspect(int exitCode, String output) {
        if (exitCode == 0) return ImageAvailability.PRESENT;
        if (output != null && output.toLowerCase(java.util.Locale.ROOT).contains("no such manifest")) {
            return ImageAvailability.MISSING;
        }
        return ImageAvailability.UNKNOWN;
    }

    /** `docker ps --format {{.Ports}}` 출력에서 게시된 호스트 포트 집합 — 예: "0.0.0.0:19000->8080/tcp, :::19000->8080/tcp". */
    public static Set<Integer> parsePublishedPorts(String psOutput) {
        Set<Integer> ports = new HashSet<>();
        addPublishedPorts(psOutput, ports);
        return ports;
    }

    /** 찾은 포트를 바로바로 담는다 — 중간에 예외(자리 수가 int 밖)가 나도 그 앞까지는 남는다(옛 인라인 동작 그대로). */
    private static void addPublishedPorts(String psOutput, Set<Integer> into) {
        for (String line : psOutput.split("\\R")) {
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile(":(\\d+)->").matcher(line);
            while (m.find()) into.add(Integer.parseInt(m.group(1)));
        }
    }

    /** 현재 docker가 호스트에 게시 중인 포트 집합 (할당 충돌 회피). */
    private Set<Integer> dockerPublishedPorts() {
        Set<Integer> ports = new HashSet<>();
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "ps", "--format", "{{.Ports}}"), 30);
            if (r.exitCode() != 0) return ports;
            addPublishedPorts(r.stdout(), ports);
        } catch (Exception e) {
            log.warn("docker ps 포트 조회 실패 (계속): {}", e.getMessage());
        }
        return ports;
    }

    /** 헬스체크 HTTP readiness 판정 결과. */
    public enum Readiness { NOT_YET, READY, APP_FAILED }

    /**
     * 컨테이너 로그에서 "서버는 떴지만 앱 기동이 실패했다"를 뜻하는 문구. 서블릿 컨테이너(Tomcat)는 웹앱
     * 기동이 실패해도 프로세스가 살아 404로 응답하므로 생존·HTTP 응답만으로는 못 가린다.
     */
    static final List<String> STARTUP_FAILURE_MARKERS = List.of(
            "One or more listeners failed to start",        // Tomcat 8.5+ — 리스너(Spring ContextLoaderListener 등) 기동 실패
            "One or more Filters failed to start",          // Tomcat 8.5+
            "startup failed due to previous errors",        // Tomcat "Context [..] startup failed due to previous errors"
            "Error deploying web application archive",      // Tomcat WAR 배포 실패
            "Context initialization failed",                // Spring ContextLoader
            "APPLICATION FAILED TO START");                 // Spring Boot

    /** 로그에서 처음 찾은 앱 기동 실패 문구, 없으면 null. */
    public static String startupFailureMarker(String logs) {
        if (logs == null || logs.isEmpty()) return null;
        for (String marker : STARTUP_FAILURE_MARKERS) {
            if (logs.contains(marker)) return marker;
        }
        return null;
    }

    /**
     * HTTP 응답 코드로 readiness를 판정한다. 응답 없음(≤0)은 아직 준비 안 됨, 404 외의 응답(200/302/401/500…)은
     * 서빙 중. 404는 루트 경로를 매핑하지 않은 앱일 수도, 웹앱 기동이 실패한 서블릿 컨테이너일 수도 있어서
     * 그때만 컨테이너 로그(logs — 404일 때만 호출)를 보고 기동 실패 문구가 있으면 APP_FAILED.
     */
    public static Readiness judgeReadiness(int httpStatus, java.util.function.Supplier<String> logs) {
        if (httpStatus <= 0) return Readiness.NOT_YET;
        if (httpStatus != 404) return Readiness.READY;
        return startupFailureMarker(logs.get()) != null ? Readiness.APP_FAILED : Readiness.READY;
    }

    /** 앱 기동 실패 — 컨테이너를 멈추고(실행 중이면 GC가 지우지 않는다) 로그를 붙여 배포실패로 보고한다. */
    private void failAppStartup(String containerName, String when, StringBuilder logBuf,
                                java.util.function.Consumer<String> sink) throws DeployFailedException {
        String logs = dockerLogsForScan(containerName);
        String marker = startupFailureMarker(logs);
        String failMsg = "[헬스체크 실패: 앱 기동 실패 (" + when + ", 로그: \"" + marker + "\")]\n"
                + "--- container logs ---\n" + tail(logs, 4000) + '\n';
        logBuf.append(failMsg);
        sink.accept(failMsg);
        try {
            ProcessRunner.run(new File("."), List.of(DOCKER, "stop", "-t", "10", containerName), 60);
        } catch (Exception e) {
            log.warn("앱 기동 실패 컨테이너 중지 실패 {}: {}", containerName, e.getMessage());
        }
        throw new DeployFailedException(
                "앱 기동 실패 — 컨테이너는 떴지만 앱이 올라오지 않음(\"" + marker + "\"). 컨테이너 로그 확인.",
                tail(logBuf.toString(), 8000));
    }

    /**
     * 호스트 포트에 HTTP 요청을 보내 응답 코드를 돌려준다(리다이렉트는 따라가지 않음).
     * 연결 거부/리셋/타임아웃은 아직 준비 안 됨 → -1.
     */
    private int httpStatus(int hostPort, String path) {
        String p = path.startsWith("/") ? path : "/" + path;
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) java.net.URI
                    .create("http://" + cfg.publicHost() + ":" + hostPort + p).toURL().openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            c.setRequestMethod("GET");
            c.setInstanceFollowRedirects(false);
            return c.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** docker inspect로 컨테이너 실행 상태 + 종료코드 조회. */
    private ContainerState inspectState(String name) {
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "inspect", "-f", "{{.State.Running}} {{.State.ExitCode}}", name), 30);
            return parseContainerState(r.exitCode(), r.stdout());
        } catch (Exception e) {
            return new ContainerState(false, -1);
        }
    }

    /** `docker inspect -f {{.State.Running}} {{.State.ExitCode}}` 결과 → 상태(순수 판정). */
    public static ContainerState parseContainerState(int exitCode, String stdout) {
        if (exitCode != 0) return new ContainerState(false, -1);
        String[] parts = stdout.trim().split("\\s+");
        boolean running = parts.length > 0 && parts[0].equals("true");
        int exit = parts.length > 1 ? parseIntSafe(parts[1]) : -1;
        return new ContainerState(running, exit);
    }

    private String dockerLogsTail(String name, int max) {
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "logs", "--tail", "100", name), 30);
            return tail(r.stdout(), max);
        } catch (Exception e) {
            return "(docker logs 조회 실패: " + e.getMessage() + ")";
        }
    }

    /**
     * 기동 실패 문구 검사용 로그. dockerLogsTail(100줄)보다 넉넉히 본다 — DEBUG 로그가 많은 앱은 실패 문구 뒤로도
     * 수십 줄이 이어진다(작업 10). 조회 실패 시 빈 문자열(= 실패 흔적 없음, 기존 판정 유지).
     */
    private String dockerLogsForScan(String name) {
        try {
            ProcessRunner.Result r = ProcessRunner.run(new File("."),
                    List.of(DOCKER, "logs", "--tail", "2000", name), 30);
            return r.exitCode() == 0 ? r.stdout() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; }
    }

    public record ContainerState(boolean running, int exitCode) {}

    private static String tail(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : "…" + s.substring(s.length() - max);
    }
}
