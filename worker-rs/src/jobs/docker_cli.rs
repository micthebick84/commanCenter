//! The docker questions of the periodic jobs (Java `LocalDockerTarget`: `listOwnedContainers`,
//! `listOwnedImages`, `inspectGraceRef`, `status`).
//!
//! `Docker::run_plain` merges stdout and stderr, and the daemon is reached over ssh: a warning line
//! may stand before or after an answer even with exit code 0. So every answer is read line by
//! line, and what cannot be read counts as "not known", never as "gone" (spec 2026-12-22 §5.2):
//! - a container status is `Stopped` only on an exact answer or on "no such object / container";
//! - a listing that fails is an error, not an empty list.

use crate::claude::tail_utf16;
use crate::docker::{ContainerStatus, Docker};
use crate::javatime::parse_offset_date_time;
use crate::mask::mask_note;
use std::time::Duration;
use time::OffsetDateTime;

const QUERY_TIMEOUT: Duration = Duration::from_secs(30);
const REMOVE_TIMEOUT: Duration = Duration::from_secs(60);
const LABEL_FILTER: &str = "label=netis-maker.task";
/// Java `DockerGcPlanner.OWN_PREFIX`.
pub const OWN_PREFIX: &str = "netis-task-";
/// Docker output carried into one log line.
const OUTPUT_TAIL_UNITS: usize = 300;

#[derive(Debug, Clone, PartialEq)]
pub struct ContainerRow {
    pub name: String,
    pub state: String,
    /// Finish time (creation time if it never ran); `None` for a running one or an unreadable time.
    pub grace_ref: Option<OffsetDateTime>,
    pub image: String,
}

/// Runs `docker <args>`; anything but exit code 0 is an error carrying the end of the output.
fn run(d: &Docker, args: &[&str], timeout: Duration) -> Result<String, String> {
    let args: Vec<String> = args.iter().map(|a| a.to_string()).collect();
    let out = d
        .run_plain(&args, timeout)
        .map_err(|e| one_line(e.message()))?;
    if out.exit_code != 0 {
        return Err(format!("exit {}: {}", out.exit_code, one_line(&out.output)));
    }
    Ok(out.output)
}

/// Masked first, then cut to the end, on one line.
fn one_line(text: &str) -> String {
    let joined = mask_note(text.trim()).replace(['\r', '\n'], " ");
    tail_utf16(&joined, OUTPUT_TAIL_UNITS).0
}

fn fields(line: &str) -> Vec<&str> {
    line.split('|').map(str::trim).collect()
}

/// The labelled containers, stopped ones with their grace time.
pub fn owned_containers(d: &Docker) -> Result<Vec<ContainerRow>, String> {
    let output = run(
        d,
        &[
            "ps",
            "-a",
            "--filter",
            LABEL_FILTER,
            "--format",
            "{{.Names}}|{{.State}}|{{.Image}}",
        ],
        QUERY_TIMEOUT,
    )?;
    let mut rows = Vec::new();
    for line in output.lines().filter(|l| !l.trim().is_empty()) {
        let p = fields(line);
        let ours = line.contains(OWN_PREFIX);
        // names, states and image references never contain a space
        let shaped = p.len() == 3 && !(ours && p.iter().any(|f| f.contains(char::is_whitespace)));
        if !shaped {
            if ours {
                // an in-use image could be hidden in it
                return Err(format!("읽을 수 없는 줄: {}", one_line(line)));
            }
            continue;
        }
        let (name, state) = (p[0].to_string(), p[1].to_string());
        let grace_ref = if state.eq_ignore_ascii_case("running") {
            None
        } else {
            grace_ref(d, &name)
        };
        rows.push(ContainerRow {
            name,
            state,
            grace_ref,
            image: p[2].to_string(),
        });
    }
    Ok(rows)
}

/// Java `inspectGraceRef`: the finish time, or the creation time when it never ran (finish year
/// 2000 or earlier). Unlike Java an unreadable finish time gives `None` (the container stays):
/// the creation time is always older and could remove a container that stopped a minute ago.
pub fn grace_ref(d: &Docker, name: &str) -> Option<OffsetDateTime> {
    let output = run(
        d,
        &["inspect", "-f", "{{.State.FinishedAt}}|{{.Created}}", name],
        QUERY_TIMEOUT,
    )
    .ok()?;
    let mut answers = output.lines().map(fields).filter(|p| p.len() == 2);
    let p = answers.next()?;
    if answers.next().is_some() {
        return None;
    }
    let finished = parse_offset_date_time(p[0])?;
    if finished.year() > 2000 {
        Some(finished)
    } else {
        parse_offset_date_time(p[1])
    }
}

/// `repository:tag` of every `netis-task-*` image, in the order docker prints them (newest first).
pub fn own_images(d: &Docker) -> Result<Vec<String>, String> {
    let output = run(
        d,
        &["images", "--format", "{{.Repository}}:{{.Tag}}|{{.ID}}"],
        QUERY_TIMEOUT,
    )?;
    Ok(output
        .lines()
        .map(fields)
        .filter(|p| p.len() == 2 && p[0].starts_with(OWN_PREFIX))
        .map(|p| p[0].to_string())
        .collect())
}

/// The narrowed status of one container; a call that cannot run or times out is `Unknown`.
pub fn status(d: &Docker, container: &str) -> ContainerStatus {
    let args = [
        "inspect",
        "-f",
        "{{.State.Running}}|{{.State.Restarting}}",
        container,
    ]
    .map(str::to_string);
    match d.run_plain(&args, QUERY_TIMEOUT) {
        Ok(out) => classify(out.exit_code, &out.output),
        Err(_) => ContainerStatus::Unknown,
    }
}

/// Narrower than [`crate::docker::classify_status`] (and Java): "no such host" or an ssh warning
/// must not make a healthy deployment look lost.
pub fn classify(exit_code: i32, output: &str) -> ContainerStatus {
    if exit_code != 0 {
        let lower = output.to_lowercase();
        return if lower.contains("no such object") || lower.contains("no such container") {
            ContainerStatus::Stopped
        } else {
            ContainerStatus::Unknown
        };
    }
    let mut answers = output.lines().filter_map(|line| match line.trim() {
        "true|true" | "true|false" | "false|true" => Some(ContainerStatus::Running),
        "false|false" => Some(ContainerStatus::Stopped),
        _ => None,
    });
    match (answers.next(), answers.next()) {
        (Some(status), None) => status,
        _ => ContainerStatus::Unknown,
    }
}

/// `rm -f`.
pub fn remove_container(d: &Docker, name: &str) -> Result<(), String> {
    run(d, &["rm", "-f", name], REMOVE_TIMEOUT).map(|_| ())
}

/// `rmi`, never forced: docker refuses an image that is in use.
pub fn remove_image(d: &Docker, image: &str) -> Result<(), String> {
    run(d, &["rmi", image], REMOVE_TIMEOUT).map(|_| ())
}

/// Removes our untagged images (left behind when a build reuses a tag).
pub fn prune_dangling(d: &Docker) -> Result<(), String> {
    run(
        d,
        &["image", "prune", "-f", "--filter", LABEL_FILTER],
        REMOVE_TIMEOUT,
    )
    .map(|_| ())
}
