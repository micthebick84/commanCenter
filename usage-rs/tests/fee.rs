//! Replays every case of `contract/cases/fee-share.json` (Java `SubscriptionFeeShare.between`),
//! checks the ratio rule (`UsageSummaryService.ratio`) and guards the fee bodies against
//! `fee-request.json` / `fee-view.json` (Java `UsageRsContractTest`).

mod common;

use chrono::NaiveDate;
use common::{assert_all, cases, counts, date, instant, str_of};
use netis_usage_rs::dec::Dec;
use netis_usage_rs::dto::{FeeEntry, FeeRequest, FeeView};
use netis_usage_rs::fee::{FeeShare, between, ratio};
use netis_usage_rs::period::Window;
use serde_json::{Value, json};

const FEE_CASES: &str = include_str!("../contract/cases/fee-share.json");
const FEE_REQUEST: &str = include_str!("../contract/fee-request.json");
const FEE_VIEW: &str = include_str!("../contract/fee-view.json");

fn d(s: &str) -> Dec {
    Dec::parse(s).expect("decimal")
}

fn run(input: &Value) -> Value {
    let fees: Vec<FeeEntry> = input["fees"]
        .as_array()
        .expect("fees")
        .iter()
        .map(|f| FeeEntry {
            effective_from: date(f, "effectiveFrom"),
            monthly_fee: d(str_of(f, "monthlyFee")),
        })
        .collect();
    let w = Window {
        from: instant(input, "from"),
        to: instant(input, "to"),
    };
    let s = between(&fees, &w);
    json!({"share": s.share.to_plain_string(), "missingDays": s.missing_days, "anyFee": s.any_fee})
}

#[test]
fn fee_share_family_has_the_exact_case_count() {
    let cases = cases(FEE_CASES);
    assert_eq!(cases.len(), 40);
    assert_eq!(counts(&cases).get("feeShare"), Some(&40));
}

#[test]
fn every_fee_share_case_matches_java() {
    let cases = cases(FEE_CASES);
    let all: Vec<&Value> = cases.iter().collect();
    assert_all(&all, run);
}

/// `cost.divide(share, 2, HALF_UP)`; null when no fee history, a day without a fee, or a zero
/// share (each reason on its own).
#[test]
fn ratio_is_null_for_each_reason_and_rounds_half_up() {
    let share = |s: &str, missing: bool, any: bool| FeeShare {
        share: d(s),
        missing_days: missing,
        any_fee: any,
    };
    let cost = d("19.68");
    assert_eq!(ratio(&cost, &share("0", false, false)), None);
    assert_eq!(ratio(&cost, &share("96.6666666667", true, true)), None);
    assert_eq!(ratio(&cost, &share("0.0000000000", false, true)), None);
    let r = ratio(&cost, &share("96.6666666667", false, true)).expect("ratio");
    assert_eq!(r.to_plain_string(), "0.20");
    // half-up at the second decimal: 1.125 / 1 -> 1.13, and negative ties away from zero
    let r = ratio(&d("1.125"), &share("1", false, true)).expect("ratio");
    assert_eq!(r.to_plain_string(), "1.13");
    let r = ratio(&d("0"), &share("3", false, true)).expect("ratio");
    assert_eq!(r.to_plain_string(), "0.00");
}

#[test]
fn fee_request_reads_the_number_with_its_scale() {
    let req: FeeRequest = serde_json::from_str(FEE_REQUEST).expect("golden parses");
    assert_eq!(req.effective_from, NaiveDate::from_ymd_opt(2026, 11, 1));
    let fee = req.monthly_fee.expect("fee");
    assert_eq!(fee.to_plain_string(), "200.00");
    assert_eq!(fee.scale(), 2);

    let read = |body: &str| {
        serde_json::from_str::<FeeRequest>(body)
            .expect(body)
            .monthly_fee
            .map(|d| d.to_plain_string())
    };
    // digits beyond f64 precision survive; exponent and string forms like Jackson's BigDecimal
    assert_eq!(
        read(r#"{"monthlyFee": 12345678901234567890.123456789}"#).as_deref(),
        Some("12345678901234567890.123456789")
    );
    assert_eq!(read(r#"{"monthlyFee": 2E+2}"#).as_deref(), Some("200"));
    assert_eq!(
        read(r#"{"monthlyFee": "19.990"}"#).as_deref(),
        Some("19.990")
    );
    assert_eq!(read(r#"{"monthlyFee": null}"#), None);
    assert_eq!(read(r#"{"other": 1}"#), None);
    assert!(serde_json::from_str::<FeeRequest>(r#"{"monthlyFee": "abc"}"#).is_err());
    assert!(serde_json::from_str::<FeeRequest>(r#"{"monthlyFee": true}"#).is_err());
    assert!(serde_json::from_str::<FeeRequest>(r#"{"effectiveFrom": "2026-13-01"}"#).is_err());
}

#[test]
fn fee_view_serializes_like_java() {
    let view = FeeView {
        id: 7,
        effective_from: NaiveDate::from_ymd_opt(2026, 11, 1).expect("date"),
        monthly_fee: d("200.00"),
        currency: "USD".to_string(),
        created_by: "admin".to_string(),
        // stored in UTC, written in Seoul
        created_at: chrono::DateTime::parse_from_rfc3339("2026-11-15T03:00:00Z").expect("time"),
    };
    let text = serde_json::to_string_pretty(&view).expect("serializes") + "\n";
    assert_eq!(text, FEE_VIEW);
}
