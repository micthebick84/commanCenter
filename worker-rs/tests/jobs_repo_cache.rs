//! The repository cache cleanup job (Java `RepoCacheCleanupJob`): the golden cases of
//! `job-repo-cache-cleanup.json`, the log lines, the read-only judgement, the root guard, links
//! and held files. Temp folders only.

mod common;

use common::TempDir;
use common::tree::{Tree, age_tree, cases, link};
use netis_worker_rs::jobs::config::{DailyAt, RepoCacheConfig};
use netis_worker_rs::jobs::repo_cache::{
    Outcome, Report, abbreviate, holder_lines, human_bytes, judge_only, run_once, summary,
};
use netis_worker_rs::repo::GitCache;
use serde_json::{Map, Value, json};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

const CASE_COUNT: usize = 27;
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

fn config(worktree_root: PathBuf) -> RepoCacheConfig {
    RepoCacheConfig {
        at: DailyAt {
            hour: 3,
            minute: 0,
            second: 0,
        },
        unused_days: 30,
        worktree_root,
    }
}

fn case_config(case: &Value, tree: &Tree) -> RepoCacheConfig {
    let mut cfg = config(tree.path("worktrees"));
    for (key, value) in case["config"].as_object().expect("config") {
        match key.as_str() {
            "unusedDays" => cfg.unused_days = value.as_u64().unwrap() as u32,
            "worktreeRoot" => cfg.worktree_root = tree.path(value.as_str().unwrap()),
            other => panic!("unknown config key: {other}"),
        }
    }
    cfg
}

fn name(o: Outcome) -> &'static str {
    match o {
        Outcome::Deleted => "DELETED",
        Outcome::Recent => "RECENT",
        Outcome::Busy => "BUSY",
        Outcome::Worktree => "WORKTREE",
        Outcome::Unknown => "UNKNOWN",
        Outcome::Failed => "FAILED",
    }
}

fn outcomes(report: &Report) -> Value {
    let map: Map<String, Value> = report
        .outcomes
        .iter()
        .map(|(k, o)| (k.clone(), json!(name(*o))))
        .collect();
    assert_eq!(map.len(), report.outcomes.len(), "a cache judged twice");
    Value::Object(map)
}

/// Holder paths as the golden file writes them: `/`, and `{root}` for the case folder in either
/// spelling (git writes the path its own way).
fn holders(tree: &Tree, report: &Report) -> Value {
    let slashed = |p: &Path| {
        p.to_string_lossy()
            .replace('\\', "/")
            .trim_start_matches("//?/")
            .to_string()
    };
    let spellings = [
        slashed(&tree.root),
        slashed(&tree.root.canonicalize().unwrap()),
    ];
    let map: Map<String, Value> = report
        .holders
        .iter()
        .map(|(key, list)| {
            let list: Vec<String> = list
                .iter()
                .map(|s| {
                    let mut s = s.replace('\\', "/");
                    for root in &spellings {
                        s = s.replace(root.as_str(), "{root}");
                    }
                    s
                })
                .collect();
            (key.clone(), json!(list))
        })
        .collect();
    Value::Object(map)
}

fn all_cases() -> Vec<Value> {
    let all = cases("job-repo-cache-cleanup.json");
    assert_eq!(all.len(), CASE_COUNT);
    all
}

#[test]
fn every_golden_case_matches_java() {
    let mut ran = 0;
    for case in &all_cases() {
        let at = case["name"].as_str().unwrap();
        let mut tree = Tree::build(case);
        let outside = tree.snapshot("outside");
        let home = TempDir::new("home");
        let report = run_once(
            &case_config(case, &tree),
            &cache(&tree.path("repos")),
            home.path(),
            SystemTime::now(),
        )
        .unwrap_or_else(|e| panic!("{at}: {e}"));
        tree.release_holds();

        let skipped = report.is_none();
        let report = report.unwrap_or_default();
        let out = json!({
            "skipped": skipped,
            "outcomes": outcomes(&report),
            "holders": holders(&tree, &report),
            "trashLeft": report.trash_left,
            "remaining": tree.remaining(),
        });
        assert_eq!(out, case["out"], "{at}");
        assert_eq!(tree.snapshot("outside"), outside, "{at}: outside/ changed");
        tree.finish();
        ran += 1;
    }
    assert_eq!(ran, CASE_COUNT);
}

