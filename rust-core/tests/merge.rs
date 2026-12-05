use uniqcore::{
    legacy_bookmark_id, merge_bookmarks, merge_history, stable_id, HISTORY_LIMIT,
};

fn history_row(value: serde_json::Value) -> serde_json::Value {
    value
}

#[test]
fn stable_id_matches_kotlin_sha1_prefix() {
    // SHA-1("abc") = a9993e364706816aba3e25717850c26c9cd0d89d
    assert_eq!(stable_id("h", "abc"), "h_a9993e364706816a");
}

#[test]
fn legacy_bookmark_id_matches_java_hash() {
    // "abc".hashCode() == 96354, "hello".hashCode() == 99162322
    assert_eq!(legacy_bookmark_id("abc"), "bm_17862");
    assert_eq!(legacy_bookmark_id("hello"), "bm_5e918d2");
}

#[test]
fn new_remote_visit_replaces_older_local_visit() {
    let local = r#"[{"url":"https://a.test","title":"Old","time":100,"visits":1}]"#;
    let remote =
        r#"[{"url":"https://a.test","title":"New","time":500,"visitedAt":500,"visitCount":3}]"#;
    let merged = merge_history(local, remote, 0, HISTORY_LIMIT).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 1);
    assert_eq!(rows[0]["title"], "New");
    assert_eq!(rows[0]["time"], 500);
    assert_eq!(rows[0]["visits"], 3);
}

#[test]
fn older_remote_visit_does_not_override_newer_local_visit() {
    let local = r#"[{"url":"https://a.test","title":"Local","time":900,"visits":4}]"#;
    let remote =
        r#"[{"url":"https://a.test","title":"Remote","visitedAt":100,"visitCount":1}]"#;
    let merged = merge_history(local, remote, 0, HISTORY_LIMIT).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows[0]["title"], "Local");
    assert_eq!(rows[0]["visits"], 4);
}

#[test]
fn history_cleared_before_pull_is_not_merged_back() {
    let local = "[]";
    let remote = r#"[
        {"url":"https://old.test","visitedAt":1000},
        {"url":"https://new.test","visitedAt":5000}
    ]"#;
    let merged = merge_history(local, remote, 2000, HISTORY_LIMIT).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 1);
    assert_eq!(rows[0]["url"], "https://new.test");
}

#[test]
fn history_is_newest_first_and_capped() {
    let local = r#"[
        {"url":"https://a.test","time":100},
        {"url":"https://b.test","time":300},
        {"url":"https://c.test","time":200}
    ]"#;
    let merged = merge_history(local, "[]", 0, 2).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 2);
    assert_eq!(rows[0]["url"], "https://b.test");
    assert_eq!(rows[1]["url"], "https://c.test");
}

#[test]
fn malformed_input_is_an_error_not_a_panic() {
    assert!(merge_history("not json", "[]", 0, HISTORY_LIMIT).is_err());
}

#[test]
fn newer_bookmark_tombstone_wins() {
    let local = r#"[{"id":"bm_1","url":"https://a.test","title":"Keep","time":100,"updatedAt":100,"deleted":false}]"#;
    let remote = r#"[{"id":"bm_1","url":"https://a.test","title":"Keep","time":100,"updatedAt":200,"deleted":true}]"#;
    let merged = merge_bookmarks(local, remote).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 1);
    assert_eq!(rows[0]["deleted"], true);
    assert_eq!(rows[0]["updatedAt"], 200);
}

#[test]
fn older_remote_bookmark_does_not_override_local_edit() {
    let local = r#"[{"id":"bm_1","url":"https://a.test","title":"Local","time":100,"updatedAt":300}]"#;
    let remote = r#"[{"id":"bm_1","url":"https://a.test","title":"Remote","time":100,"updatedAt":200}]"#;
    let merged = merge_bookmarks(local, remote).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows[0]["title"], "Local");
}

#[test]
fn bookmarks_from_both_sides_are_kept_and_blank_urls_skipped() {
    let local = r#"[{"id":"bm_1","url":"https://a.test","time":1,"updatedAt":1}]"#;
    let remote = r#"[
        {"id":"bm_2","url":"https://b.test","time":2,"updatedAt":2},
        {"id":"bm_3","url":"","time":2,"updatedAt":2}
    ]"#;
    let merged = merge_bookmarks(local, remote).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 2);
    assert_eq!(rows[0]["url"], "https://a.test");
    assert_eq!(rows[1]["url"], "https://b.test");
}

#[test]
fn local_history_without_id_gets_the_stable_id() {
    let local = r#"[{"url":"abc","time":1}]"#;
    let remote = r#"[{"id":"h_a9993e364706816a","url":"abc","visitedAt":5}]"#;
    let merged = merge_history(local, remote, 0, HISTORY_LIMIT).unwrap();
    let rows: serde_json::Value = serde_json::from_str(&merged).unwrap();
    assert_eq!(rows.as_array().unwrap().len(), 1);
    assert_eq!(rows[0]["time"], 5);
}

#[test]
fn helper_compiles_with_a_plain_value() {
    // Keeps the serde_json Value import used in this test file obvious.
    let _ = history_row(serde_json::json!({}));
}
