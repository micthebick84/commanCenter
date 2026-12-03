//! Guards `src/db.rs` against drift from the Java usage SQL.
//!
//! Java `UsageRsContractTest.java_sql_matches_contract` writes the SQL the Java usage classes really execute to
//! `contract/java-sql.json`. This test compares that file byte for byte with `tests/data/java-sql.reviewed.json`,
//! the copy a human reviewed against `src/db.rs`. When Java SQL changes the contract file changes, this test fails,
//! and it stays red until someone checks that `db.rs` still behaves the same and copies the new file over the reviewed one.

const CONTRACT: &str = include_str!("../contract/java-sql.json");
const REVIEWED: &str = include_str!("data/java-sql.reviewed.json");

const MISMATCH: &str = "Java 사용량 SQL이 바뀌었다 — src/db.rs가 같은 동작인지 확인하고 고친 뒤 contract/java-sql.json을 tests/data/java-sql.reviewed.json으로 복사하라";

fn check_reviewed(contract: &str, reviewed: &str) -> Result<(), String> {
    if contract == reviewed {
        Ok(())
    } else {
        Err(MISMATCH.to_string())
    }
}

#[test]
fn java_usage_sql_matches_the_reviewed_copy() {
    check_reviewed(CONTRACT, REVIEWED).unwrap();
}

#[test]
fn mismatch_names_db_rs_and_the_copy_step() {
    assert_eq!(check_reviewed("a", "b"), Err(MISMATCH.to_string()));
}