#[test]
fn judge_only_changes_nothing() {
    let mut compared = 0;
    for case in &all_cases() {
        let at = case["name"].as_str().unwrap();
        let tree = Tree::build(case);
        let home = TempDir::new("home");
        let before = (tree.remaining(), tree.mtimes(), tree.snapshot("outside"));

        let report = judge_only(
            &case_config(case, &tree),
            &tree.path("repos"),
            home.path(),
            SystemTime::now(),
        )
        .unwrap_or_else(|e| panic!("{at}: {e}"));

        assert_eq!(
            (tree.remaining(), tree.mtimes(), tree.snapshot("outside")),
            before,
            "{at}"
        );
        assert_eq!((report.freed_bytes, report.trash_left), (0, 0), "{at}");
        // it predicts the round: a held lock is the one thing it does not see
        if case["out"]["skipped"] == false {
            let mut expected = case["out"]["outcomes"].clone();
            for value in expected.as_object_mut().unwrap().values_mut() {
                if value == "BUSY" {
                    *value = json!("DELETED");
                }
            }
            assert_eq!(outcomes(&report), expected, "{at}");
            assert_eq!(holders(&tree, &report), case["out"]["holders"], "{at}");
            compared += 1;
        }
        tree.finish();
    }
    assert_eq!(compared, CASE_COUNT - 1);
}

#[test]
fn summary_and_holder_lines_match_java() {
    let mut checked = 0;
    for case in cases("job-summaries.json") {
        let i = &case["in"];
        if i["op"] != "repoCacheCleanup" {
            continue;
        }
        let mut report = Report {
            freed_bytes: i["freedBytes"].as_u64().unwrap(),
            trash_left: i["trashLeft"].as_u64().unwrap() as usize,
            ..Report::default()
        };
        for (key, outcome) in [
            ("deleted", Outcome::Deleted),
            ("recent", Outcome::Recent),
            ("busy", Outcome::Busy),
            ("worktree", Outcome::Worktree),
            ("unknown", Outcome::Unknown),
            ("failed", Outcome::Failed),
        ] {
            for n in 0..i[key].as_u64().unwrap() {
                let repo = format!("acme/{key}{n}");
                if outcome == Outcome::Worktree {
                    let holder = i["holder"].as_str().unwrap();
                    let holder = holder.replace("<name>", &format!("{key}{n}"));
                    report.holders.push((repo.clone(), vec![holder]));
                }
                report.outcomes.push((repo, outcome));
            }
        }
        let days = i["unusedDays"].as_u64().unwrap() as u32;
        let want = case["out"]["summary"].as_str().unwrap();
        assert_eq!(summary(&report, days, 1234), want.replace("{ms}", "1234"));
        assert_eq!(json!(holder_lines(&report)), case["out"]["holders"]);
        checked += 1;
    }
    assert_eq!(checked, 1);
}

#[test]
fn sizes_and_long_lists_match_java() {
    let (mut sizes, mut lists) = (0, 0);
    for case in cases("job-summaries.json") {
        let i = &case["in"];
        let want = || case["out"].as_str().unwrap();
        if i["op"] == "humanBytes" {
            assert_eq!(human_bytes(i["bytes"].as_u64().unwrap()), want());
            sizes += 1;
        } else if i["op"] == "abbreviate" {
            let items: Vec<String> = serde_json::from_value(i["items"].clone()).unwrap();
            assert_eq!(abbreviate(&items), want());
            lists += 1;
        }
    }
    assert_eq!((sizes, lists), (11, 5));
    // Java's %.1f rounds a tie up, Rust's {:.1} to even
    assert_eq!(human_bytes(1280), "1.3 KB");
    assert_eq!(human_bytes(1024 * 1024 + 256 * 1024), "1.3 MB");
}

// ---- one cache in a temp folder ------------------------------------------------------------------

/// `repos/acme/widgets` with its lock file and marker, all 31 days old; no git needed.
struct Old {
    base: TempDir,
}

impl Old {
    fn new() -> Old {
        let old = Old {
            base: TempDir::new("repo-cache"),
        };
        old.write("repos/acme/widgets/.git/HEAD", "ref");
        old.write("repos/acme/widgets/a.txt", "hello");
        old.write("repos/acme/widgets.lock", "");
        old.write("repos/acme/widgets.last-used", "marker");
        age_tree(&old.path("repos"), 31);
        old
    }

    fn path(&self, relative: &str) -> PathBuf {
        relative
            .split('/')
            .fold(self.base.path().to_path_buf(), |p, c| p.join(c))
    }

    fn write(&self, relative: &str, text: &str) {
        let path = self.path(relative);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
    }

    fn round(&self) -> Result<Option<Report>, String> {
        run_once(
            &config(self.path("worktrees")),
            &cache(&self.path("repos")),
            &self.path("home"),
            SystemTime::now(),
        )
    }

