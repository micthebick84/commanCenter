//! Compares the API's "deployed" / "deployment lost" tasks with the containers that really run
//! (Java `DeployReconcileJob`; spec 2026-12-22 §5.2). An unknown status is never reported.

use super::docker_cli;
use crate::api::ApiClient;
use crate::docker::{ContainerStatus, Docker, container_name};
use crate::log;

/// One round: tasks looked at, reports delivered, statuses that could not be told.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Seen {
    pub checked: usize,
    pub reported: usize,
    pub unknown: usize,
}

/// `None` = the task list could not be read.
pub fn run_once(api: &ApiClient, docker: &Docker) -> Option<Seen> {
    let tasks = match api.deployed_tasks() {
        Ok(tasks) => tasks,
        Err(e) => {
            log::warn(&format!("reconcile 대상 조회 실패 (다음 주기 재시도): {e}"));
            return None;
        }
    };
    let mut seen = Seen::default();
    for t in tasks {
        // the list also carries in-flight states (kept from cleanup); only two are compared
        let deployed = match t.status.as_str() {
            "DEPLOYED" => true,
            "DEPLOY_LOST" => false,
            _ => continue,
        };
        let container = container_name(t.id);
        let status = docker_cli::status(docker, &container);
        seen.checked += 1;
        if status == ContainerStatus::Unknown {
            seen.unknown += 1;
            continue;
        }
        let running = status == ContainerStatus::Running;
        if running == deployed {
            continue;
        }
        let (observed, what) = if running {
            ("실행 확인", "복구")
        } else {
            ("비실행", "소실")
        };
        let detail = format!("docker 컨테이너 {container} {observed}");
        match api.post_runtime_status(t.id, running, &detail) {
            Ok(()) => {
                seen.reported += 1;
                log::info(&format!(
                    "reconcile: task={} 컨테이너 {what} 보고 ({container})",
                    t.id
                ));
            }
            Err(e) => log::warn(&format!(
                "reconcile 보고 실패 task={} (다음 주기 재시도): {e}",
                t.id
            )),
        }
    }
    Some(seen)
}
