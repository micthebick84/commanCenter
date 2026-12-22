//! Runs the `setup` steps of the folder-shaped cleanup cases (`job-worktree-cleanup.json`,
//! `job-repo-cache-cleanup.json`) and collects what a round left behind, the way Java
//! `WorkerRsCleanupCasesTest` does. An unknown step or config key fails the test; an unknown
//! `out` key fails it too when the test compares the whole `out` object.
#![allow(dead_code)]

use super::TempDir;
use netis_worker_rs::worktree::delete_tree_counted;
use serde_json::{Map, Value, json};
use std::collections::BTreeMap;
use std::fs::{File, OpenOptions};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, SystemTime};

/// The cases of one contract file.
pub fn cases(file: &str) -> Vec<Value> {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("contract/cases")
        .join(file);
    let text = std::fs::read_to_string(&path).expect("read contract cases");
    serde_json::from_str(&text).expect("contract cases are a JSON array")
}

/// One built case folder.
pub struct Tree {
    /// The case folder: `repos/`, `worktrees/`, `outside/` and whatever the steps made.
    pub root: PathBuf,
    setup: Vec<Value>,
    held: Vec<File>,
    git_config: PathBuf,
    _tmp: TempDir,
}

impl Tree {
    pub fn build(case: &Value) -> Tree {
        for key in case.as_object().expect("case").keys() {
            let known = ["name", "setup", "config", "active", "out"];
            assert!(known.contains(&key.as_str()), "unknown case key: {key}");
        }
        let tmp = TempDir::new("case");
        let root = tmp.path().join("c");
        for d in ["repos", "worktrees", "outside"] {
            std::fs::create_dir_all(root.join(d)).unwrap();
        }
        let git_config = tmp.path().join("empty.gitconfig");
        std::fs::write(&git_config, "").unwrap();
        let setup = case["setup"].as_array().expect("setup").clone();
        let mut tree = Tree {
            root,
            setup: Vec::new(),
            held: Vec::new(),
            git_config,
            _tmp: tmp,
        };
        for step in &setup {
            tree.apply(step);
        }
        tree.setup = setup;
        tree
    }

    /// The path of a case-relative `/` path, with native separators.
    pub fn path(&self, relative: &str) -> PathBuf {
        relative
            .split('/')
            .fold(self.root.clone(), |p, c| p.join(c))
    }

    /// `path` relative to the case folder, with `/`.
    pub fn relative(&self, path: &Path) -> String {
        path.strip_prefix(&self.root)
            .unwrap_or_else(|_| panic!("{} is outside the case folder", path.display()))
            .components()
            .map(|c| c.as_os_str().to_string_lossy().into_owned())
            .collect::<Vec<_>>()
            .join("/")
    }

    fn apply(&mut self, step: &Value) {
        let text = |key: &str| {
            step[key]
                .as_str()
                .unwrap_or_else(|| panic!("step without {key}: {step}"))
        };
        let days = || step["days"].as_u64().expect("days");
        let fields: &[&str] = match text("op") {
            "dir" | "repo" | "hold" => &["path"],
            "file" => &["path", "text"],
            "branch" => &["repo", "name"],
            "worktree" | "gitlock" => &["repo", "path"],
            "link" => &["path", "target"],
            "ageTree" | "age" => &["path", "days"],
            other => panic!("unknown setup step: {other}"),
        };
        for key in step.as_object().expect("step").keys() {
            assert!(
                key == "op" || fields.contains(&key.as_str()),
                "unknown field in a step: {step}"
            );
        }
        match text("op") {
            "dir" => std::fs::create_dir_all(self.path(text("path"))).unwrap(),
            "file" => {
                let path = self.path(text("path"));
                std::fs::create_dir_all(path.parent().unwrap()).unwrap();
                let root = self.root.to_string_lossy().replace('\\', "/");
                std::fs::write(path, text("text").replace("{root}", &root)).unwrap();
            }
            "repo" => {
                let repo = self.path(text("path"));
                std::fs::create_dir_all(&repo).unwrap();
                self.git(&repo, &["init", "-b", "main"]);
                std::fs::write(repo.join("a.txt"), "hello").unwrap();
                self.git(&repo, &["add", "-A"]);
                self.git(&repo, &["commit", "-m", "init"]);
            }
            "branch" => {
                self.git(&self.path(text("repo")), &["branch", text("name")]);
            }
            "worktree" => {
                let dir = self.path(text("path"));
                let dir = dir.to_string_lossy();
                self.git(
                    &self.path(text("repo")),
                    &["worktree", "add", "--detach", &dir],
                );
            }
            "gitlock" => {
                let dir = self.path(text("path"));
                let dir = dir.to_string_lossy();
                self.git(&self.path(text("repo")), &["worktree", "lock", &dir]);
            }
            "link" => link(&self.path(text("path")), &self.path(text("target"))),
            "ageTree" => age_tree(&self.path(text("path")), days()),
            "age" => age(&self.path(text("path")), days()),
            "hold" => {
                let path = self.path(text("path"));
                std::fs::create_dir_all(path.parent().unwrap()).unwrap();
                let file = OpenOptions::new()
                    .create(true)
                    .write(true)
                    .truncate(false)
                    .open(path)
                    .unwrap();
                file.lock().unwrap();
                self.held.push(file);
            }
            other => panic!("unknown setup step: {other}"),
        }
    }

    pub fn release_holds(&mut self) {
        self.held.clear();
    }