    fn report(&self) -> Report {
        self.round().unwrap().expect("not skipped")
    }
}

fn only(report: &Report) -> Outcome {
    assert_eq!(report.outcomes.len(), 1, "{report:?}");
    assert_eq!(report.outcomes[0].0, "acme/widgets");
    report.outcomes[0].1
}

fn unlink(path: &Path) {
    std::fs::remove_dir(path)
        .or_else(|_| std::fs::remove_file(path))
        .unwrap_or_else(|e| panic!("{}: link gone or not a link: {e}", path.display()));
}

#[test]
fn the_lock_file_survives_and_the_marker_goes() {
    let t = Old::new();
    let report = t.report();
    assert_eq!(only(&report), Outcome::Deleted);
    // HEAD (3) + a.txt (5)
    assert_eq!(report.freed_bytes, 8);
    assert!(!t.path("repos/acme/widgets").exists());
    assert!(!t.path("repos/acme/widgets.last-used").exists());
    assert!(t.path("repos/acme/widgets.lock").is_file());
    assert_eq!(
        std::fs::read_dir(t.path("repos/.trash")).unwrap().count(),
        0
    );
}

#[test]
fn a_time_in_the_future_is_recent() {
    let t = Old::new();
    let report = run_once(
        &config(t.path("worktrees")),
        &cache(&t.path("repos")),
        &t.path("home"),
        SystemTime::now() - 60 * DAY,
    );
    assert_eq!(only(&report.unwrap().unwrap()), Outcome::Recent);
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
}

#[test]
fn a_linked_owner_is_skipped() {
    let t = Old::new();
    std::fs::rename(t.path("repos/acme"), t.path("outside")).unwrap();
    link(&t.path("repos/acme"), &t.path("outside"));

    let report = t.report();

    assert_eq!(report.outcomes, Vec::new());
    assert!(t.path("repos/.trash").is_dir(), "the round did not run");
    for p in ["widgets/a.txt", "widgets.last-used", "widgets.lock"] {
        assert!(t.path(&format!("outside/{p}")).is_file(), "{p}");
    }
    unlink(&t.path("repos/acme"));
}

#[test]
fn a_linked_cache_or_git_folder_is_not_deleted() {
    // the cache folder itself
    let t = Old::new();
    std::fs::rename(t.path("repos/acme/widgets"), t.path("outside")).unwrap();
    link(&t.path("repos/acme/widgets"), &t.path("outside"));
    assert_eq!(t.report().outcomes, Vec::new());
    assert!(t.path("outside/a.txt").is_file());
    unlink(&t.path("repos/acme/widgets"));

    // its .git
    let t = Old::new();
    std::fs::rename(t.path("repos/acme/widgets/.git"), t.path("outside")).unwrap();
    link(&t.path("repos/acme/widgets/.git"), &t.path("outside"));
    assert_eq!(only(&t.report()), Outcome::Unknown);
    assert!(t.path("outside/HEAD").is_file());
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
    unlink(&t.path("repos/acme/widgets/.git"));
}

/// Configured and resolved paths differ here; a relative gitdir starts from the resolved one.
#[test]
fn a_repos_dir_and_worktree_root_behind_links_work_like_plain_ones() {
    for held in [true, false] {
        let t = Old::new();
        let linked = TempDir::new("linked");
        let (repos, wt) = (linked.path().join("repos"), linked.path().join("wt"));
        link(&repos, &t.path("repos"));
        if held {
            t.write("worktrees/task-1/.git", "x");
            t.write(
                "repos/acme/widgets/.git/worktrees/task-1/gitdir",
                "../../../../../../worktrees/task-1/.git",
            );
            age_tree(&t.path("repos/acme/widgets/.git"), 31);
        } else {
            std::fs::create_dir_all(t.path("worktrees")).unwrap();
            let gone = wt.join("gone").join(".git");
            t.write(
                "repos/acme/widgets/.git/worktrees/gone/gitdir",
                gone.to_str().unwrap(),
            );
            age_tree(&t.path("repos/acme/widgets/.git"), 31);
        }
        link(&wt, &t.path("worktrees"));

        let report = run_once(
            &config(wt.clone()),
            &cache(&repos),
            &t.path("home"),
            SystemTime::now(),
        );
        let report = report.unwrap().unwrap();

        if held {
            assert_eq!(only(&report), Outcome::Worktree);
            let holder = &report.holders[0].1[0];
            assert!(!holder.contains("?"), "{holder}");
            assert!(Path::new(holder).join(".git").is_file(), "{holder}");
        } else {
            assert_eq!(only(&report), Outcome::Deleted);
            assert_eq!(report.trash_left, 0);
            assert!(!t.path("repos/acme/widgets").exists());
        }
        unlink(&repos);
        unlink(&wt);
    }
}

