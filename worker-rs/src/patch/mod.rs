//! Close partial patch (Java `workerdaemon/patch`): the pure parts — Java string order and cuts, the "before"
//! commit, the hash list comparison, the ignore globs, and the artifact scanner that hashes and extracts entries.

pub mod base;
pub mod diff;
pub mod glob;
pub mod info;
pub mod javastr;
pub mod manifest;
pub mod scan;
pub mod zipwrite;
