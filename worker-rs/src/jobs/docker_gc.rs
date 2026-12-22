//! Docker and public-DNS cleanup (Java `DockerGcJob`, `DockerGcPlanner`,
//! `LocalDockerTarget.gc`, `DnsRegisteringDeployTarget.gc`; spec 2026-12-22 §5.3).
//!
//! When in doubt nothing is removed: the round is skipped when the protected list, `ps` or
//! `images` fails, a container is removed only after a fresh "stopped", images are never forced,
//! and a DNS record goes only when its container is certainly stopped.

use super::config::DockerGcConfig;
use super::docker_cli::{self, ContainerRow, OWN_PREFIX};
use crate::api::ApiClient;
use crate::dns::Cloudflare;
use crate::docker::{ContainerStatus, Docker, container_name, route};
use crate::log;
use std::collections::{HashMap, HashSet};
use time::OffsetDateTime;

#[derive(Debug, Clone, PartialEq)]
pub struct GcPlan {
    pub containers: Vec<String>,
    pub images: Vec<String>,
}

/// Stopped longer than the grace time; an unknown time never is.
fn past_grace(at: Option<OffsetDateTime>, now: OffsetDateTime, cfg: &DockerGcConfig) -> bool {
    let limit = now.checked_sub(cfg.grace.try_into().unwrap_or(time::Duration::MAX));
    matches!((at, limit), (Some(at), Some(limit)) if at < limit)
}

/// Java `DockerGcPlanner.plan`; `images` are `repository:tag`, newest first.
pub fn plan(
    containers: &[ContainerRow],
    images: &[String],
    now: OffsetDateTime,
    cfg: &DockerGcConfig,
    protected: &HashSet<String>,
) -> GcPlan {
    let mut in_use: HashSet<&str> = HashSet::new();
    let mut remove = Vec::new();
    for c in containers {
        if !c.name.starts_with(OWN_PREFIX) {
            continue;
        }
        let active =
            c.state.eq_ignore_ascii_case("running") || c.state.eq_ignore_ascii_case("restarting");
        if active || protected.contains(&c.name) {
            // a protected container keeps its image even when stopped, so `docker start` works
            in_use.insert(&c.image);
        } else if past_grace(c.grace_ref, now, cfg) {
            remove.push(c.name.clone());
        }
    }
    // the newest `keep_images` tags per repository stay; images in use always stay and count
    let mut kept: HashMap<&str, usize> = HashMap::new();
    let mut remove_images = Vec::new();
    for tag in images {
        if !tag.starts_with(OWN_PREFIX) {
            continue;
        }
        let repo = tag.rsplit_once(':').map_or(tag.as_str(), |(repo, _)| repo);
        let count = kept.entry(repo).or_insert(0);
        if in_use.contains(tag.as_str()) || *count < cfg.keep_images {
            *count += 1;
        } else {
            remove_images.push(tag.clone());
        }
    }
    GcPlan {
        containers: remove,
        images: remove_images,
    }
}

pub struct GcInputs<'a> {
    pub docker: &'a Docker,
    pub dns: Option<&'a Cloudflare>,
    pub base_domain: &'a str,
    pub slug_suffix: &'a str,
}

/// What a round did: the counts of what was really removed and the lines it logged
/// (`<LEVEL> <message>`).
#[derive(Debug, Default)]
pub struct Round {
    pub containers: usize,
    pub images: usize,
    pub dns: usize,
    pub lines: Vec<String>,
}

impl Round {
    fn info(&mut self, msg: String) {
        log::info(&msg);
        self.lines.push(format!("INFO {msg}"));
    }

    fn warn(&mut self, msg: String) {
        log::warn(&msg);
        self.lines.push(format!("WARN {msg}"));
    }
}

fn listed_plan(
    docker: &Docker,
    cfg: &DockerGcConfig,
    protected: &HashSet<String>,
    now: OffsetDateTime,
) -> Result<GcPlan, String> {
    listed(docker, cfg, protected, now).map(|(_, plan)| plan)
}

/// [`listed_plan`] with the containers it was made from.
fn listed(
    docker: &Docker,
    cfg: &DockerGcConfig,
    protected: &HashSet<String>,
    now: OffsetDateTime,
) -> Result<(Vec<ContainerRow>, GcPlan), String> {
    let containers = docker_cli::owned_containers(docker)
        .map_err(|e| format!("docker ps 조회 실패 — 이번 주기 스킵: {e}"))?;
    let images = docker_cli::own_images(docker)
        .map_err(|e| format!("docker images 조회 실패 — 이번 주기 스킵: {e}"))?;
    let plan = plan(&containers, &images, now, cfg, protected);
    Ok((containers, plan))
}

/// The hosts of our records, or the warning to log.
fn owned_hosts(dns: &Cloudflare) -> Result<Vec<String>, String> {
    dns.list_owned()
        .map_err(|e| format!("공개 주소 DNS 목록 조회 실패 — 이번 주기 DNS 정리 스킵: {e}"))
}

/// The status of the container behind a record of an unprotected task of ours; `None` for any
/// other record.
fn record_status(i: &GcInputs, host: &str, protected: &HashSet<String>) -> Option<ContainerStatus> {
    let id = route::task_id_of(host, i.base_domain, i.slug_suffix)?;
    let container = container_name(id);
    (!protected.contains(&container)).then(|| docker_cli::status(i.docker, &container))
}

