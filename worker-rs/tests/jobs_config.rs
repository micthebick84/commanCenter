//! `WORKER_JOBS` and the settings of the periodic jobs (`jobs::config`). Environments are built
//! from explicit maps only; the home folder is a temporary one.

use netis_worker_rs::config::Config;
use netis_worker_rs::jobs::config::{DailyAt, Job, JobsConfig};
use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::time::Duration;
use time::macros::date;

const API: &str = "http://localhost:8090";

struct Home(PathBuf);

impl Home {
    fn new(tag: &str) -> Home {
        let dir = std::env::temp_dir().join(format!(
            "netis-worker-rs-jobs-config-{}-{tag}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        Home(dir)
    }

    /// The environment of `Config::from_env`, with a claude file and no docker anywhere.
    fn worker_env(&self) -> HashMap<String, String> {
        let claude = self.0.join("fake-claude");
        fs::write(&claude, "").unwrap();
        env(&[
            ("WORKER_ID", "w-1"),
            ("API_BASE_URL", API),
            ("WORKER_API_KEY", "k"),
            ("CLAUDE_CLI", &claude.to_string_lossy()),
        ])
    }

    fn docker(&self) -> String {
        let docker = self.0.join("fake-docker");
        fs::write(&docker, "").unwrap();
        docker.to_string_lossy().into_owned()
    }

    fn jobs(&self, pairs: &[(&str, &str)]) -> Result<JobsConfig, String> {
        JobsConfig::from_env(&env(pairs), &self.0, API)
    }
}

impl Drop for Home {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn env(pairs: &[(&str, &str)]) -> HashMap<String, String> {
    pairs
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

const ALL_NAMES: &str = "RECONCILE,DOCKER_GC,USAGE,WORKTREE_CLEANUP,REPO_CACHE_CLEANUP";

/// Every job setting with a value that would be refused.
const GARBAGE: &[(&str, &str)] = &[
    ("DEPLOY_RECONCILE_ENABLED", "maybe"),
    ("DEPLOY_GC_ENABLED", "maybe"),
    ("USAGE_COLLECT_ENABLED", "maybe"),
    ("WORKTREE_CLEANUP_ENABLED", "maybe"),
    ("REPO_CACHE_CLEANUP_ENABLED", "maybe"),
    ("DEPLOY_RECONCILE_INTERVAL_SEC", "x"),
    ("DEPLOY_GC_INTERVAL_MIN", "x"),
    ("DEPLOY_GC_ORPHAN_GRACE_MIN", "x"),
    ("DEPLOY_GC_KEEP_IMAGES", "x"),
    ("USAGE_COLLECT_INTERVAL_SECONDS", "1"),
    ("USAGE_COLLECT_MAX_MB_PER_RUN", "0"),
    ("USAGE_COLLECT_COUNT_FROM", "yesterday"),
    ("USAGE_COLLECT_INCLUDE_DIRECT", "maybe"),
    ("USAGE_API_BASE_URL", "ftp://x"),
    ("WORKTREE_CLEANUP_CRON", "garbage"),
    ("WORKTREE_CLEANUP_RETENTION_DAYS", "0"),
    ("REPO_CACHE_CLEANUP_CRON", "garbage"),
    ("REPO_CACHE_CLEANUP_UNUSED_DAYS", "x"),
];

#[test]
fn job_names_and_order() {
    assert_eq!(Job::ALL.map(Job::name).join(","), ALL_NAMES);
}

#[test]
fn defaults_of_all_five_jobs() {
    let h = Home::new("defaults");
    let j = h.jobs(&[("WORKER_JOBS", ALL_NAMES)]).unwrap();
    assert_eq!(j.owned, Job::ALL);
    assert!(j.off.is_empty());
    assert!(j.needs_docker());

    assert_eq!(j.reconcile.unwrap().interval, Duration::from_secs(300));

    let gc = j.docker_gc.unwrap();
    assert_eq!(gc.interval, Duration::from_secs(3600));
    assert_eq!(gc.grace, Duration::from_secs(3600));
    assert_eq!(gc.keep_images, 1);

    let worktrees = h.0.join("netis-maker").join("worktrees");
    let u = j.usage.unwrap();
    assert_eq!(u.first_delay, Duration::from_secs(60));
    assert_eq!(u.interval, Duration::from_secs(300));
    assert!(!u.include_direct);
    assert!(u.symphony_roots.is_empty());
    assert_eq!(u.count_from, date!(2026 - 10 - 01));
    assert_eq!(u.machine, None);
    assert_eq!(u.max_bytes_per_run, 256 * 1024 * 1024);
    assert_eq!(u.api_base_url, API);
    assert_eq!(u.worktree_root, worktrees);

    let w = j.worktrees.unwrap();
    assert_eq!(w.root, worktrees);
    assert_eq!(w.branch_prefix, "netismaker/");
    assert_eq!(
        w.at,
        DailyAt {
            hour: 2,
            minute: 30,
            second: 0
        }
    );
    assert_eq!(w.retention_days, 7);

    let r = j.repo_cache.unwrap();
    assert_eq!(
        r.at,
        DailyAt {
            hour: 3,
            minute: 0,
            second: 0
        }
    );
    assert_eq!(r.unused_days, 30);
    assert_eq!(r.worktree_root, worktrees);
}

#[test]
fn set_values_are_read() {
    let h = Home::new("set");
    let j = h
        .jobs(&[
            ("WORKER_JOBS", ALL_NAMES),
            ("DEPLOY_RECONCILE_INTERVAL_SEC", "20"),
            ("DEPLOY_GC_INTERVAL_MIN", "2"),
            ("DEPLOY_GC_ORPHAN_GRACE_MIN", "3"),
            ("DEPLOY_GC_KEEP_IMAGES", "4"),
            ("USAGE_COLLECT_INTERVAL_SECONDS", "30"),
            ("USAGE_COLLECT_MAX_MB_PER_RUN", "1"),
            ("USAGE_COLLECT_COUNT_FROM", " 2028-02-29 "),
            ("USAGE_COLLECT_INCLUDE_DIRECT", "true"),
            ("USAGE_COLLECT_SYMPHONY_ROOTS", " C:/fake/a , ,/fake/B/ "),
            ("USAGE_COLLECT_MACHINE", " box-1 "),
            ("USAGE_API_BASE_URL", " http://localhost:8095// "),
            ("WORKTREE_ROOT", "/fake/wt"),
            ("BRANCH_PREFIX", " x/ "),
            ("WORKTREE_CLEANUP_CRON", "00 05 23 * * *"),
            ("WORKTREE_CLEANUP_RETENTION_DAYS", "1"),
            ("REPO_CACHE_CLEANUP_CRON", "59 59 0 * * *"),
            ("REPO_CACHE_CLEANUP_UNUSED_DAYS", "5"),
        ])
        .unwrap();
    assert_eq!(j.reconcile.unwrap().interval, Duration::from_secs(20));
    let gc = j.docker_gc.unwrap();
    assert_eq!(gc.interval, Duration::from_secs(120));
    assert_eq!(gc.grace, Duration::from_secs(180));
    assert_eq!(gc.keep_images, 4);
    let u = j.usage.unwrap();
    assert_eq!(u.interval, Duration::from_secs(30));
    assert_eq!(u.max_bytes_per_run, 1024 * 1024);
    assert_eq!(u.count_from, date!(2028 - 02 - 29));
    assert!(u.include_direct);
    assert_eq!(u.symphony_roots, ["C:/fake/a", "/fake/B/"]);
    assert_eq!(u.machine.as_deref(), Some("box-1"));
    assert_eq!(u.api_base_url, "http://localhost:8095");
    assert_eq!(u.worktree_root, PathBuf::from("/fake/wt"));
    let w = j.worktrees.unwrap();
    assert_eq!(w.root, PathBuf::from("/fake/wt"));
    assert_eq!(w.branch_prefix, " x/ ", "used as it is, like Java");
    assert_eq!(
        w.at,
        DailyAt {
            hour: 23,
            minute: 5,
            second: 0
        }
    );
    assert_eq!(w.retention_days, 1);
    let r = j.repo_cache.unwrap();
    assert_eq!(
        r.at,
        DailyAt {
            hour: 0,
            minute: 59,
            second: 59
        }
    );
    assert_eq!(r.unused_days, 5);
    assert_eq!(r.worktree_root, PathBuf::from("/fake/wt"));
}

#[test]
fn blank_values_fall_back_to_the_defaults() {
    let h = Home::new("blank");
    let mut pairs: Vec<(&str, &str)> = GARBAGE.iter().map(|(k, _)| (*k, "  ")).collect();
    pairs.push(("WORKER_JOBS", ALL_NAMES));
    pairs.push(("BRANCH_PREFIX", "  "));
    assert_eq!(
        h.jobs(&pairs).unwrap(),
        h.jobs(&[("WORKER_JOBS", ALL_NAMES)]).unwrap()
    );
}

#[test]
fn job_names_are_trimmed_case_insensitive_ordered_and_unique() {
    let h = Home::new("names");
    let j = h
        .jobs(&[("WORKER_JOBS", " usage , ,Reconcile,USAGE,")])
        .unwrap();
    assert_eq!(j.owned, [Job::Reconcile, Job::Usage]);
    assert!(j.reconcile.is_some() && j.usage.is_some());
    assert_eq!((j.docker_gc, j.worktrees, j.repo_cache), (None, None, None));
}

#[test]
fn unknown_job_is_fatal() {
    let h = Home::new("unknown");
    assert_eq!(
        h.jobs(&[("WORKER_JOBS", "USAGE,bogus")]).unwrap_err(),
        "WORKER_JOBS has an unknown job: BOGUS"
    );
}

#[test]
fn no_jobs_reads_no_job_setting() {
    let h = Home::new("none");
    for list in [None, Some(""), Some(" , ")] {
        let mut pairs = GARBAGE.to_vec();
        if let Some(list) = list {
            pairs.push(("WORKER_JOBS", list));
        }
        let j = h.jobs(&pairs).unwrap();
        assert_eq!(j, JobsConfig::default(), "{list:?}");
        assert!(!j.needs_docker());
    }
    // the worker as a whole: nothing new is read, no docker is looked for
    let mut all = h.worker_env();
    for (k, v) in GARBAGE {
        all.insert(k.to_string(), v.to_string());
    }
    let cfg = Config::from_env(&all, &h.0).unwrap();
    assert_eq!(cfg.jobs, JobsConfig::default());
    assert_eq!(cfg.deploy, None);
}

#[test]
fn load_takes_an_explicit_list_and_honours_the_flags() {
    let h = Home::new("load");
    let e = env(&[("WORKER_JOBS", "bogus"), ("DEPLOY_GC_ENABLED", "false")]);
    let j = JobsConfig::load(
        &e,
        &h.0,
        API,
        &[Job::RepoCacheCleanup, Job::DockerGc, Job::RepoCacheCleanup],
    )
    .unwrap();
    assert_eq!(j.owned, [Job::RepoCacheCleanup]);
    assert_eq!(j.off, [(Job::DockerGc, "DEPLOY_GC_ENABLED=false".into())]);
    assert!(j.repo_cache.is_some());
}

#[test]
fn disabled_flag_moves_the_job_to_off() {
    let h = Home::new("disabled");
    // the other settings of a disabled job are not read, bad as they are
    let mut pairs: Vec<(&str, &str)> = GARBAGE
        .iter()
        .filter(|(k, _)| !k.ends_with("_ENABLED"))
        .copied()
        .collect();
    let flags = [
        (Job::Reconcile, "DEPLOY_RECONCILE_ENABLED"),
        (Job::DockerGc, "DEPLOY_GC_ENABLED"),
        (Job::Usage, "USAGE_COLLECT_ENABLED"),
        (Job::WorktreeCleanup, "WORKTREE_CLEANUP_ENABLED"),
        (Job::RepoCacheCleanup, "REPO_CACHE_CLEANUP_ENABLED"),
    ];
    pairs.extend(flags.iter().map(|(_, k)| (*k, "FALSE")));
    pairs.push(("WORKER_JOBS", ALL_NAMES));
    let j = h.jobs(&pairs).unwrap();
    assert!(j.owned.is_empty());
    assert!(!j.needs_docker());
    let expected: Vec<(Job, String)> = flags
        .iter()
        .map(|(job, k)| (*job, format!("{k}=false")))
        .collect();
    assert_eq!(j.off, expected);
    assert_eq!(
        (j.reconcile, j.docker_gc, j.usage, j.worktrees, j.repo_cache),
        (None, None, None, None, None)
    );
}

#[test]
fn bad_flags_are_fatal() {
    let h = Home::new("bad-flags");
    for (job, key) in [
        ("RECONCILE", "DEPLOY_RECONCILE_ENABLED"),
        ("DOCKER_GC", "DEPLOY_GC_ENABLED"),
        ("USAGE", "USAGE_COLLECT_ENABLED"),
        ("WORKTREE_CLEANUP", "WORKTREE_CLEANUP_ENABLED"),
        ("REPO_CACHE_CLEANUP", "REPO_CACHE_CLEANUP_ENABLED"),
        ("USAGE", "USAGE_COLLECT_INCLUDE_DIRECT"),
    ] {
        assert_eq!(
            h.jobs(&[("WORKER_JOBS", job), (key, "maybe")]).unwrap_err(),
            format!("{key} must be true or false")
        );
    }
}

#[test]
fn zero_or_less_falls_back_to_the_default() {
    let h = Home::new("zero");
    let defaults = h.jobs(&[("WORKER_JOBS", ALL_NAMES)]).unwrap();
    for key in [
        "DEPLOY_RECONCILE_INTERVAL_SEC",
        "DEPLOY_GC_INTERVAL_MIN",
        "DEPLOY_GC_ORPHAN_GRACE_MIN",
        "DEPLOY_GC_KEEP_IMAGES",
        "REPO_CACHE_CLEANUP_UNUSED_DAYS",
    ] {
        for value in ["0", "-5"] {
            let j = h.jobs(&[("WORKER_JOBS", ALL_NAMES), (key, value)]).unwrap();
            assert_eq!(j, defaults, "{key}={value}");
        }
        // text, and numbers beyond Java's int, are refused
        for value in ["x", "2147483648"] {
            assert_eq!(
                h.jobs(&[("WORKER_JOBS", ALL_NAMES), (key, value)])
                    .unwrap_err(),
                format!("{key} must be a whole number"),
                "{key}={value}"
            );
        }
    }
}

#[test]
fn values_below_the_minimum_are_refused_with_the_java_text() {
    let h = Home::new("minimum");
    for (job, key, value, text) in [
        (
            "USAGE",
            "USAGE_COLLECT_INTERVAL_SECONDS",
            "29",
            "USAGE_COLLECT_INTERVAL_SECONDS는 30 이상이어야 합니다: 29",
        ),
        (
            "USAGE",
            "USAGE_COLLECT_INTERVAL_SECONDS",
            "0",
            "USAGE_COLLECT_INTERVAL_SECONDS는 30 이상이어야 합니다: 0",
        ),
        (
            "USAGE",
            "USAGE_COLLECT_MAX_MB_PER_RUN",
            "0",
            "USAGE_COLLECT_MAX_MB_PER_RUN은 1 이상이어야 합니다: 0",
        ),
        (
            "WORKTREE_CLEANUP",
            "WORKTREE_CLEANUP_RETENTION_DAYS",
            "0",
            "WORKTREE_CLEANUP_RETENTION_DAYS는 1 이상이어야 한다: 0",
        ),
        (
            "WORKTREE_CLEANUP",
            "WORKTREE_CLEANUP_RETENTION_DAYS",
            "-1",
            "WORKTREE_CLEANUP_RETENTION_DAYS는 1 이상이어야 한다: -1",
        ),
    ] {
        assert_eq!(
            h.jobs(&[("WORKER_JOBS", job), (key, value)]).unwrap_err(),
            text
        );
        assert_eq!(
            h.jobs(&[("WORKER_JOBS", job), (key, "x")]).unwrap_err(),
            format!("{key} must be a whole number")
        );
    }
}

#[test]
fn count_from_must_be_a_real_date() {
    let h = Home::new("date");
    for value in [
        "yesterday",
        "2026-02-30",
        "2026-13-01",
        "2026-2-3",
        "+2026-10-01",
        "20261001",
        "2026-10-01T00:00",
    ] {
        assert_eq!(
            h.jobs(&[
                ("WORKER_JOBS", "USAGE"),
                ("USAGE_COLLECT_COUNT_FROM", value)
            ])
            .unwrap_err(),
            format!("USAGE_COLLECT_COUNT_FROM은 YYYY-MM-DD 형식이어야 합니다: {value}")
        );
    }
}

#[test]
fn usage_url_must_be_plain_http_and_is_never_echoed() {
    let h = Home::new("url");
    let err = h
        .jobs(&[
            ("WORKER_JOBS", "USAGE"),
            ("USAGE_API_BASE_URL", "https://someone:s3cret@host:8095"),
        ])
        .unwrap_err();
    assert_eq!(err, "USAGE_API_BASE_URL must start with http://");
    // only slashes normalise to nothing, which is "not set" (Java normalizeBaseUrl)
    let j = h
        .jobs(&[("WORKER_JOBS", "USAGE"), ("USAGE_API_BASE_URL", " // ")])
        .unwrap();
    assert_eq!(j.usage.unwrap().api_base_url, API);
}

#[test]
fn debug_masks_the_usage_url() {
    let h = Home::new("debug");
    let mut e = h.worker_env();
    e.insert("WORKER_JOBS".into(), "USAGE".into());
    e.insert(
        "USAGE_API_BASE_URL".into(),
        "http://someone:s3cret@host:8095".into(),
    );
    let cfg = Config::from_env(&e, &h.0).unwrap();
    for text in [
        format!("{cfg:?}"),
        format!("{cfg:#?}"),
        format!("{:?}", cfg.jobs),
    ] {
        assert!(!text.contains("s3cret"), "{text}");
        assert!(text.contains("host:8095"), "{text}");
    }
}

#[test]
fn cron_accepts_daily_or_dash_only() {
    let h = Home::new("cron");
    for (job, key, which) in [
        (
            "WORKTREE_CLEANUP",
            "WORKTREE_CLEANUP_CRON",
            Job::WorktreeCleanup,
        ),
        (
            "REPO_CACHE_CLEANUP",
            "REPO_CACHE_CLEANUP_CRON",
            Job::RepoCacheCleanup,
        ),
    ] {
        for ok in ["0 30 2 * * *", "00 05 23 * * *"] {
            let j = h.jobs(&[("WORKER_JOBS", job), (key, ok)]).unwrap();
            assert_eq!(j.owned, [which], "{ok}");
        }
        let j = h.jobs(&[("WORKER_JOBS", job), (key, " - ")]).unwrap();
        assert!(j.owned.is_empty());
        assert_eq!(j.off, [(which, format!("{key}=-"))]);
        assert_eq!((j.worktrees, j.repo_cache), (None, None));
        for bad in [
            "0 30 2 * * MON",
            "*/5 * * * * *",
            "60 0 0 * * *",
            "0 60 0 * * *",
            "0 0 24 * * *",
            "0 30 2 * *",
            "0 30 2 * * * *",
            "0 +5 2 * * *",
            "garbage",
        ] {
            assert_eq!(
                h.jobs(&[("WORKER_JOBS", job), (key, bad)]).unwrap_err(),
                format!("{key}은 '초 분 시 * * *' 또는 '-'이어야 한다: '{bad}'")
            );
        }
    }
}

#[test]
fn docker_settings_load_for_docker_jobs_without_deploy_kind() {
    let h = Home::new("docker");
    for job in ["RECONCILE", "DOCKER_GC"] {
        let mut e = h.worker_env();
        e.insert("WORKER_KINDS".into(), "ANALYSIS".into());
        e.insert("WORKER_JOBS".into(), job.into());
        e.insert("DOCKER_BIN".into(), h.docker());
        let cfg = Config::from_env(&e, &h.0).unwrap();
        assert!(cfg.deploy.is_some(), "{job}");
        assert_eq!(cfg.kinds, ["ANALYSIS"]);
    }
}

#[test]
fn missing_docker_fails_startup_for_docker_jobs() {
    let h = Home::new("no-docker");
    let mut e = h.worker_env();
    e.insert("WORKER_JOBS".into(), "RECONCILE".into());
    let err = Config::from_env(&e, &h.0).unwrap_err();
    assert!(err.contains("docker executable not found"), "{err}");
    // a disabled docker job does not need it
    e.insert("DEPLOY_RECONCILE_ENABLED".into(), "false".into());
    assert_eq!(Config::from_env(&e, &h.0).unwrap().deploy, None);
}

#[test]
fn usage_alone_does_not_need_docker() {
    let h = Home::new("usage-alone");
    let mut e = h.worker_env();
    e.insert(
        "WORKER_JOBS".into(),
        "USAGE,WORKTREE_CLEANUP,REPO_CACHE_CLEANUP".into(),
    );
    let cfg = Config::from_env(&e, &h.0).unwrap();
    assert_eq!(cfg.deploy, None);
    assert!(!cfg.jobs.needs_docker());
    assert_eq!(cfg.jobs.owned.len(), 3);
}
