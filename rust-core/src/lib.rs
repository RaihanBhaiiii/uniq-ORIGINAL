//! Uniq browser core (Rust).
//!
//! The sync merge engine lives here so the Kotlin layer only owns the UI and the
//! platform glue. Everything in this crate is plain JSON-in/JSON-out and can be tested
//! on the host with `cargo test`; the `Java_...` entry points at the bottom are the only
//! Android-specific code.
//!
//! Merge rules (kept identical to the 1.5 Kotlin behaviour this replaced):
//! * History is keyed by a stable id derived from the URL. A remote visit replaces the
//!   local row only when it is newer, the visit count is the larger of the two, visits at
//!   or before the last "clear history" timestamp are dropped, and the result is capped
//!   at `limit` newest rows.
//! * Bookmarks are keyed by their sync id. A remote entry wins only when its
//!   `updatedAt` is newer, so tombstones (`deleted: true`) propagate like any other edit.

use jni::objects::{JClass, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;
use serde_json::{json, Value};
use sha1::{Digest, Sha1};
use std::collections::HashMap;

/// Rows kept by the sync history collection.
pub const HISTORY_LIMIT: usize = 1000;

fn text<'a>(item: &'a Value, key: &str) -> &'a str {
    item.get(key).and_then(Value::as_str).unwrap_or("")
}

fn number(item: &Value, key: &str) -> i64 {
    item.get(key).and_then(Value::as_i64).unwrap_or(0)
}

fn flag(item: &Value, key: &str) -> bool {
    item.get(key).and_then(Value::as_bool).unwrap_or(false)
}

/// Sync identity for a history URL: prefix plus the first 8 bytes of SHA-1 as hex.
pub fn stable_id(prefix: &str, value: &str) -> String {
    let mut hasher = Sha1::new();
    hasher.update(value.as_bytes());
    let digest = hasher.finalize();
    let hex: String = digest[..8]
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    format!("{prefix}_{hex}")
}

/// `String.hashCode()` exactly as the JVM computes it, for the legacy id fallback.
fn java_hash_code(value: &str) -> i32 {
    let mut hash: i32 = 0;
    for unit in value.encode_utf16() {
        hash = hash.wrapping_mul(31).wrapping_add(unit as i32);
    }
    hash
}

/// The 1.5 fallback id for a bookmark saved without a sync id.
pub fn legacy_bookmark_id(url: &str) -> String {
    let hash = java_hash_code(url);
    if hash < 0 {
        format!("bm_-{:x}", -(hash as i64))
    } else {
        format!("bm_{hash:x}")
    }
}

fn parse_array(raw: &str) -> Result<Vec<Value>, String> {
    if raw.trim().is_empty() {
        return Ok(Vec::new());
    }
    match serde_json::from_str::<Value>(raw) {
        Ok(Value::Array(items)) => Ok(items),
        Ok(_) => Err("expected a JSON array".to_string()),
        Err(error) => Err(error.to_string()),
    }
}

fn to_json(values: &[Value]) -> Result<String, String> {
    serde_json::to_string(values).map_err(|error| error.to_string())
}

/// Merges the local and remote history collections.
///
/// `local_json` rows: `{id?, url, title, time, visits}`.
/// `remote_json` rows: `{id?, url, title, visitedAt, visitCount}`.
/// Visits with `visitedAt <= cleared_at` are ignored. Result rows:
/// `{title, url, time, visits}`, newest first, at most `limit` rows.
pub fn merge_history(
    local_json: &str,
    remote_json: &str,
    cleared_at: i64,
    limit: usize,
) -> Result<String, String> {
    let local = parse_array(local_json)?;
    let remote = parse_array(remote_json)?;
    let mut order: Vec<String> = Vec::new();
    let mut by_id: HashMap<String, Value> = HashMap::new();

    for item in &local {
        let url = text(item, "url");
        if url.is_empty() {
            continue;
        }
        let mut id = text(item, "id").to_string();
        if id.is_empty() {
            id = stable_id("h", url);
        }
        let visits = number(item, "visits")
            .max(number(item, "visitCount"))
            .max(1);
        if !by_id.contains_key(&id) {
            order.push(id.clone());
        }
        by_id.insert(
            id,
            json!({
                "title": text(item, "title"),
                "url": url,
                "time": number(item, "time"),
                "visits": visits,
            }),
        );
    }

    for item in &remote {
        let url = text(item, "url");
        if url.is_empty() {
            continue;
        }
        let visited_at = number(item, "visitedAt");
        if visited_at <= cleared_at {
            continue;
        }
        let mut id = text(item, "id").to_string();
        if id.is_empty() {
            id = stable_id("h", url);
        }
        let existing = by_id.get(&id).cloned();
        let should_replace = match &existing {
            None => true,
            Some(row) => visited_at > number(row, "time"),
        };
        if !should_replace {
            continue;
        }
        let visits = existing
            .as_ref()
            .map(|row| number(row, "visits"))
            .unwrap_or(1)
            .max(number(item, "visitCount").max(1));
        if existing.is_none() {
            order.push(id.clone());
        }
        by_id.insert(
            id,
            json!({
                "title": text(item, "title"),
                "url": url,
                "time": visited_at,
                "visits": visits,
            }),
        );
    }

    let mut entries: Vec<Value> = order
        .into_iter()
        .filter_map(|id| by_id.remove(&id))
        .collect();
    entries.sort_by(|a, b| number(b, "time").cmp(&number(a, "time")));
    entries.truncate(limit);
    to_json(&entries)
}