/// Only a certainly stopped container makes a record stale (running = deployed but not yet
/// reported; unknown = daemon out of reach: both stay).
fn record_is_stale(i: &GcInputs, host: &str, protected: &HashSet<String>) -> bool {
    record_status(i, host, protected) == Some(ContainerStatus::Stopped)
}

/// What a round would remove, and what could not be told, so that "nothing to remove" never
/// stands for "could not look".
#[derive(Debug, Clone, PartialEq)]
pub struct Preview {
    pub plan: GcPlan,
    /// The DNS names that would be deleted (empty without DNS); `Err` when they could not be listed.
    pub dns: Result<Vec<String>, String>,
    /// Containers (stopped, unprotected, time unreadable) and DNS names (container state unknown)
    /// that a round keeps only because it cannot tell.
    pub unread: Vec<String>,
}

/// Looks like a round does, without removing anything.
pub fn preview(
    i: &GcInputs,
    cfg: &DockerGcConfig,
    protected: &HashSet<String>,
    now: OffsetDateTime,
) -> Result<Preview, String> {
    let (containers, plan) = listed(i.docker, cfg, protected, now)?;
    let mut unread: Vec<String> = containers
        .iter()
        .filter(|c| {
            c.name.starts_with(OWN_PREFIX)
                && !c.state.eq_ignore_ascii_case("running")
                && !c.state.eq_ignore_ascii_case("restarting")
                && !protected.contains(&c.name)
                && c.grace_ref.is_none()
        })
        .map(|c| c.name.clone())
        .collect();
    let dns = i.dns.map_or(Ok(Vec::new()), |dns| {
        owned_hosts(dns).map(|hosts| {
            let mut stale = Vec::new();
            for host in hosts {
                match record_status(i, &host, protected) {
                    Some(ContainerStatus::Stopped) => stale.push(host),
                    Some(ContainerStatus::Unknown) => unread.push(host),
                    _ => {}
                }
            }
            stale
        })
    });
    Ok(Preview { plan, dns, unread })
}

/// What a round would remove, without removing anything: the plan and the DNS names.
pub fn collect(
    i: &GcInputs,
    cfg: &DockerGcConfig,
    protected: &HashSet<String>,
    now: OffsetDateTime,
) -> Result<(GcPlan, Vec<String>), String> {
    let found = preview(i, cfg, protected, now)?;
    let names = found.dns.unwrap_or_else(|warning| {
        log::warn(&warning);
        Vec::new()
    });
    Ok((found.plan, names))
}

pub fn run_once(api: &ApiClient, i: &GcInputs, cfg: &DockerGcConfig, now: OffsetDateTime) {
    round(api, i, cfg, now);
}

/// [`run_once`] with its outcome.
pub fn round(api: &ApiClient, i: &GcInputs, cfg: &DockerGcConfig, now: OffsetDateTime) -> Round {
    let mut out = Round::default();
    let protected: HashSet<String> = match api.deployed_tasks() {
        Ok(tasks) => tasks.iter().map(|t| container_name(t.id)).collect(),
        Err(e) => {
            out.warn(format!(
                "GC 보호 목록 조회 실패 — 이번 주기 스킵 (fail-closed): {e}"
            ));
            return out;
        }
    };
    let plan = match listed_plan(i.docker, cfg, &protected, now) {
        Ok(plan) => plan,
        Err(warning) => {
            out.warn(warning);
            return out;
        }
    };
    for name in &plan.containers {
        // the container may have come back since the listing: only a certain "stopped" goes
        if docker_cli::status(i.docker, name) != ContainerStatus::Stopped {
            out.info(format!("GC 스킵: {name} 가 계획 수립 후 다시 활성화됨"));
            continue;
        }
        // The status goes by name only: a redeploy of the same name sits in `created` (stopped)
        // while `docker cp` fills it. Its time must still be past the grace period.
        if !past_grace(docker_cli::grace_ref(i.docker, name), now, cfg) {
            out.info(format!(
                "GC 스킵: {name} 의 정지 시각이 유예 안이거나 읽을 수 없음"
            ));
            continue;
        }
        match docker_cli::remove_container(i.docker, name) {
            Ok(()) => out.containers += 1,
            Err(e) => out.warn(format!("GC 컨테이너 제거 {name} 실패: {e}")),
        }
    }
    for image in &plan.images {
        match docker_cli::remove_image(i.docker, image) {
            Ok(()) => out.images += 1,
            Err(e) => out.warn(format!("GC 이미지 제거 {image} 실패: {e}")),
        }
    }
    if let Err(e) = docker_cli::prune_dangling(i.docker) {
        out.warn(format!("GC dangling prune 실패: {e}"));
    }
    out.info(format!(
        "GC: 컨테이너 {}개, 이미지 {}개 제거",
        out.containers, out.images
    ));
    if let Some(dns) = i.dns {
        sweep_dns(i, dns, &protected, &mut out);
    }
    out
}

fn sweep_dns(i: &GcInputs, dns: &Cloudflare, protected: &HashSet<String>, out: &mut Round) {
    let hosts = match owned_hosts(dns) {
        Ok(hosts) => hosts,
        Err(warning) => return out.warn(warning),
    };
    for host in hosts {
        if !record_is_stale(i, &host, protected) {
            continue;
        }
        match dns.delete(&host) {
            Ok(()) => out.dns += 1,
            Err(e) => out.warn(format!("GC 공개 주소 DNS 삭제 실패: {host} — {e}")),
        }
    }
    if out.dns > 0 {
        out.info(format!("GC: 공개 주소 DNS 레코드 {}개 제거", out.dns));
    }
}
