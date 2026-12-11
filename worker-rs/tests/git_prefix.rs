//! Every worker git command starts with `git -c core.longpaths=true` (`repo::git_command` /
//! `repo::git_argv`, Java `WorkerGit`): a git started any other way stops with `Filename too long`
//! on a Windows checkout path past 260 characters. The real-git check (`tests/long_paths.rs`) runs
//! on Windows only, so this source check catches a new call site on every CI system.

use netis_worker_rs::repo::{GIT_LONG_PATHS, git_argv, git_command};
use std::fs;
use std::path::{Path, PathBuf};

fn rust_files(dir: &Path, out: &mut Vec<PathBuf>) {
    for entry in fs::read_dir(dir).expect("read src dir") {
        let path = entry.expect("dir entry").path();
        if path.is_dir() {
            rust_files(&path, out);
        } else if path.extension().is_some_and(|e| e == "rs") {
            out.push(path);
        }
    }
}

#[test]
fn only_the_repo_helpers_spell_the_git_executable() {
    let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("src");
    let mut files = Vec::new();
    rust_files(&src, &mut files);
    files.sort();
    let mut found = Vec::new();
    for file in &files {
        let rel = file
            .strip_prefix(&src)
            .expect("under src")
            .to_string_lossy()
            .replace('\\', "/");
        let text = fs::read_to_string(file).expect("read source");
        for (i, line) in text.lines().enumerate() {
            if line.contains("\"git\"") {
                found.push(format!("{rel}:{}: {}", i + 1, line.trim()));
            }
        }
    }
    // `git_command` and `git_argv` in src/repo.rs, and nothing else: start git with those.
    assert_eq!(found.len(), 2, "{found:#?}");
    assert!(
        found.iter().all(|f| f.starts_with("repo.rs:")),
        "{found:#?}"
    );
}

#[test]
fn the_prefix_turns_long_paths_on_right_after_the_executable() {
    assert_eq!(GIT_LONG_PATHS, ["-c", "core.longpaths=true"]);
    assert_eq!(
        git_argv(&["status", "--porcelain"]),
        ["git", "-c", "core.longpaths=true", "status", "--porcelain"]
    );
    let cmd = git_command();
    assert_eq!(cmd.get_program(), "git");
    assert_eq!(
        cmd.get_args().collect::<Vec<_>>(),
        ["-c", "core.longpaths=true"]
    );
}