/// Merges the local and remote bookmark collections.
///
/// Rows: `{id?, title, url, time, updatedAt?, deleted?, parentId?, isFolder?}`.
/// A remote row replaces the local one only when its `updatedAt` is newer. Result rows
/// keep the sync id, title, URL, time, updatedAt, tombstone flag, parent and folder flag.
pub fn merge_bookmarks(local_json: &str, remote_json: &str) -> Result<String, String> {
    let local = parse_array(local_json)?;
    let remote = parse_array(remote_json)?;
    let mut order: Vec<String> = Vec::new();
    let mut by_id: HashMap<String, Value> = HashMap::new();

    for item in &local {
        let url = text(item, "url");
        let mut id = text(item, "id").to_string();
        if id.is_empty() {
            if url.is_empty() {
                continue;
            }
            id = legacy_bookmark_id(url);
        }
        if !by_id.contains_key(&id) {
            order.push(id.clone());
        }
        by_id.insert(id.clone(), row(item, &id, url));
    }

    for item in &remote {
        let url = text(item, "url");
        if url.is_empty() {
            continue;
        }
        let mut id = text(item, "id").to_string();
        if id.is_empty() {
            id = legacy_bookmark_id(url);
        }
        let existing = by_id.get(&id).cloned();
        let should_replace = match &existing {
            None => true,
            Some(row) => number(item, "updatedAt") > number(row, "updatedAt"),
        };
        if !should_replace {
            continue;
        }
        if existing.is_none() {
            order.push(id.clone());
        }
        by_id.insert(id.clone(), row(item, &id, url));
    }

    let entries: Vec<Value> = order
        .into_iter()
        .filter_map(|id| by_id.remove(&id))
        .collect();
    to_json(&entries)
}

fn row(item: &Value, id: &str, url: &str) -> Value {
    let time = number(item, "time");
    let updated_at = number(item, "updatedAt");
    json!({
        "id": if id.is_empty() { legacy_bookmark_id(url) } else { id.to_string() },
        "title": text(item, "title"),
        "url": url,
        "time": time,
        "updatedAt": if updated_at > 0 { updated_at } else { time },
        "deleted": flag(item, "deleted"),
        "parentId": text(item, "parentId"),
        "isFolder": flag(item, "isFolder"),
    })
}

fn jstring_to_string(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value)
        .map(|text| text.to_string_lossy().into_owned())
        .unwrap_or_default()
}

fn into_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value)
        .map(|text| text.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_core_RustCore_nativeMergeHistory(
    mut env: JNIEnv,
    _class: JClass,
    local: JString,
    remote: JString,
    cleared_at: jlong,
    limit: jint,
) -> jstring {
    let local = jstring_to_string(&mut env, &local);
    let remote = jstring_to_string(&mut env, &remote);
    let result = merge_history(&local, &remote, cleared_at, limit.max(0) as usize)
        .unwrap_or_default();
    into_jstring(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_core_RustCore_nativeMergeBookmarks(
    mut env: JNIEnv,
    _class: JClass,
    local: JString,
    remote: JString,
) -> jstring {
    let local = jstring_to_string(&mut env, &local);
    let remote = jstring_to_string(&mut env, &remote);
    let result = merge_bookmarks(&local, &remote).unwrap_or_default();
    into_jstring(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_core_RustCore_nativeVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    into_jstring(&mut env, env!("CARGO_PKG_VERSION").to_string())
}