    pub fn git(&self, dir: &Path, args: &[&str]) -> String {
        let out = Command::new("git")
            .current_dir(dir)
            .args([
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                "-c",
                "core.longpaths=true",
            ])
            .args(args)
            .env("GIT_CONFIG_GLOBAL", &self.git_config)
            .env("GIT_CONFIG_NOSYSTEM", "1")
            .output()
            .expect("run git");
        assert!(
            out.status.success(),
            "git {args:?} failed: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        String::from_utf8_lossy(&out.stdout).into_owned()
    }

    fn repo_steps(&self) -> impl Iterator<Item = &str> {
        self.setup
            .iter()
            .filter(|s| s["op"] == "repo")
            .map(|s| s["path"].as_str().unwrap())
    }

    /// `out.branches`: the sorted local branches of every `repo` step that still has `.git`.
    pub fn branches(&self) -> Value {
        let mut out = Map::new();
        for path in self.repo_steps() {
            let repo = self.path(path);
            if !repo.join(".git").is_dir() {
                continue;
            }
            let listed = self.git(
                &repo,
                &["for-each-ref", "--format=%(refname:short)", "refs/heads"],
            );
            let mut names: Vec<&str> = listed.lines().collect();
            names.sort_unstable();
            out.insert(path.to_string(), json!(names));
        }
        Value::Object(out)
    }

    /// `out.worktreeMeta`: the sorted names under `.git/worktrees` of every `repo` step.
    pub fn worktree_meta(&self) -> Value {
        let mut out = Map::new();
        for path in self.repo_steps() {
            let meta = self.path(path).join(".git").join("worktrees");
            let mut names: Vec<String> = Vec::new();
            if meta.is_dir() {
                for entry in std::fs::read_dir(meta).unwrap() {
                    names.push(entry.unwrap().file_name().to_string_lossy().into_owned());
                }
            }
            names.sort();
            out.insert(path.to_string(), json!(names));
        }
        Value::Object(out)
    }

    /// `out.remaining`: every entry, sorted; `.git` is listed but not entered, links end with
    /// ` -> link` and are not followed.
    pub fn remaining(&self) -> Vec<String> {
        let mut found = Vec::new();
        walk(&self.root, &mut |path, is_link| {
            let suffix = if is_link { " -> link" } else { "" };
            found.push(format!("{}{suffix}", self.relative(path)));
            path.file_name().is_none_or(|n| n != ".git")
        });
        found.sort();
        found
    }

    /// Every entry under `relative` (`.git` included) with the bytes of each file.
    pub fn snapshot(&self, relative: &str) -> BTreeMap<String, Option<Vec<u8>>> {
        let mut found = BTreeMap::new();
        walk(&self.path(relative), &mut |path, is_link| {
            let bytes = (!is_link && path.is_file()).then(|| std::fs::read(path).unwrap());
            let suffix = if is_link { " -> link" } else { "" };
            found.insert(format!("{}{suffix}", self.relative(path)), bytes);
            true
        });
        found
    }

    /// The modification time of every entry of the case folder (links: of the link itself).
    pub fn mtimes(&self) -> BTreeMap<String, SystemTime> {
        let mut found = BTreeMap::new();
        walk(&self.root, &mut |path, _| {
            let time = std::fs::symlink_metadata(path).unwrap().modified().unwrap();
            found.insert(self.relative(path), time);
            true
        });
        found
    }

    /// Deletes the case folder without following links and fails when something is left.
    pub fn finish(mut self) {
        self.release_holds();
        let deleted = delete_tree_counted(&self.root);
        assert_eq!(
            deleted.failures, 0,
            "case folder not removed: {:?}",
            deleted.first_error
        );
    }
}

/// Every entry below `dir`; `visit` says whether to enter a folder. Links are never entered.
fn walk(dir: &Path, visit: &mut dyn FnMut(&Path, bool) -> bool) {
    for entry in std::fs::read_dir(dir).unwrap() {
        let path = entry.unwrap().path();
        let meta = std::fs::symlink_metadata(&path).unwrap();
        let link = is_link(&meta);
        let enter = visit(&path, link);
        if enter && !link && meta.is_dir() {
            walk(&path, visit);
        }
    }
}

#[cfg(windows)]
fn is_link(meta: &std::fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    meta.file_attributes() & 0x400 != 0
}

#[cfg(not(windows))]
fn is_link(meta: &std::fs::Metadata) -> bool {
    meta.file_type().is_symlink()
}

/// A junction on Windows, a symlink elsewhere.
pub fn link(link: &Path, target: &Path) {
    std::fs::create_dir_all(link.parent().unwrap()).unwrap();
    #[cfg(windows)]
    {
        let out = Command::new("cmd")
            .args(["/c", "mklink", "/J"])
            .arg(link)
            .arg(target)
            .output()
            .expect("run mklink");
        assert!(
            out.status.success(),
            "mklink /J failed: {}",
            String::from_utf8_lossy(&out.stderr)
        );
    }
    #[cfg(unix)]
    std::os::unix::fs::symlink(target, link).unwrap();
}

/// Sets one entry's modification time to `days` ago. Works on folders and read-only files.
pub fn age(path: &Path, days: u64) {
    let mut options = OpenOptions::new();
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        // FILE_WRITE_ATTRIBUTES; FILE_FLAG_BACKUP_SEMANTICS opens folders
        options.access_mode(0x0100).custom_flags(0x0200_0000);
    }
    #[cfg(not(windows))]
    options.read(true);
    let file = options.open(path).unwrap();
    file.set_modified(SystemTime::now() - Duration::from_secs(days * 86_400))
        .unwrap();
}

/// [`age`] for everything under `path`, deepest first, `path` last; links are left alone.
pub fn age_tree(path: &Path, days: u64) {
    let meta = std::fs::symlink_metadata(path).unwrap();
    if is_link(&meta) {
        return;
    }
    if meta.is_dir() {
        for entry in std::fs::read_dir(path).unwrap() {
            age_tree(&entry.unwrap().path(), days);
        }
    }
    age(path, days);
}
