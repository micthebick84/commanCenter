//! Exact decimals with Java `BigDecimal` semantics, scale included.
//!
//! A [`Dec`] is an unscaled big integer and a signed scale: value = unscaled × 10^-scale, like
//! `BigDecimal`. Every operation produces the scale Java produces, because the CSV prints raw costs
//! with `toPlainString()` and the scale of an input price or fee changes the scale of the outputs.
//! No floating point anywhere.
//!
//! Equality and ordering are numeric (Java `compareTo`), so `2.0 == 2`; compare
//! [`Dec::to_plain_string`] when the scale matters.

use num_bigint::BigInt;
use num_integer::Integer;
use num_traits::{One, Signed, Zero};
use serde::de::{self, Deserialize, Deserializer, Visitor};
use std::cmp::Ordering;
use std::fmt;
use std::str::FromStr;

#[derive(Clone)]
pub struct Dec {
    unscaled: BigInt,
    scale: i32,
}

/// Text that is not a Java `BigDecimal` literal.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseDecError;

impl fmt::Display for ParseDecError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("not a decimal number")
    }
}

impl std::error::Error for ParseDecError {}

fn pow10(n: u32) -> BigInt {
    num_traits::pow(BigInt::from(10u8), n as usize)
}

/// `n` rescaled by 10^up (up ≥ 0).
fn shift_up(n: &BigInt, up: i64) -> BigInt {
    debug_assert!(up >= 0);
    n * pow10(u32::try_from(up).expect("scale difference fits u32"))
}

/// a / b rounded HALF_UP (ties away from zero); b ≠ 0.
fn div_round_half_up(a: &BigInt, b: &BigInt) -> BigInt {
    let (q, r) = a.abs().div_rem(&b.abs());
    let q = if r.clone() * 2u8 >= b.abs() {
        q + 1u8
    } else {
        q
    };
    if a.is_negative() != b.is_negative() {
        -q
    } else {
        q
    }
}

impl Dec {
    /// `BigDecimal.ZERO` (scale 0).
    pub fn zero() -> Dec {
        Dec {
            unscaled: BigInt::zero(),
            scale: 0,
        }
    }

    /// `BigDecimal.valueOf(long)`: scale 0.
    pub fn from_i64(v: i64) -> Dec {
        Dec {
            unscaled: BigInt::from(v),
            scale: 0,
        }
    }

    /// `new BigDecimal(String)`: `[+-]digits[.digits][(e|E)[+-]digits]`, ASCII digits only, at
    /// least one digit before or after the point. Keeps the scale (`"0.20"` → scale 2,
    /// `"4"` → 0, `"1E+3"` → -3).
    pub fn parse(text: &str) -> Result<Dec, ParseDecError> {
        let (mantissa, exponent) = match text.find(['e', 'E']) {
            Some(i) => (&text[..i], Some(&text[i + 1..])),
            None => (text, None),
        };
        let (negative, digits_part) = match mantissa.as_bytes().first() {
            Some(b'-') => (true, &mantissa[1..]),
            Some(b'+') => (false, &mantissa[1..]),
            _ => (false, mantissa),
        };
        let (int_part, frac_part) = match digits_part.find('.') {
            Some(i) => (&digits_part[..i], &digits_part[i + 1..]),
            None => (digits_part, ""),
        };
        let all_digits = |s: &str| s.bytes().all(|b| b.is_ascii_digit());
        if int_part.len() + frac_part.len() == 0 || !all_digits(int_part) || !all_digits(frac_part)
        {
            return Err(ParseDecError);
        }
        let exp: i64 = match exponent {
            None => 0,
            Some(e) => {
                let body = e.strip_prefix(['+', '-']).unwrap_or(e);
                if body.is_empty() || !all_digits(body) || body.len() > 10 {
                    return Err(ParseDecError);
                }
                e.parse::<i64>().map_err(|_| ParseDecError)?
            }
        };
        let scale = i64::try_from(frac_part.len()).map_err(|_| ParseDecError)? - exp;
        let scale = i32::try_from(scale).map_err(|_| ParseDecError)?;
        let digits = format!("{int_part}{frac_part}");
        let magnitude = BigInt::from_str(&digits).map_err(|_| ParseDecError)?;
        Ok(Dec {
            unscaled: if negative { -magnitude } else { magnitude },
            scale,
        })
    }

