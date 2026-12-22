//! The worktree cleanup job (Java `WorktreeCleanupJob` / `WorktreeCleanupPlanner`): the golden
//! cases of `job-worktree-cleanup.json`, the read-only judgement, the root guard and the links.
//! Temp folders only.

mod common;

use common::TempDir;
use common::tree::{Tree, age_tree, cases, link};
use netis_worker_rs::jobs::config::{DailyAt, WorktreeCleanupConfig};
use netis_worker_rs::jobs::fsview::{
    Presence, guarded_root, is_plain_dir, plain_dirs, presence_following, presence_no_follow,
    try_job_lock,
};
use netis_worker_rs::jobs::worktrees::{Outcome, Round, judge_only, run_once, summary};
use netis_worker_rs::repo::GitCache;
use serde_json::{Map, Value, json};
use std::cell::Cell;
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

const CASE_COUNT: usize = 28;
const DAY: Duration = Duration::from_secs(86_400);

fn cache(repos: &Path) -> GitCache {
    GitCache {
        repos_dir: repos.to_path_buf(),
        github_pat: None,
        gitlab_token: None,
        lock_wait: Duration::from_secs(10),
        lock_poll: Duration::from_millis(20),
        git_timeout: Duration::from_secs(60),
    }
}

fn config(root: PathBuf) -> WorktreeCleanupConfig {
    WorktreeCleanupConfig {
        root,
        branch_prefix: "netismaker/".to_string(),
        at: DailyAt {
            hour: 2,
            minute: 30,
            second: 0,
        },
        retention_days: 7,
    }
}

fn case_config(case: &Value, tree: &Tree) -> WorktreeCleanupConfig {
    let mut cfg = config(tree.path("worktrees"));
    for (key, value) in case["config"].as_object().expect("config") {
        match key.as_str() {
            "branchPrefix" => cfg.branch_prefix = value.as_str().unwrap().to_string(),
            "retentionDays" => cfg.retention_days = value.as_u64().unwrap() as u32,
            other => panic!("unknown config key: {other}"),
        }
    }
    cfg
}

fn active_ids(case: &Value) -> Result<HashSet<i64>, String> {
    match &case["active"] {
        Value::String(s) if s == "error" => Err("404 Not Found".to_string()),
        Value::Array(ids) => Ok(ids.iter().map(|v| v.as_i64().unwrap()).collect()),
        other => panic!("unknown active: {other}"),
    }
}

fn name(outcome: Outcome) -> &'static str {
    match outcome {
        Outcome::Removed => "REMOVED",
        Outcome::Active => "ACTIVE",
        Outcome::TooNew => "TOO_NEW",
        Outcome::Busy => "BUSY",
        Outcome::GitLocked => "GIT_LOCKED",
        Outcome::Unknown => "UNKNOWN",
        Outcome::Failed => "FAILED",
    }
}

fn outcomes(tree: &Tree, done: &[(PathBuf, Outcome)]) -> Value {
    let map: Map<String, Value> = done
        .iter()
        .map(|(p, o)| (tree.relative(p), json!(name(*o))))
        .collect();
    assert_eq!(map.len(), done.len(), "a folder judged twice: {done:?}");
    Value::Object(map)
}

#[test]
fn every_golden_case_matches_java() {
    let all = cases("job-worktree-cleanup.json");
    assert_eq!(all.len(), CASE_COUNT);
    for case in &all {
        let at = case["name"].as_str().unwrap();
        let mut tree = Tree::build(case);
        let outside = tree.snapshot("outside");
        let home = TempDir::new("home");
        let cfg = case_config(case, &tree);
        let active = active_ids(case);
        let looked_up = Cell::new(false);
        let lookup = || {
            looked_up.set(true);
            // asked for only while the job lock is held, like Java
            let lock = cfg.root.join(".worktree-cleanup.lock");
            assert!(try_job_lock(&lock).unwrap().is_none(), "{at}");
            active.clone()
        };
        let round = run_once(
            &cfg,
            &cache(&tree.path("repos")),
            home.path(),
            &lookup,
            SystemTime::now(),
        )
        .unwrap_or_else(|e| panic!("{at}: {e}"));
        tree.release_holds();

        let (skip, done) = match round {
            Round::Skipped(reason) => (json!(reason), Vec::new()),
            Round::Done(done) => (Value::Null, done),
        };
        let out = json!({
            "skipReason": skip,
            "outcomes": outcomes(&tree, &done),
            "branches": tree.branches(),
            "worktreeMeta": tree.worktree_meta(),
            "remaining": tree.remaining(),
        });
        assert_eq!(out, case["out"], "{at}");
        assert_eq!(tree.snapshot("outside"), outside, "{at}: outside/ changed");
        assert_eq!(
            looked_up.get(),
            out["skipReason"] != "같은 worktree-root를 다른 워커가 정리 중",
            "{at}"
        );
        tree.finish();
    }
}