/// Differs from Java on purpose: a link that leads nowhere is not a confirmed absence.
#[test]
fn a_worktree_behind_a_broken_link_holds_the_cache() {
    // a folder above the worktree is the broken link, or the worktree folder itself
    for level in ["worktrees/l", "worktrees/l/task-1"] {
        let t = Old::new();
        std::fs::create_dir_all(t.path("volume")).unwrap();
        link(&t.path(level), &t.path("volume"));
        let gitdir = t.path("worktrees/l/task-1/.git");
        t.write(
            "repos/acme/widgets/.git/worktrees/task-1/gitdir",
            gitdir.to_str().unwrap(),
        );
        age_tree(&t.path("repos/acme/widgets/.git"), 31);
        std::fs::remove_dir(t.path("volume")).unwrap();

        let judged = judge_only(
            &config(t.path("worktrees")),
            &t.path("repos"),
            &t.path("home"),
            SystemTime::now(),
        )
        .unwrap();
        let done = t.report();

        let want = format!(
            "{} (상위 경로 존재 확인 불가: {})",
            t.path("worktrees/l/task-1").display(),
            t.path(level).display()
        );
        for report in [judged, done] {
            assert_eq!(only(&report), Outcome::Worktree, "{level}");
            assert_eq!(report.holders[0].1, vec![want.clone()], "{level}");
        }
        assert!(t.path("repos/acme/widgets/a.txt").is_file(), "{level}");
        unlink(&t.path(level));
    }
}

#[test]
fn a_linked_trash_folder_fails_the_round() {
    let t = Old::new();
    t.write("outside/acme+gone-1/pack", "x");
    link(&t.path("repos/.trash"), &t.path("outside"));

    let err = t.round().unwrap_err();
    let judged = judge_only(
        &config(t.path("worktrees")),
        &t.path("repos"),
        &t.path("home"),
        SystemTime::now(),
    );

    assert!(
        err.starts_with("휴지통 경로가 디렉터리가 아님(링크?): "),
        "{err}"
    );
    assert_eq!(judged.unwrap_err(), err);
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
    assert!(t.path("outside/acme+gone-1/pack").is_file());
    assert_eq!(std::fs::read_dir(t.path("outside")).unwrap().count(), 1);
    unlink(&t.path("repos/.trash"));

    // a file in its place is refused the same way
    std::fs::write(t.path("repos/.trash"), "x").unwrap();
    assert!(t.round().is_err());
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
}

#[test]
fn a_link_in_the_trash_is_removed_as_an_entry() {
    let t = Old::new();
    t.write("outside/keep.txt", "keep");
    link(&t.path("repos/.trash/linked"), &t.path("outside"));
    link(
        &t.path("repos/.trash/acme+gone-1/inner"),
        &t.path("outside"),
    );

    let report = t.report();

    assert_eq!(report.trash_left, 0);
    assert!(t.path("outside/keep.txt").is_file());
    assert_eq!(
        std::fs::read_dir(t.path("repos/.trash")).unwrap().count(),
        0
    );
}

#[test]
fn refuses_home_and_a_missing_repos_dir_is_nothing_to_do() {
    let t = Old::new();
    let cfg = config(t.path("worktrees"));
    let now = SystemTime::now();
    let repos = t.path("repos");
    for (dir, home) in [(&repos, &repos), (&repos, &repos.join("acme"))] {
        assert!(run_once(&cfg, &cache(dir), home, now).is_err());
        assert!(judge_only(&cfg, dir, home, now).is_err());
    }
    assert_eq!(
        run_once(&cfg, &cache(Path::new("")), &t.path("home"), now),
        Err("repos-dir(REPOS_DIR)이 비어 있어 정리를 거부한다".to_string())
    );
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
    assert!(!t.path("repos/.repo-cache-cleanup.lock").exists());
    assert!(!t.path("repos/.trash").exists());

    let none = t.path("none");
    assert_eq!(
        run_once(&cfg, &cache(&none), &t.path("home"), now),
        Ok(Some(Report::default()))
    );
    assert_eq!(
        judge_only(&cfg, &none, &t.path("home"), now),
        Ok(Report::default())
    );
    assert!(!none.exists());
}

