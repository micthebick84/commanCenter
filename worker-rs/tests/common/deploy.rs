//! Deploy fixtures for the run-loop tests: deploy settings aimed at `fake-docker`, and a remote
//! whose branch carries a Dockerfile. One place, so a new `DeployConfig` field is added once.
#![allow(dead_code)]

use super::git::{Remote, git};
use netis_worker_rs::config::DeployConfig;
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

/// The branch [`remote_with_dockerfile`] pushes; deploy claims use it as their head branch.
pub const DOCKERFILE_BRANCH: &str = "feature/x";

/// Deploy settings for `fake-docker` with worktrees under `root`. `remote_daemon` skips the
/// local bind test, so the chosen port never depends on what runs on the test machine.
pub fn fake_deploy_config(root: &Path) -> DeployConfig {
    DeployConfig {
        docker_bin: PathBuf::from(env!("CARGO_BIN_EXE_fake-docker")),
        worktree_root: root.join("worktrees"),
        public_host: "deploy-host.example.test".to_string(),
        port_from: 19000,
        port_to: 19099,
        default_port: 8080,
        build_timeout: Duration::from_secs(60),
        dockerfile_timeout: Duration::from_secs(120),
        prebuild_timeout: Duration::from_secs(60),
        healthcheck_seconds: 3,
        readiness_seconds: 3,
        readiness_path: "/".to_string(),
        public_access: false,
        base_domain: "apps.example.test".to_string(),
        slug_suffix: String::new(),
        network: "netis-deploy".to_string(),
        dns: None,
        toolchains: BTreeMap::new(),
        remote_daemon: true,
    }
}

/// A remote whose branch [`DOCKERFILE_BRANCH`] carries a Dockerfile: the repo-Dockerfile deploy
/// path, so claude is never called.
pub fn remote_with_dockerfile() -> Remote {
    let remote = Remote::new();
    let work = &remote.work;
    git(work, &["checkout", "-b", DOCKERFILE_BRANCH, "main"]);
    std::fs::write(work.join("Dockerfile"), "FROM base\nEXPOSE 8080\n").unwrap();
    git(work, &["add", "-A"]);
    git(work, &["commit", "-m", "dockerfile"]);
    git(work, &["push", "origin", DOCKERFILE_BRANCH]);
    git(work, &["checkout", "main"]);
    remote
}