#[test]
fn judge_only_changes_nothing() {
    let all = cases("job-worktree-cleanup.json");
    assert_eq!(all.len(), CASE_COUNT);
    let mut compared = 0;
    for case in &all {
        let at = case["name"].as_str().unwrap();
        let tree = Tree::build(case);
        let home = TempDir::new("home");
        let cfg = case_config(case, &tree);
        let active = active_ids(case).unwrap_or_default();
        let before = (tree.remaining(), tree.mtimes(), tree.snapshot("outside"));

        let judged = judge_only(
            &cfg,
            &tree.path("repos"),
            home.path(),
            &active,
            SystemTime::now(),
        )
        .unwrap_or_else(|e| panic!("{at}: {e}"));

        assert_eq!(
            (tree.remaining(), tree.mtimes(), tree.snapshot("outside")),
            before,
            "{at}"
        );
        assert!(
            judged.iter().all(|(_, o)| *o != Outcome::Busy),
            "{at}: {judged:?}"
        );
        // it predicts the round: a held lock is the one thing it does not see
        if case["out"]["skipReason"].is_null() {
            let mut expected = case["out"]["outcomes"].clone();
            for value in expected.as_object_mut().unwrap().values_mut() {
                if value == "BUSY" {
                    *value = json!("REMOVED");
                }
            }
            assert_eq!(outcomes(&tree, &judged), expected, "{at}");
            compared += 1;
        }
        tree.finish();
    }
    assert_eq!(compared, CASE_COUNT - 2);
}

#[test]
fn summary_line_matches_java() {
    let mut checked = 0;
    for case in cases("job-summaries.json") {
        let i = &case["in"];
        if i["op"] != "worktreeCleanup" {
            continue;
        }
        let mut done = Vec::new();
        for (key, outcome) in [
            ("removed", Outcome::Removed),
            ("active", Outcome::Active),
            ("tooNew", Outcome::TooNew),
            ("busy", Outcome::Busy),
            ("gitLocked", Outcome::GitLocked),
            ("unknown", Outcome::Unknown),
            ("failed", Outcome::Failed),
        ] {
            for _ in 0..i[key].as_u64().unwrap() {
                done.push((PathBuf::new(), outcome));
            }
        }
        let days = i["retentionDays"].as_u64().unwrap() as u32;
        let want = case["out"].as_str().unwrap().replace("{ms}", "1234");
        assert_eq!(summary(&done, days, 1234), want);
        checked += 1;
    }
    assert_eq!(checked, 1);
}

// ---- a folder made again between the judgement and the lock -------------------------------------

#[test]
fn a_fresh_folder_is_judged_with_the_clock_of_the_locked_step() {
    let root = TempDir::new("wt-clock");
    let repos = TempDir::new("repos-clock");
    let home = TempDir::new("home");
    let dir = root.path().join("acme").join("ghost").join("task-9");
    std::fs::create_dir_all(&dir).unwrap();
    // the first judgement is told it is eight days from now; the locked one reads the real clock
    let round = run_once(
        &config(root.path().to_path_buf()),
        &cache(repos.path()),
        home.path(),
        &|| Ok(HashSet::new()),
        SystemTime::now() + 8 * DAY,
    );
    assert_eq!(round, Ok(Round::Done(vec![(dir.clone(), Outcome::TooNew)])));
    assert!(dir.is_dir());
}

// ---- the root guard -----------------------------------------------------------------------------