#[test]
fn a_worktree_entry_that_cannot_be_judged_holds_the_cache() {
    let meta = "repos/acme/widgets/.git/worktrees";
    let t = Old::new();
    t.write("outside/entry/gitdir", "/fake/gone/.git");
    link(&t.path(&format!("{meta}/linked")), &t.path("outside/entry"));
    // a gitdir naming an existing folder outside worktree-root
    t.write("elsewhere/task-1/.git", "x");
    let gitdir = t.path("elsewhere/task-1/.git");
    t.write(&format!("{meta}/outside/gitdir"), gitdir.to_str().unwrap());
    t.write(&format!("{meta}/broken/gitdir"), "a\0b");
    age_tree(&t.path("repos/acme/widgets/.git"), 31);

    let report = t.report();

    assert_eq!(only(&report), Outcome::Worktree);
    let at = |name: &str| t.path(&format!("{meta}/{name}")).display().to_string();
    let mut expected = vec![
        format!("{} (디렉터리 아님)", at("linked")),
        format!("{} (gitdir 경로 해석 실패)", at("broken")),
        t.path("elsewhere/task-1").display().to_string(),
    ];
    let mut held = report.holders[0].1.clone();
    expected.sort();
    held.sort();
    assert_eq!(held, expected);
    unlink(&t.path(&format!("{meta}/linked")));
}

#[cfg(windows)]
#[test]
fn a_gitdir_that_cannot_be_read_holds_the_cache() {
    let t = Old::new();
    let entry = "repos/acme/widgets/.git/worktrees/task-1";
    t.write(&format!("{entry}/gitdir"), "/fake/gone/.git");
    age_tree(&t.path("repos/acme/widgets/.git"), 31);
    let held = hold(&t.path(&format!("{entry}/gitdir")), 0);

    let report = t.report();
    drop(held);

    assert_eq!(only(&report), Outcome::Worktree);
    assert!(
        report.holders[0].1[0].ends_with("(gitdir 읽기 실패)"),
        "{report:?}"
    );
    assert!(t.path("repos/acme/widgets/a.txt").is_file());
}

#[cfg(windows)]
fn hold(path: &Path, share: u32) -> std::fs::File {
    use std::os::windows::fs::OpenOptionsExt;
    std::fs::OpenOptions::new()
        .read(true)
        .share_mode(share)
        .open(path)
        .unwrap()
}

#[cfg(windows)]
#[test]
fn a_cache_that_cannot_be_moved_stays_whole() {
    let t = Old::new();
    let held = hold(&t.path("repos/acme/widgets/a.txt"), 0);

    let report = t.report();

    assert_eq!(only(&report), Outcome::Failed);
    assert_eq!((report.freed_bytes, report.trash_left), (0, 0));
    drop(held);
    for p in [
        "widgets/a.txt",
        "widgets/.git/HEAD",
        "widgets.last-used",
        "widgets.lock",
    ] {
        assert!(t.path(&format!("repos/acme/{p}")).is_file(), "{p}");
    }
    assert_eq!(
        std::fs::read_dir(t.path("repos/.trash")).unwrap().count(),
        0
    );
}

#[cfg(windows)]
#[test]
fn an_undeletable_trash_entry_is_counted_and_retried() {
    let t = Old::new();
    t.write("repos/.trash/acme+gone-1/pack", "x");
    // shared for reading and writing, not for deleting
    let held = hold(&t.path("repos/.trash/acme+gone-1/pack"), 3);

    let first = t.report();
    assert_eq!(only(&first), Outcome::Deleted);
    assert_eq!(first.trash_left, 1);
    assert!(t.path("repos/.trash/acme+gone-1/pack").is_file());

    drop(held);
    let second = t.report();
    assert_eq!((second.trash_left, second.freed_bytes), (0, 1));
    assert!(!t.path("repos/.trash/acme+gone-1").exists());
}

#[cfg(unix)]
#[test]
fn an_undeletable_trash_entry_is_counted_and_retried() {
    use std::os::unix::fs::{MetadataExt, PermissionsExt};
    let t = Old::new();
    t.write("repos/.trash/acme+gone-1/pack", "x");
    // root ignores the permission
    if std::fs::metadata(t.base.path()).unwrap().uid() == 0 {
        return;
    }
    let entry = t.path("repos/.trash/acme+gone-1");
    let mode = |m| std::fs::set_permissions(&entry, std::fs::Permissions::from_mode(m)).unwrap();
    mode(0o555);
    let first = t.report();
    mode(0o755);
    assert_eq!(only(&first), Outcome::Deleted);
    assert_eq!(first.trash_left, 1);

    let second = t.report();
    assert_eq!((second.trash_left, second.freed_bytes), (0, 1));
    assert!(!entry.exists());
}