    pub fn scale(&self) -> i32 {
        self.scale
    }

    /// `unscaledValue()`: value = unscaled × 10^-scale.
    pub fn unscaled(&self) -> &BigInt {
        &self.unscaled
    }

    /// -1, 0 or 1.
    pub fn signum(&self) -> i32 {
        if self.unscaled.is_zero() {
            0
        } else if self.unscaled.is_negative() {
            -1
        } else {
            1
        }
    }

    /// Number of digits of the unscaled value (`BigDecimal.precision`; 1 for zero).
    pub fn precision(&self) -> u32 {
        if self.unscaled.is_zero() {
            1
        } else {
            u32::try_from(self.unscaled.abs().to_string().len()).expect("digit count fits u32")
        }
    }

    /// `BigDecimal.stripTrailingZeros`: zero becomes `0` at scale 0 (Java 8+).
    pub fn strip_trailing_zeros(&self) -> Dec {
        if self.unscaled.is_zero() {
            return Dec::zero();
        }
        let ten = BigInt::from(10u8);
        let mut unscaled = self.unscaled.clone();
        let mut scale = self.scale;
        loop {
            let (q, r) = unscaled.div_rem(&ten);
            if !r.is_zero() || scale == i32::MIN {
                break;
            }
            unscaled = q;
            scale -= 1;
        }
        Dec { unscaled, scale }
    }

    /// Both unscaled values at the larger scale.
    fn aligned(&self, other: &Dec) -> (BigInt, BigInt, i32) {
        let scale = self.scale.max(other.scale);
        let a = shift_up(&self.unscaled, i64::from(scale) - i64::from(self.scale));
        let b = shift_up(&other.unscaled, i64::from(scale) - i64::from(other.scale));
        (a, b, scale)
    }

    /// `add`: result scale = max of the two scales.
    pub fn add(&self, other: &Dec) -> Dec {
        let (a, b, scale) = self.aligned(other);
        Dec {
            unscaled: a + b,
            scale,
        }
    }

    /// `multiply`: result scale = sum of the two scales.
    pub fn multiply(&self, other: &Dec) -> Dec {
        Dec {
            unscaled: &self.unscaled * &other.unscaled,
            scale: self
                .scale
                .checked_add(other.scale)
                .expect("scale overflow in multiply"),
        }
    }

    /// `BigDecimal.divide(BigDecimal)`: the exact quotient at the smallest scale that is at least
    /// the preferred scale (dividend scale − divisor scale); a zero dividend gives zero at the
    /// preferred scale. `None` where Java throws `ArithmeticException`: a zero divisor or a
    /// quotient without a terminating decimal expansion.
    pub fn div_exact(&self, divisor: &Dec) -> Option<Dec> {
        if divisor.unscaled.is_zero() {
            return None;
        }
        let preferred = i64::from(self.scale) - i64::from(divisor.scale);
        // value = (a / b) × 10^-preferred; reduce a/b and look for the smallest k with
        // (a × 10^k) divisible by b, i.e. b's reduced denominator is 2^x 5^y and k = max(x, y).
        let g = self.unscaled.gcd(&divisor.unscaled);
        let mut num = &self.unscaled / &g;
        let mut den = &divisor.unscaled / &g;
        if den.is_negative() {
            num = -num;
            den = -den;
        }
        let two = BigInt::from(2u8);
        let five = BigInt::from(5u8);
        let (mut twos, mut fives) = (0u32, 0u32);
        let mut rest = den.clone();
        while (&rest % &two).is_zero() {
            rest /= &two;
            twos += 1;
        }
        while (&rest % &five).is_zero() {
            rest /= &five;
            fives += 1;
        }
        if !rest.is_one() {
            return None;
        }
        let k = twos.max(fives);
        let unscaled = num * (pow10(k) / den);
        let scale = i32::try_from(preferred + i64::from(k)).ok()?;
        Some(Dec { unscaled, scale })
    }

