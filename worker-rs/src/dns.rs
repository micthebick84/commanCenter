//! Cloudflare DNS registrar: one CNAME per deployment, `{host} -> {tunnel}.cfargotunnel.com`,
//! proxied. Counterpart of Java `CloudflareDnsRegistrar` (`upsert`, `delete`, `findId`,
//! `listOwned`).
//!
//! The token only ever goes into the `Authorization` header: it is never logged and never part
//! of an error message. Error texts match the Java registrar.

use std::time::Duration;

use serde::Serialize;
use serde_json::Value;
use ureq::tls::{RootCerts, TlsConfig, TlsProvider};

use crate::config::DnsConfig;
use crate::log;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
const MAX_BODY_BYTES: u64 = 4 * 1024 * 1024;
/// Most pages of 100 records read by [`Cloudflare::list_owned`].
const MAX_LIST_PAGES: i64 = 100;

pub struct Cloudflare {
    agent: ureq::Agent,
    api_base: String,
    token: String,
    zone_id: String,
    target: String,
    owner_tag: String,
}

/// Field order is the wire order (it matches the Java registrar's body).
#[derive(Serialize)]
struct RecordBody<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    name: &'a str,
    content: &'a str,
    proxied: bool,
    ttl: u32,
    comment: &'a str,
}

impl Cloudflare {
    pub fn new(cfg: &DnsConfig) -> Cloudflare {
        // Redirects are never followed (the bearer token must not travel to another host); a 3xx
        // comes back as a response and fails like any non-2xx. Certificates are checked against
        // the OS store (SChannel on Windows); `http://` bases (tests) use no TLS at all. Env proxy variables
        // (`HTTPS_PROXY` …) are ignored, like the readiness probe and Java's HttpClient.
        let config = ureq::Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .proxy(None)
            .timeout_connect(Some(CONNECT_TIMEOUT))
            .timeout_global(Some(REQUEST_TIMEOUT))
            .tls_config(
                TlsConfig::builder()
                    .provider(TlsProvider::NativeTls)
                    .root_certs(RootCerts::PlatformVerifier)
                    .build(),
            )
            .build();
        Cloudflare {
            agent: config.into(),
            api_base: cfg.api_base.trim_end_matches('/').to_string(),
            token: cfg.token.clone(),
            zone_id: cfg.zone_id.clone(),
            target: format!("{}.cfargotunnel.com", cfg.tunnel_id),
            owner_tag: format!("netis-maker:{}", cfg.owner_id),
        }
    }

    /// Creates the record, or overwrites it when `host` already has one.
    pub fn upsert(&self, host: &str) -> Result<(), String> {
        let body = serde_json::to_string(&RecordBody {
            kind: "CNAME",
            name: host,
            content: &self.target,
            proxied: true,
            ttl: 1,
            comment: &self.owner_tag,
        })
        .map_err(|e| format!("Cloudflare API 요청 본문 만들기 실패: {e}"))?;
        match self.find_id(host)? {
            Some(id) => self.call("PUT", &format!("{}/{id}", self.records()), Some(&body)),
            None => self.call("POST", &self.records(), Some(&body)),
        }?;
        log::info(&format!("공개 주소 DNS upsert: {host} → {}", self.target));
        Ok(())
    }

    /// Deletes the record of `host`; nothing to do when there is none.
    pub fn delete(&self, host: &str) -> Result<(), String> {
        let Some(id) = self.find_id(host)? else {
            return Ok(());
        };
        self.call("DELETE", &format!("{}/{id}", self.records()), None)?;
        log::info(&format!("공개 주소 DNS 삭제: {host}"));
        Ok(())
    }