#[test]
fn refuses_the_home_folder() {
    let base = TempDir::new("guard");
    let home = base.path().join("users").join("fake");
    std::fs::create_dir_all(&home).unwrap();
    let file_system_root = base.path().ancestors().last().unwrap().to_path_buf();
    for root in [
        home.clone(),
        base.path().join("users"),
        file_system_root,
        home.join("..").join("fake"),
    ] {
        let err = guarded_root(&root, &home, "worktree-root").unwrap_err();
        assert!(
            err.starts_with("worktree-root가 홈·파일시스템 루트라 정리를 거부한다: "),
            "{}: {err}",
            root.display()
        );
    }
    assert_eq!(
        guarded_root(Path::new(""), &home, "worktree-root").unwrap_err(),
        "worktree-root(WORKTREE_ROOT)가 비어 있어 정리를 거부한다"
    );
    assert_eq!(
        guarded_root(Path::new("  "), &home, "repos-dir").unwrap_err(),
        "repos-dir(REPOS_DIR)이 비어 있어 정리를 거부한다"
    );
    // a filesystem root is refused for itself, not only for holding the home folder
    let root = base.path().ancestors().last().unwrap();
    assert!(guarded_root(root, &base.path().join("nobody"), "worktree-root").is_err());
    let file = base.path().join("file");
    std::fs::write(&file, "x").unwrap();
    for none in [base.path().join("missing"), file] {
        assert_eq!(guarded_root(&none, &home, "worktree-root"), Ok(None));
    }
    // a folder below home is fine, and the configured spelling comes back, not the resolved one
    let below = home.join("netis-maker");
    std::fs::create_dir_all(&below).unwrap();
    assert_eq!(
        guarded_root(&below, &home, "worktree-root"),
        Ok(Some(below.clone()))
    );
    // a home that does not exist cannot be inside the root
    assert_eq!(
        guarded_root(&below, &base.path().join("nobody"), "worktree-root"),
        Ok(Some(below))
    );

    let via_link = base.path().join("via-link");
    link(&via_link, &home);
    assert!(guarded_root(&via_link, &home, "worktree-root").is_err());
    std::fs::remove_dir(&via_link)
        .or_else(|_| std::fs::remove_file(&via_link))
        .unwrap();
}

#[test]
fn a_round_refuses_a_home_root_or_repos_dir() {
    let base = TempDir::new("guard-round");
    let home = base.path().join("home");
    let other = base.path().join("other");
    let old = home.join("acme").join("ghost").join("task-9");
    std::fs::create_dir_all(&old).unwrap();
    std::fs::create_dir_all(&other).unwrap();
    age_tree(&home, 30);
    let lookup = || -> Result<HashSet<i64>, String> { panic!("refused before the lookup") };
    let now = SystemTime::now();

    for (root, repos) in [(&home, &other), (&other, &home)] {
        let cfg = config(root.clone());
        assert!(run_once(&cfg, &cache(repos), &home, &lookup, now).is_err());
        assert!(judge_only(&cfg, repos, &home, &HashSet::new(), now).is_err());
    }
    assert!(old.is_dir());
    assert!(!home.join(".worktree-cleanup.lock").exists());
    assert!(!other.join(".worktree-cleanup.lock").exists());
}

#[test]
fn a_missing_root_is_nothing_to_do() {
    let base = TempDir::new("missing-root");
    let cfg = config(base.path().join("none"));
    let lookup = || -> Result<HashSet<i64>, String> { panic!("nothing to look up for") };
    let now = SystemTime::now();
    let home = base.path().join("home");
    let repos = base.path().join("repos");
    assert_eq!(
        run_once(&cfg, &cache(&repos), &home, &lookup, now),
        Ok(Round::Done(Vec::new()))
    );
    assert_eq!(
        judge_only(&cfg, &repos, &home, &HashSet::new(), now),
        Ok(Vec::new())
    );
    assert!(!cfg.root.exists());
    assert!(!repos.exists());
}

// ---- links --------------------------------------------------------------------------------------