    /// `BigDecimal.divide(divisor, scale, RoundingMode.HALF_UP)`. Panics on a zero divisor (Java
    /// throws); callers check first.
    pub fn div_half_up(&self, divisor: &Dec, scale: i32) -> Dec {
        assert!(!divisor.unscaled.is_zero(), "division by zero");
        // result unscaled = a × 10^(scale - sa + sb) / b
        let e = i64::from(scale) - i64::from(self.scale) + i64::from(divisor.scale);
        let (num, den) = if e >= 0 {
            (shift_up(&self.unscaled, e), divisor.unscaled.clone())
        } else {
            (self.unscaled.clone(), shift_up(&divisor.unscaled, -e))
        };
        Dec {
            unscaled: div_round_half_up(&num, &den),
            scale,
        }
    }

    /// `setScale(scale, RoundingMode.HALF_UP)`.
    pub fn set_scale_half_up(&self, scale: i32) -> Dec {
        let up = i64::from(scale) - i64::from(self.scale);
        if up >= 0 {
            Dec {
                unscaled: shift_up(&self.unscaled, up),
                scale,
            }
        } else {
            Dec {
                unscaled: div_round_half_up(&self.unscaled, &shift_up(&BigInt::one(), -up)),
                scale,
            }
        }
    }

    /// `toPlainString()`: never exponent notation, trailing zeros kept (`0.00`, `-0.5`, and a
    /// negative scale appends zeros: `1E+3` → `1000`).
    pub fn to_plain_string(&self) -> String {
        let digits = self.unscaled.abs().to_string();
        let sign = if self.unscaled.is_negative() { "-" } else { "" };
        if self.scale == 0 {
            return format!("{sign}{digits}");
        }
        if self.scale < 0 {
            if self.unscaled.is_zero() {
                return "0".to_string();
            }
            let zeros = "0".repeat(self.scale.unsigned_abs() as usize);
            return format!("{sign}{digits}{zeros}");
        }
        let scale = self.scale as usize;
        if digits.len() > scale {
            let (int_part, frac_part) = digits.split_at(digits.len() - scale);
            format!("{sign}{int_part}.{frac_part}")
        } else {
            let pad = "0".repeat(scale - digits.len());
            format!("{sign}0.{pad}{digits}")
        }
    }
}

impl From<i64> for Dec {
    fn from(v: i64) -> Dec {
        Dec::from_i64(v)
    }
}

impl FromStr for Dec {
    type Err = ParseDecError;
    fn from_str(s: &str) -> Result<Dec, ParseDecError> {
        Dec::parse(s)
    }
}

impl PartialEq for Dec {
    fn eq(&self, other: &Dec) -> bool {
        self.cmp(other) == Ordering::Equal
    }
}

impl Eq for Dec {}

impl PartialOrd for Dec {
    fn partial_cmp(&self, other: &Dec) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Numeric order (`compareTo`), ignoring scale.
impl Ord for Dec {
    fn cmp(&self, other: &Dec) -> Ordering {
        let (a, b, _) = self.aligned(other);
        a.cmp(&b)
    }
}

/// Same text as [`Dec::to_plain_string`].
impl fmt::Display for Dec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.to_plain_string())
    }
}

impl fmt::Debug for Dec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Dec({})", self.to_plain_string())
    }
}

/// Only from a JSON string (`"0.20"`): a JSON number would go through `f64` and lose the scale.
impl<'de> Deserialize<'de> for Dec {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Dec, D::Error> {
        struct DecVisitor;
        impl Visitor<'_> for DecVisitor {
            type Value = Dec;
            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a decimal number as a string")
            }
            fn visit_str<E: de::Error>(self, v: &str) -> Result<Dec, E> {
                Dec::parse(v).map_err(|_| E::custom("not a decimal number"))
            }
        }
        d.deserialize_str(DecVisitor)
    }
}

/// `a.divide(b, scale, HALF_UP)` (fee share at scale 10, ratio at scale 2).
pub fn div_half_up(a: &Dec, b: &Dec, scale: u32) -> Dec {
    a.div_half_up(b, i32::try_from(scale).expect("scale fits i32"))
}

