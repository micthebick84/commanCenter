//! NetisMaker worker daemon, Rust pilot (analysis, deploy, undeploy and task-close tasks, and
//! the periodic jobs named by `WORKER_JOBS`).

pub mod analysis;
pub mod api;
pub mod artifact;
pub mod auth_probe;
pub mod claude;
pub mod close;
pub mod closer;
pub mod config;
pub mod contract;
pub mod deploy;
pub mod dns;
pub mod docker;
pub mod dockerfile;
pub mod dto;
pub mod javatime;
pub mod jobs;
pub mod log;
pub mod mask;
pub mod mcp;
pub mod note;
pub mod overrides;
pub mod parser;
pub mod patch;
pub mod prebuild;
pub mod proc;
pub mod repo;
pub mod report;
pub mod runner;
pub mod worktree;
pub mod zipread;