#[test]
fn linked_levels_of_the_reference_folders_are_left_alone() {
    let base = TempDir::new("ref-links");
    let outside = base.path().join("outside");
    for p in ["all/task-1/1", "task/1", "ref"] {
        let dir = p.split('/').fold(outside.clone(), |d, c| d.join(c));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("keep.txt"), "keep").unwrap();
    }
    age_tree(&outside, 30);

    // `_refs` itself is a link; separately a task folder and a reference folder are links
    let linked_refs = base.path().join("wt1");
    link(&linked_refs.join("_refs"), &outside.join("all"));
    let linked_below = base.path().join("wt2");
    link(
        &linked_below.join("_refs").join("task-2"),
        &outside.join("task"),
    );
    link(
        &linked_below.join("_refs").join("task-3").join("5"),
        &outside.join("ref"),
    );

    for root in [linked_refs, linked_below] {
        let cfg = config(root.clone());
        let repos = base.path().join("repos");
        let now = SystemTime::now() + 30 * DAY;
        let lookup = || Ok(HashSet::new());
        assert_eq!(
            run_once(
                &cfg,
                &cache(&repos),
                &base.path().join("home"),
                &lookup,
                now
            ),
            Ok(Round::Done(Vec::new())),
            "{}",
            root.display()
        );
    }
    for p in ["all/task-1/1/keep.txt", "task/1/keep.txt", "ref/keep.txt"] {
        assert!(
            p.split('/')
                .fold(outside.clone(), |d, c| d.join(c))
                .is_file(),
            "{p}"
        );
    }
    for l in ["wt1/_refs", "wt2/_refs/task-2", "wt2/_refs/task-3/5"] {
        let l = l
            .split('/')
            .fold(base.path().to_path_buf(), |d, c| d.join(c));
        std::fs::remove_dir(&l)
            .or_else(|_| std::fs::remove_file(&l))
            .unwrap_or_else(|e| panic!("{}: link gone or not a link: {e}", l.display()));
    }
}

#[test]
fn a_linked_root_is_cleaned_through_its_configured_path() {
    let base = TempDir::new("linked-root");
    let real = base.path().join("real");
    std::fs::create_dir_all(real.join("acme").join("ghost").join("task-9")).unwrap();
    age_tree(&real, 30);
    let root = base.path().join("wt");
    link(&root, &real);
    let repos = base.path().join("repos");
    let round = run_once(
        &config(root.clone()),
        &cache(&repos),
        &base.path().join("home"),
        &|| Ok(HashSet::new()),
        SystemTime::now(),
    );
    let expected = root.join("acme").join("ghost").join("task-9");
    assert_eq!(round, Ok(Round::Done(vec![(expected, Outcome::Removed)])));
    assert!(!real.join("acme").join("ghost").join("task-9").exists());
    std::fs::remove_dir(&root)
        .or_else(|_| std::fs::remove_file(&root))
        .unwrap();
}

// ---- fsview -------------------------------------------------------------------------------------

#[test]
fn fsview_reads_without_following_links() {
    let base = TempDir::new("fsview");
    for d in ["b", "a"] {
        std::fs::create_dir(base.path().join(d)).unwrap();
    }
    std::fs::write(base.path().join("f"), "x").unwrap();
    let dangling = base.path().join("l");
    std::fs::create_dir(base.path().join("gone")).unwrap();
    link(&dangling, &base.path().join("gone"));
    std::fs::remove_dir(base.path().join("gone")).unwrap();

    assert_eq!(
        plain_dirs(base.path()).unwrap(),
        [base.path().join("a"), base.path().join("b")]
    );
    assert!(plain_dirs(&base.path().join("missing")).is_err());
    assert!(is_plain_dir(&base.path().join("a")));
    for no in ["f", "l", "missing"] {
        assert!(!is_plain_dir(&base.path().join(no)), "{no}");
    }
    assert_eq!(presence_no_follow(&dangling), Presence::Exists);
    assert_eq!(presence_following(&dangling), Presence::Absent);
    assert_eq!(
        presence_no_follow(&base.path().join("missing")),
        Presence::Absent
    );
    // any other error is "unknown"
    let bad = base.path().join("nul\0byte");
    assert_eq!(presence_no_follow(&bad), Presence::Unknown);
    assert_eq!(presence_following(&bad), Presence::Unknown);
    std::fs::remove_dir(&dangling)
        .or_else(|_| std::fs::remove_file(&dangling))
        .unwrap();
}