    /// Names of the records carrying this worker's comment, for the stale-record sweep.
    pub fn list_owned(&self) -> Result<Vec<String>, String> {
        let mut names: Vec<String> = Vec::new();
        let mut page = 1;
        loop {
            let url = format!(
                "{}?type=CNAME&per_page=100&page={page}&comment.exact={}",
                self.records(),
                encode(&self.owner_tag)
            );
            let json = self.call("GET", &url, None)?;
            let records = json["result"]
                .as_array()
                .ok_or("Cloudflare API GET 실패: 응답에 result 목록이 없음")?;
            // The server may ignore or misread comment.exact: match the comment again so a
            // record that is not ours is never taken for one.
            for r in records {
                let name = as_text(&r["name"]);
                if as_text(&r["comment"]) == self.owner_tag && !names.contains(&name) {
                    names.push(name);
                }
            }
            let total = json["result_info"]["total_pages"].as_i64().unwrap_or(1);
            page += 1;
            if page > total.min(MAX_LIST_PAGES) {
                return Ok(names);
            }
        }
    }

    fn find_id(&self, host: &str) -> Result<Option<String>, String> {
        let url = format!("{}?type=CNAME&name.exact={}", self.records(), encode(host));
        let json = self.call("GET", &url, None)?;
        // The server may ignore or misread name.exact: match the name again here so a record of
        // another stack in the same zone is never overwritten or deleted.
        let want = host.to_lowercase();
        let found = json["result"].as_array().and_then(|records| {
            records
                .iter()
                .find(|r| as_text(&r["name"]).to_lowercase() == want)
        });
        Ok(found.map(|r| as_text(&r["id"])))
    }

    fn records(&self) -> String {
        format!("{}/zones/{}/dns_records", self.api_base, self.zone_id)
    }

    fn call(&self, method: &str, url: &str, body: Option<&str>) -> Result<Value, String> {
        let auth = format!("Bearer {}", self.token);
        let sent = match (method, body) {
            ("GET", _) => self.agent.get(url).header("Authorization", &auth).call(),
            ("DELETE", _) => self.agent.delete(url).header("Authorization", &auth).call(),
            ("PUT", Some(b)) => self
                .agent
                .put(url)
                .header("Authorization", &auth)
                .header("Content-Type", "application/json")
                .send(b),
            (_, Some(b)) => self
                .agent
                .post(url)
                .header("Authorization", &auth)
                .header("Content-Type", "application/json")
                .send(b),
            (_, None) => return Err(format!("Cloudflare API {method} 실패: 본문 없음")),
        };
        let mut resp = sent.map_err(|e| format!("Cloudflare API {method} 실패: {e}"))?;
        let status = resp.status().as_u16();
        let text = resp
            .body_mut()
            .with_config()
            .limit(MAX_BODY_BYTES)
            .read_to_string()
            .unwrap_or_default();
        let json: Value = if text.trim().is_empty() {
            Value::Object(Default::default())
        } else {
            serde_json::from_str(&text).unwrap_or_else(|_| Value::Object(Default::default()))
        };
        if !(200..300).contains(&status) || json["success"].as_bool() != Some(true) {
            return Err(format!(
                "Cloudflare API {method} 실패 (HTTP {status}): {}",
                error_text(&json)
            ));
        }
        Ok(json)
    }
}

/// The `code message` pairs of the response's `errors[]` only; never the request.
fn error_text(json: &Value) -> String {
    let parts: Vec<String> = json["errors"]
        .as_array()
        .map(|errors| {
            errors
                .iter()
                .map(|e| format!("{} {}", as_text(&e["code"]), as_text(&e["message"])))
                .collect()
        })
        .unwrap_or_default();
    if parts.is_empty() {
        "(오류 메시지 없음)".to_string()
    } else {
        parts.join("; ")
    }
}

/// Jackson `asText()`: strings as is, numbers and booleans printed, everything else empty.
fn as_text(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Number(n) => n.to_string(),
        Value::Bool(b) => b.to_string(),
        _ => String::new(),
    }
}

/// Java `URLEncoder.encode(s, UTF_8)`: `a-z A-Z 0-9 . - * _` stay, a space is `+`, the rest `%XX`.
fn encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'.' | b'-' | b'*' | b'_' => {
                out.push(b as char)
            }
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}