/// Money in responses: `setScale(4, HALF_UP).toPlainString()` (`12.3400`).
pub fn money4(v: &Dec) -> String {
    v.set_scale_half_up(4).to_plain_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> Dec {
        Dec::parse(s).unwrap_or_else(|_| panic!("parse {s}"))
    }

    fn plain(s: &str) -> String {
        d(s).to_plain_string()
    }

    #[test]
    fn parse_keeps_the_scale() {
        for (text, out, scale) in [
            ("0.20", "0.20", 2),
            ("4", "4", 0),
            ("200.00", "200.00", 2),
            ("-0.5", "-0.5", 1),
            ("+7", "7", 0),
            (".5", "0.5", 1),
            ("5.", "5", 0),
            ("0.000", "0.000", 3),
            ("1E+3", "1000", -3),
            ("1e3", "1000", -3),
            ("1.5e-3", "0.0015", 4),
            ("12.5E1", "125", 0),
            ("-0", "0", 0),
        ] {
            let v = d(text);
            assert_eq!(v.to_plain_string(), out, "{text}");
            assert_eq!(v.scale(), scale, "{text}");
        }
        for bad in [
            "",
            "-",
            "+",
            ".",
            "abc",
            "1.2.3",
            "1e",
            "1e+",
            "1 ",
            " 1",
            "١",
            "1,5",
            "--1",
            "0x10",
            "1e99999999999",
        ] {
            assert!(Dec::parse(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn add_and_multiply_follow_java_scales() {
        assert_eq!(d("1.5").add(&d("2.25")).to_plain_string(), "3.75");
        assert_eq!(d("0.0").add(&d("0")).to_plain_string(), "0.0");
        assert_eq!(d("1E+3").add(&d("1")).to_plain_string(), "1001");
        assert_eq!(d("0.20").multiply(&d("3")).to_plain_string(), "0.60");
        assert_eq!(d("2.0").multiply(&d("1.50")).to_plain_string(), "3.000");
        assert_eq!(d("-1.5").multiply(&d("2")).to_plain_string(), "-3.0");
    }

    #[test]
    fn exact_divide_uses_the_preferred_scale() {
        let q = |a: &str, b: &str| {
            d(a).div_exact(&d(b))
                .map(|v| (v.to_plain_string(), v.scale()))
        };
        assert_eq!(q("1", "8"), Some(("0.125".into(), 3)));
        assert_eq!(q("1.00", "4"), Some(("0.25".into(), 2)));
        assert_eq!(q("1.000", "4"), Some(("0.250".into(), 3)));
        assert_eq!(q("6", "4"), Some(("1.5".into(), 1)));
        assert_eq!(q("-3", "2"), Some(("-1.5".into(), 1)));
        assert_eq!(q("3", "-2"), Some(("-1.5".into(), 1)));
        assert_eq!(q("100", "0.1"), Some(("1000".into(), -1)));
        assert_eq!(q("0.000", "7"), Some(("0.000".into(), 3)));
        assert_eq!(q("0", "1000000"), Some(("0".into(), 0)));
        assert_eq!(q("4800000", "1000000"), Some(("4.8".into(), 1)));
        assert_eq!(q("6000000.00", "1000000"), Some(("6.00".into(), 2)));
        assert_eq!(q("1", "3"), None);
        assert_eq!(q("1", "0"), None);
        assert_eq!(q("0", "0.00"), None);
    }

    /// `UsageCostCalculator.cost` rebuilt from the primitives, against non-null `cost.json` cases.
    fn cost(prices: [&str; 5], tokens: [i64; 5], fast: Option<&str>) -> String {
        let million = Dec::from_i64(1_000_000);
        let sum = prices
            .iter()
            .zip(tokens)
            .map(|(p, t)| {
                d(p).multiply(&Dec::from_i64(t))
                    .div_exact(&million)
                    .unwrap()
            })
            .reduce(|a, b| a.add(&b))
            .unwrap();
        match fast {
            Some(m) => sum.multiply(&d(m)).to_plain_string(),
            None => sum.to_plain_string(),
        }
    }

    const BASIC: [i64; 5] = [1_200_000, 340_000, 50_000, 7_000, 9_000_000];
    const OPUS_5_5: [&str; 5] = ["4", "20", "5", "8", "0.2"];
    const OPUS_LC_BASE: [&str; 5] = ["5.00", "25.00", "6.25", "10.00", "0.50"];
    const OPUS_LC_OVER: [&str; 5] = ["10.00", "37.50", "12.50", "20.00", "1.00"];

    #[test]
    fn cost_cases_from_the_contract() {
        // cost/real/opus-5-5-basic, haiku-basic, zero-tokens, one-token-each-column,
        // tokens-beyond-32-bits, fast-with-multiplier
        assert_eq!(cost(OPUS_5_5, BASIC, None), "13.706");
        assert_eq!(cost(["1", "5", "1.25", "2", "0.1"], BASIC, None), "3.8765");
        assert_eq!(cost(OPUS_5_5, [0; 5], None), "0.0");
        assert_eq!(
            cost(["2", "10", "2.5", "4", "0.2"], [1; 5], None),
            "0.0000187"
        );
        assert_eq!(
            cost(
                ["5", "25", "6.25", "10", "0.5"],
                [
                    5_000_000_000,
                    3_000_000_000,
                    4_294_967_296,
                    1,
                    20_000_000_000
                ],
                None
            ),
            "136843.54561"
        );
        assert_eq!(cost(OPUS_5_5, BASIC, Some("2")), "27.412");
        // cost/synthetic/*: input scale and multiplier scale reach the output
        assert_eq!(cost(OPUS_LC_OVER, BASIC, None), "34.515");
        assert_eq!(cost(OPUS_LC_OVER, BASIC, Some("2.0")), "69.0300");
        assert_eq!(cost(OPUS_LC_BASE, BASIC, Some("2.0")), "38.76500");
        assert_eq!(
            cost(["1", "5", "1.25", "2", "0.05"], BASIC, Some("1.50")),
            "5.139750"
        );
        assert_eq!(cost(OPUS_LC_BASE, [1, 0, 0, 0, 1], None), "0.0000055");
        assert_eq!(cost(OPUS_LC_BASE, [0; 5], None), "0.00");
        assert_eq!(
            cost(
                OPUS_LC_OVER,
                [
                    5_000_000_000,
                    4_000_000_000,
                    3_000_000_000,
                    2_000_000_000,
                    90_000_000_000
                ],
                Some("2.0")
            ),
            "735000.000"
        );
        assert_eq!(
            cost(["2.5", "12.5", "3.125", "5", "0.25"], BASIC, Some("3")),
            "29.07375"
        );
        // Long.MAX tokens (sanitize keeps them): no overflow
        assert_eq!(
            cost(["0.1", "0", "0", "0", "0"], [i64::MAX, 0, 0, 0, 0], None),
            "922337203685.4775807"
        );
    }

    const DAY_NANOS: i64 = 86_400_000_000_000;

    /// One day's part of `SubscriptionFeeShare.between`.
    fn day_share(fee: &str, days_in_month: i64, overlap_nanos: i64) -> Dec {
        let daily = div_half_up(&d(fee), &Dec::from_i64(days_in_month), 10);
        div_half_up(
            &daily.multiply(&Dec::from_i64(overlap_nanos)),
            &Dec::from_i64(DAY_NANOS),
            10,
        )
    }

    #[test]
    fn div_half_up_matches_java_examples() {
        // fee-share.json cases
        assert_eq!(
            day_share("7", 30, DAY_NANOS).to_plain_string(),
            "0.2333333333"
        );
        assert_eq!(
            day_share("199.995", 30, DAY_NANOS).to_plain_string(),
            "6.6665000000"
        );
        assert_eq!(day_share("200.00", 30, 1).to_plain_string(), "0.0000000000");
        // 09:30:15.123456789 .. 17:45:00.000000001 on one November day
        let overlap = 29_684_876_543_212;
        assert_eq!(
            day_share("200.00", 30, overlap).to_plain_string(),
            "2.2904997333"
        );
        // whole months: the per-day rounding artefacts Java keeps
        let month = |fee: &str, days: i64| {
            (0..days)
                .map(|_| day_share(fee, days, DAY_NANOS))
                .fold(Dec::zero(), |a, b| a.add(&b))
                .to_plain_string()
        };
        assert_eq!(month("200.00", 30), "200.0000000010");
        assert_eq!(month("200.00", 31), "199.9999999992");
        assert_eq!(month("200.00", 29), "199.9999999989");
        assert_eq!(month("0.00", 30), "0.0000000000");

        // ratio = cost.divide(share, 2, HALF_UP)
        let r = |a: &str, b: &str| div_half_up(&d(a), &d(b), 2).to_plain_string();
        assert_eq!(r("19.68", "200.0000000010"), "0.10");
        assert_eq!(r("1", "3"), "0.33");
        assert_eq!(r("2", "3"), "0.67");
        assert_eq!(r("-1", "8"), "-0.13");
        assert_eq!(r("1", "-8"), "-0.13");
        assert_eq!(r("0.125", "1"), "0.13");
        assert_eq!(r("0.124999", "1"), "0.12");
        assert_eq!(r("1", "0.5"), "2.00");
        assert_eq!(r("1E+3", "3"), "333.33");
        // a target scale below the dividend's
        assert_eq!(
            div_half_up(&d("1234.5678"), &d("1"), 0).to_plain_string(),
            "1235"
        );
        assert_eq!(
            div_half_up(&d("1234.5"), &d("0.01"), 0).to_plain_string(),
            "123450"
        );
    }

    #[test]
    #[should_panic(expected = "division by zero")]
    fn div_half_up_by_zero_panics() {
        let _ = div_half_up(&d("1"), &d("0.0"), 2);
    }

    #[test]
    fn money4_rounds_half_up_and_keeps_trailing_zeros() {
        for (v, out) in [
            ("19.68", "19.6800"),
            ("13.706", "13.7060"),
            ("5.139750", "5.1398"),
            ("2.22225", "2.2223"),
            ("2.22224999", "2.2222"),
            ("0.00005", "0.0001"),
            ("0.00004999", "0.0000"),
            ("-0.00005", "-0.0001"),
            ("-2.22225", "-2.2223"),
            ("0", "0.0000"),
            ("0.0", "0.0000"),
            ("1E+3", "1000.0000"),
            ("735000.000", "735000.0000"),
            ("200.0000000010", "200.0000"),
            ("199.9999999992", "200.0000"),
        ] {
            assert_eq!(money4(&d(v)), out, "{v}");
        }
        assert_eq!(
            d("1.23456").set_scale_half_up(6).to_plain_string(),
            "1.234560"
        );
    }

    #[test]
    fn plain_string_never_uses_exponents() {
        assert_eq!(plain("0.0000187"), "0.0000187");
        assert_eq!(plain("-0.001"), "-0.001");
        assert_eq!(plain("0E+2"), "0");
        assert_eq!(plain("0E-2"), "0.00");
        assert_eq!(plain("-12E+2"), "-1200");
        assert_eq!(format!("{}", d("1.50")), "1.50");
        assert_eq!(format!("{:?}", d("1.50")), "Dec(1.50)");
    }

    #[test]
    fn comparison_is_numeric_and_signum_works() {
        assert_eq!(d("2.0"), d("2"));
        assert!(d("0.10") < d("0.2"));
        assert!(d("-1") < d("0"));
        assert!(d("1E+3") > d("999.99"));
        assert_eq!(d("0.00").signum(), 0);
        assert_eq!(d("-0.01").signum(), -1);
        assert_eq!(d("3").signum(), 1);
    }

    #[test]
    fn strip_and_precision_like_java() {
        let s = d("200.00").strip_trailing_zeros();
        assert_eq!(
            (s.to_plain_string(), s.scale(), s.precision()),
            ("200".into(), -2, 1)
        );
        let z = d("0.000").strip_trailing_zeros();
        assert_eq!(
            (z.to_plain_string(), z.scale(), z.precision()),
            ("0".into(), 0, 1)
        );
        assert_eq!(d("123.45").precision(), 5);
        assert_eq!(d("-0.012").precision(), 2);
    }

    #[test]
    fn deserializes_from_strings_only() {
        let v: Dec = serde_json::from_str("\"0.20\"").unwrap();
        assert_eq!(v.to_plain_string(), "0.20");
        assert!(serde_json::from_str::<Dec>("0.2").is_err());
        assert!(serde_json::from_str::<Dec>("\"x\"").is_err());
    }
}
