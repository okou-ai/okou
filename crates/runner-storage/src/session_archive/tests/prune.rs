use std::time::{Duration, UNIX_EPOCH};

use guest_contracts::session_files::canonical_session_relative_path;
use proptest::prelude::*;
use serde_json::Value;

use super::*;

fn pack(
    session: &SessionSource,
    bytes: &[u8],
    limit: usize,
) -> Result<Vec<u8>, SessionArchiveError> {
    let source = tempfile::tempdir().unwrap();
    let scratch = tempfile::tempdir().unwrap();
    let relative = canonical_session_relative_path(session)
        .unwrap()
        .unwrap_or_else(|| {
            let ext = if bytes.starts_with(b"\x28\xb5\x2f\xfd") {
                "jsonl.zst"
            } else {
                "jsonl"
            };
            format!(".codex/sessions/2026/12/18/rollout-2026-12-18T10-00-00-{CODEX_PLAIN_ID}.{ext}")
                .into()
        });
    let path = source.path().join(&relative);
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(&path, bytes).unwrap();
    let stamp = UNIX_EPOCH + Duration::from_secs(1_700_000_000);
    File::open(&path).unwrap().set_modified(stamp).unwrap();
    let mut archive = Vec::new();
    let result = pack_extracted_session_archive_with_limits(
        source.path(),
        session,
        scratch.path(),
        &mut archive,
        limit as u64,
        u64::MAX,
    );
    assert_eq!(fs::read_dir(scratch.path()).unwrap().count(), 0);
    assert_eq!(fs::read(&path).unwrap(), bytes);
    assert_eq!(path.metadata().unwrap().modified().unwrap(), stamp);
    let export = match result {
        Ok(export) => export,
        Err(error) => {
            assert!(archive.is_empty());
            return Err(error);
        }
    };
    let (stored, _, mtime, body) = decode_single_entry_tar_zst(&archive);
    assert_eq!(Path::new(&stored), relative);
    assert_eq!(mtime, 1_700_000_000);
    assert!(body.len() <= limit);
    assert_eq!(export.stored_bytes, body.len() as u64);
    assert_eq!(export.session_sha256, hex::encode(Sha256::digest(&body)));
    Ok(body)
}

fn skipped(session: &SessionSource, input: &[u8], limit: usize) {
    assert!(matches!(
        pack(session, input, limit).unwrap_err(),
        SessionArchiveError::LimitExceeded(_)
    ));
}

fn jsonl(records: &[Value]) -> Vec<u8> {
    let mut bytes = Vec::new();
    for record in records {
        writeln!(bytes, "{record}").unwrap();
    }
    bytes
}

fn claude_generation() -> Vec<Value> {
    vec![
        json!({"type":"system","subtype":"compact_boundary","sessionId":CLAUDE_ID,
            "uuid":CODEX_PLAIN_ID,"parentUuid":null,"logicalParentUuid":AGY_ID,
            "isSidechain":false,"version":"2.1"}),
        json!({"type":"user","isCompactSummary":true,"sessionId":CLAUDE_ID,
            "uuid":CODEX_ZST_ID,"parentUuid":CODEX_PLAIN_ID,
            "message":{"role":"user","content":"Native summary"}}),
        json!({"type":"assistant","uuid":CODEX_ROLLOUT_ID,"parentUuid":CODEX_ZST_ID,
            "message":{"role":"assistant","content":[{"type":"tool_use","id":"read"}]}}),
        json!({"type":"user","uuid":AGY_ID,"parentUuid":CODEX_ROLLOUT_ID,
            "message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"read"}]}}),
    ]
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(16))]
    #[test]
    fn claude_keeps_exact_latest_complete_generation(prefix in 1..2048usize, slack in 0..512usize) {
        let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
        let generation = jsonl(&claude_generation());
        let mut bytes = jsonl(&[json!({"type":"file-history-snapshot","old":"x".repeat(prefix)})]);
        bytes.extend(&generation);
        bytes.extend(&generation);
        let actual = pack(&session, &bytes, generation.len() + slack).unwrap();
        prop_assert_eq!(&actual, &generation);
        skipped(&session, &bytes, generation.len() - 1);
    }
}

#[test]
fn claude_rejects_broken_latest_summary_ancestry_and_tool_pairs() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    for (line, field, value) in [
        (0, "/isSidechain", json!(true)),
        (1, "/message/content", json!("  ")),
        (1, "/parentUuid", json!(AGY_ID)),
        (2, "/parentUuid", json!(AGY_ID)),
        (3, "/message/content/0/tool_use_id", json!("other")),
    ] {
        let mut records = claude_generation();
        *records[line].pointer_mut(field).unwrap() = value;
        let mut bytes = jsonl(&[json!({"type":"file-history-snapshot","old":"x".repeat(4096)})]);
        bytes.extend(jsonl(&claude_generation()));
        bytes.extend(jsonl(&records));
        skipped(&session, &bytes, 3000);
    }
    let mut records = claude_generation();
    records.pop();
    let bytes = [
        jsonl(&[json!({"type":"file-history-snapshot"})]),
        jsonl(&records),
    ]
    .concat();
    skipped(&session, &bytes, bytes.len() - 1);
}

const REPLY: &str = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const PROMPT: &str = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const CONTEXT: &str = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
const DATE: &str = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";

fn claude_preserved() -> Vec<Value> {
    let mut generation = claude_generation();
    let boundary = &mut generation[0];
    boundary["logicalParentUuid"] = json!(PROMPT);
    boundary["compactMetadata"] = json!({
        "preservedMessages":{"anchorUuid":CODEX_ZST_ID,"uuids":[REPLY,PROMPT],"allUuids":[REPLY,PROMPT]},
        "preservedSegment":{"anchorUuid":CODEX_ZST_ID,"headUuid":REPLY,"tailUuid":PROMPT}
    });
    generation[1]["parentUuid"] = json!(DATE);
    let mut records = vec![
        json!({"type":"assistant","uuid":REPLY,"parentUuid":"eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
            "message":{"role":"assistant","content":"Previous answer"}}),
        json!({"type":"last-prompt","sessionId":CLAUDE_ID}),
        json!({"type":"user","uuid":PROMPT,"parentUuid":REPLY,
            "message":{"role":"user","content":"Triggering prompt"}}),
        generation.remove(0),
        json!({"type":"attachment","uuid":CONTEXT,"parentUuid":CODEX_PLAIN_ID,
            "attachment":{"type":"session_context"}}),
        json!({"type":"attachment","uuid":DATE,"parentUuid":CONTEXT,
            "attachment":{"type":"date"}}),
    ];
    records.extend(generation);
    records
}

#[test]
fn claude_keeps_preserved_records_and_intervening_metadata_at_the_byte_limit() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    for field in [None, Some("preservedSegment"), Some("preservedMessages")] {
        let mut records = claude_preserved();
        if let Some(key) = field {
            records[3]["compactMetadata"][key] = Value::Null;
        }
        let expected = jsonl(&records);
        let bytes = [jsonl(&claude_generation()), expected.clone()].concat();
        assert_eq!(pack(&session, &bytes, expected.len()).unwrap(), expected);
        skipped(&session, &bytes, expected.len() - 1);
    }
}

#[test]
fn claude_never_relinks_across_a_boundary_without_a_uuid() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let padding = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let mut reset = claude_generation().remove(0);
    reset.as_object_mut().unwrap().remove("uuid");
    let boundary = jsonl(&[reset]);
    for legacy in [false, true] {
        let mut records = claude_preserved();
        if legacy {
            records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
        }
        // A reset with no message ID still discards the earlier reply.
        let reply = jsonl(&records[..1]);
        let rest = jsonl(&records[1..]);
        let input = [&padding[..], &reply, &boundary, &rest].concat();
        skipped(&session, &input, input.len() - padding.len());

        // A complete newer generation after the same reset remains eligible.
        let expected = jsonl(&records);
        let input = [&padding[..], &boundary, &expected].concat();
        assert_eq!(
            pack(&session, &input, input.len() - padding.len()).unwrap(),
            expected
        );
    }
}

#[test]
fn claude_follows_legacy_parents_across_interleaved_and_reordered_records() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_preserved();
    records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
    records[0]["message"]["content"] = json!([{"type":"tool_use","id":"prior"}]);
    records[2]["message"]["content"] = json!([{"type":"tool_result","tool_use_id":"prior"}]);
    // A sibling can be written between the call and its result. It is
    // copied verbatim but is not part of the preserved conversation.
    records[1] = json!({"type":"user","uuid":"ffffffff-ffff-4fff-8fff-ffffffffffff",
        "parentUuid":REPLY,"message":{"role":"user","content":"Other branch"}});
    let prefix = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let check = |records: &[Value]| {
        let expected = jsonl(records);
        let input = [prefix.as_slice(), &expected].concat();
        assert_eq!(pack(&session, &input, expected.len()).unwrap(), expected);
        skipped(&session, &input, expected.len() - 1);
    };
    check(&records);
    records.swap(0, 2);
    check(&records);
}

#[test]
fn claude_follows_only_already_written_progress_links_inside_a_legacy_segment() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let padding = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let reject = |records: &[Value]| {
        let bytes = jsonl(records);
        skipped(&session, &[&padding[..], &bytes].concat(), bytes.len());
    };
    let mut records = claude_preserved();
    let bridge = "ffffffff-ffff-4fff-8fff-ffffffffffff";
    records[1] = json!({"type":"progress","uuid":bridge,"parentUuid":REPLY});
    records[2]["parentUuid"] = json!(bridge);
    records[3]["compactMetadata"]["preservedMessages"]["uuids"] = json!([REPLY, bridge, PROMPT]);
    reject(&records);

    records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
    for endpoint in ["headUuid", "tailUuid"] {
        let mut invalid = records.clone();
        invalid[3]["compactMetadata"]["preservedSegment"][endpoint] = json!(bridge);
        reject(&invalid);
    }
    // The progress record must precede its child, even when the real
    // messages are reordered. It can be the first byte needed for resume.
    records[..3].rotate_left(1);
    let expected = jsonl(&records);
    let input = [&padding[..], &expected].concat();
    assert_eq!(pack(&session, &input, expected.len()).unwrap(), expected);
    skipped(&session, &input, expected.len() - 1);
    records.swap(0, 1);
    reject(&records);
}

#[test]
fn claude_refuses_a_missing_or_cyclic_legacy_parent_chain() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_preserved();
    records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
    let middle = "ffffffff-ffff-4fff-8fff-ffffffffffff";
    records[2]["parentUuid"] = json!(middle);
    for parent in [PROMPT, "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"] {
        records[1] = json!({"type":"attachment","uuid":middle,"parentUuid":parent,
            "attachment":{"type":"date"}});
        let bytes = jsonl(&records);
        let input = [jsonl(&claude_generation()), bytes.clone()].concat();
        skipped(&session, &input, bytes.len());
    }
}

#[test]
fn claude_keeps_continuations_of_the_preserved_tail_only_after_the_summary() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let prefix = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let reject = |records: &[Value]| {
        let bytes = jsonl(records);
        let input = [prefix.as_slice(), &bytes].concat();
        skipped(&session, &input, bytes.len());
    };
    for legacy in [false, true] {
        let mut records = claude_preserved();
        let field = if legacy {
            records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
            "preservedSegment"
        } else {
            // The last logical message is the first one on disk.
            records.swap(0, 2);
            "preservedMessages"
        };
        // After --continue, Claude appends to the relinked tail.
        records[7]["parentUuid"] = json!(PROMPT);
        let expected = jsonl(&records);
        let input = [prefix.as_slice(), &expected].concat();
        assert_eq!(pack(&session, &input, expected.len()).unwrap(), expected);

        records[7]["parentUuid"] = json!(REPLY);
        reject(&records);

        // At a boundary anchor the tail precedes the summary.
        records[7]["parentUuid"] = json!(PROMPT);
        records[3]["compactMetadata"][field]["anchorUuid"] = json!(CODEX_PLAIN_ID);
        reject(&records);
    }
}

#[test]
fn claude_matches_a_preserved_call_to_a_result_after_the_summary() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_preserved();
    // Move the call to the end of the preserved chain, leaving its result
    // among the new turns. The summary itself contributes no tool blocks.
    let mut call = records.remove(7);
    call["uuid"] = json!(PROMPT);
    call["parentUuid"] = json!(REPLY);
    records[2] = call;
    for (anchor, parent) in [
        (CODEX_ZST_ID, PROMPT),
        (CODEX_ZST_ID, CODEX_ZST_ID),
        (CODEX_PLAIN_ID, CODEX_ZST_ID),
    ] {
        records[3]["compactMetadata"]["preservedMessages"]["anchorUuid"] = json!(anchor);
        records[7]["parentUuid"] = json!(parent);
        let expected = jsonl(&records);
        let input = [jsonl(&claude_generation()), expected.clone()].concat();
        assert_eq!(pack(&session, &input, expected.len()).unwrap(), expected);
    }
    records[7]["parentUuid"] = json!(PROMPT);
    let bytes = jsonl(&records);
    let input = [jsonl(&claude_generation()), bytes.clone()].concat();
    skipped(&session, &input, bytes.len());
}

#[test]
#[ignore = "requires the pinned Claude Code binary and Python 3"]
fn claude_continues_after_two_archive_restores() {
    for fixture in ["original", "reordered", "legacy"] {
        claude_archive_round_trip(fixture);
    }
}

fn claude_archive_round_trip(fixture: &str) {
    let session = SessionSource::ClaudeCode("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa".into());
    let relative = canonical_session_relative_path(&session).unwrap().unwrap();
    let probe = |stage: &str, path: &Path| {
        let status = Command::new("python3")
            .args([
                "-I",
                "../runner/tests/behavior/exec/claude-compact.py",
                stage,
            ])
            .arg(path)
            .status()
            .unwrap();
        assert!(status.success(), "Claude failed for {fixture} at {stage}");
    };
    let source = tempfile::tempdir().unwrap();
    let scratch = tempfile::tempdir().unwrap();
    let file = source.path().join(&relative);
    fs::create_dir_all(file.parent().unwrap()).unwrap();
    probe(fixture, &file);
    let original = fs::read(&file).unwrap();
    let (old, kept) = original.split_at(original.iter().position(|&b| b == b'\n').unwrap() + 1);
    let padding = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let mut expected = kept.to_vec();
    for prompt in ["PROBE_NEXT", "PROBE_FINAL"] {
        // Force both rounds over the test limit, keeping the old turn inside
        // the search window. Only the boundary can tell us where to cut.
        fs::write(&file, [padding.as_slice(), old, &expected].concat()).unwrap();
        let mut archive = Vec::new();
        let export = pack_extracted_session_archive_with_limits(
            source.path(),
            &session,
            scratch.path(),
            &mut archive,
            (old.len() + expected.len()) as u64,
            u64::MAX,
        )
        .unwrap();
        let home = tempfile::tempdir().unwrap();
        let report = restore_session_archive(
            archive.as_slice(),
            export.compressed_bytes,
            session.framework_name(),
            home.path(),
        )
        .unwrap();
        assert!(report.restored);
        let restored = home.path().join(&relative);
        assert!(
            fs::read(&restored).unwrap() == expected,
            "wrong bytes for {fixture} at {prompt}"
        );
        probe(prompt, &restored);
        expected = fs::read(restored).unwrap();
    }
}

#[test]
fn claude_uses_the_ordered_list_even_when_old_parent_links_are_detached() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_preserved();
    records[2]["parentUuid"] = Value::Null;
    records[3]["compactMetadata"]["preservedMessages"]["anchorUuid"] = json!(CODEX_PLAIN_ID);
    let expected = jsonl(&records);
    let old = jsonl(&[json!({"type":"progress","uuid":"unrelated"})]);
    let bytes = [jsonl(&claude_generation()), old.clone(), expected.clone()].concat();
    assert_eq!(
        pack(&session, &bytes, expected.len() + old.len()).unwrap(),
        expected
    );

    records[3]["compactMetadata"]["preservedMessages"] = Value::Null;
    let bytes = jsonl(&records);
    let input = [jsonl(&claude_generation()), bytes.clone()].concat();
    skipped(&session, &input, bytes.len());
}

#[test]
fn claude_checks_preserved_tools_in_resume_order_and_cuts_at_the_earliest_record() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_preserved();
    records[0]["message"]["content"] = json!([{"type":"tool_use","id":"prior"}]);
    records[2]["message"]["content"] = json!([{"type":"tool_result","tool_use_id":"prior"}]);
    records.swap(0, 2);
    let expected = jsonl(&records);
    let input = [jsonl(&claude_generation()), expected.clone()].concat();
    assert_eq!(pack(&session, &input, expected.len()).unwrap(), expected);

    records[3]["compactMetadata"]["preservedMessages"]["uuids"] = json!([PROMPT, REPLY]);
    let invalid = jsonl(&records);
    let input = [jsonl(&claude_generation()), invalid.clone()].concat();
    skipped(&session, &input, invalid.len());
}

#[test]
fn claude_keeps_parallel_tool_results_only_on_their_call_branches() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let mut records = claude_generation();
    // Claude can append both calls before either result. Each result
    // descends from its own call, even when the other result was written first.
    records.insert(
        3,
        json!({"type":"assistant","uuid":REPLY,"parentUuid":CODEX_ROLLOUT_ID,
        "message":{"role":"assistant","content":[{"type":"tool_use","id":"other"}]}}),
    );
    records.push(json!({"type":"attachment","uuid":DATE,"parentUuid":REPLY,
        "attachment":{"type":"date"}}));
    records.push(json!({"type":"user","uuid":PROMPT,"parentUuid":DATE,
        "message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"other"}]}}));
    let prefix = jsonl(&[json!({"type":"file-history-snapshot"})]);
    let expected = jsonl(&records);
    let bytes = [prefix.clone(), expected.clone()].concat();
    assert_eq!(pack(&session, &bytes, expected.len()).unwrap(), expected);

    // Move the attachment and its result onto the other branch.
    records[5]["parentUuid"] = json!(AGY_ID);
    let bytes = [prefix, jsonl(&records)].concat();
    skipped(&session, &bytes, bytes.len() - 1);
}

#[test]
fn claude_refuses_incomplete_preserved_context_even_with_an_earlier_valid_cut() {
    let session = SessionSource::ClaudeCode(CLAUDE_ID.into());
    let missing = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";
    for (line, field, value) in [
        (
            3,
            "/compactMetadata/preservedMessages/uuids",
            json!([REPLY, missing, PROMPT]),
        ),
        (
            3,
            "/compactMetadata/preservedMessages/uuids",
            json!([REPLY, REPLY]),
        ),
        (3, "/compactMetadata/preservedMessages/uuids", json!([])),
        (3, "/compactMetadata/preservedMessages", json!(false)),
        (2, "/type", json!("last-prompt")),
        (
            3,
            "/compactMetadata/preservedMessages/anchorUuid",
            json!(CONTEXT),
        ),
        (
            0,
            "/message/content",
            json!([{"type":"tool_use","id":"orphan"}]),
        ),
        (
            2,
            "/message/content",
            json!([{"type":"tool_result","tool_use_id":"orphan"}]),
        ),
        (4, "/parentUuid", json!(REPLY)),
        (5, "/parentUuid", json!(missing)),
        (6, "/isCompactSummary", json!(false)),
        (6, "/message/role", json!("assistant")),
        (6, "/uuid", json!(REPLY)),
        (7, "/parentUuid", json!(DATE)),
        (7, "/uuid", json!(PROMPT)),
        // The result has the right tool ID but branches off before the call.
        (8, "/parentUuid", json!(CODEX_ZST_ID)),
    ] {
        let mut records = claude_preserved();
        *records[line].pointer_mut(field).unwrap() = value;
        let mut bytes = jsonl(&[json!({"type":"file-history-snapshot"})]);
        bytes.extend(jsonl(&claude_generation()));
        bytes.extend(jsonl(&records));
        skipped(&session, &bytes, bytes.len() - 1);
    }
}

fn codex_rollout() -> Vec<Value> {
    let old: String = (0..3000).map(|n| format!("{n:04}")).collect();
    let mut records = vec![
        json!({"type":"session_meta","payload":{"id":CODEX_PLAIN_ID,"timestamp":STAMP,
            "cwd":"/home/user/workspace","originator":"codex_cli_rs","cli_version":"0.178.0","history_mode":"paginated"}}),
        json!({"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":old}]}}),
        json!({"type":"event_msg","payload":{"type":"task_started","turn_id":"t"}}),
        json!({"type":"turn_context","payload":{"turn_id":"t","cwd":"/home/user/workspace","model":"gpt-5"}}),
        json!({"type":"event_msg","payload":{"type":"user_message","turn_id":"t","message":"question"}}),
        json!({"type":"compacted","payload":{"message":"summary","replacement_history":[
            {"type":"message","role":"assistant","content":[{"type":"output_text","text":"summary"}]}
        ]}}),
        json!({"type":"event_msg","payload":{"type":"task_complete","turn_id":"t"}}),
        json!({"type":"event_msg","payload":{"type":"token_count"}}),
    ];
    for (index, record) in records.iter_mut().enumerate() {
        record["timestamp"] = json!(STAMP);
        record["ordinal"] = json!(index);
    }
    records
}

#[test]
fn codex_keeps_header_and_complete_turn_in_both_native_encodings() {
    let session = SessionSource::Codex(CODEX_PLAIN_ID.into());
    let mut records = codex_rollout();
    let raw = jsonl(&records);
    records.remove(1);
    let expected = jsonl(&records);
    assert_eq!(pack(&session, &raw, expected.len()).unwrap(), expected);
    skipped(&session, &raw, expected.len() - 1);
    let zst = zstd::encode_all(raw.as_slice(), 1).unwrap();
    let file = pack(&session, &zst, 512).unwrap();
    assert_eq!(zstd::decode_all(file.as_slice()).unwrap(), expected);
    skipped(&session, &zst, file.len() - 1);
    assert_eq!(pack(&session, &zst, zst.len()).unwrap(), zst);
}

#[test]
fn codex_selects_a_new_compaction_after_rollback_and_never_revives_an_older_one() {
    let session = SessionSource::Codex(CODEX_PLAIN_ID.into());
    let mut records = codex_rollout();
    records[7]["payload"]["type"] = json!("thread_rolled_back");
    let mut new_turn = records[2..7].to_vec();
    for (index, record) in new_turn.iter_mut().enumerate() {
        record["ordinal"] = json!(index + records.len());
        if record["payload"].get("turn_id").is_some() {
            record["payload"]["turn_id"] = json!("second");
        }
    }
    let expected = [jsonl(&records[..1]), jsonl(&new_turn)].concat();
    records.extend(new_turn);
    assert_eq!(pack(&session, &jsonl(&records), 3000).unwrap(), expected);
    records[7]["payload"]["type"] = json!("token_count");
    records[11]["payload"]["replacement_history"] = json!([]);
    skipped(&session, &jsonl(&records), 3000);
}

#[test]
fn codex_requires_a_self_contained_compacting_turn() {
    let session = SessionSource::Codex(CODEX_PLAIN_ID.into());
    for (line, field, value) in [
        (3, "/payload/turn_id", json!("other")),
        (4, "/payload/type", json!("token_count")),
        (5, "/payload/replacement_history", json!([])),
        (
            5,
            "/payload/replacement_history",
            json!([{"type":"message"}]),
        ),
        (6, "/payload/turn_id", json!("other")),
        (6, "/payload/type", json!("turn_aborted")),
        (6, "/payload/type", json!("token_count")),
        (7, "/payload/type", json!("thread_rolled_back")),
        (7, "/ordinal", json!(2)),
    ] {
        let mut records = codex_rollout();
        *records[line].pointer_mut(field).unwrap() = value;
        skipped(&session, &jsonl(&records), 2048);
    }
}

// Guest capture from Grok 1.0.122 with the UUID and tool paths normalized.
// Both Runs used prompt_index 0. The two tools finished in reverse order.
const GROK_HISTORY: &str = include_str!("grok-session.jsonl");

#[test]
fn grok_keeps_the_longest_complete_suffix_including_the_partial_header_in_the_budget() {
    let session = SessionSource::Grok(GROK_ID.into());
    let bytes = GROK_HISTORY.as_bytes();
    for limit in [bytes.len() + 1, bytes.len()] {
        assert_eq!(pack(&session, bytes, limit).unwrap(), bytes);
    }

    let mut lines = GROK_HISTORY.split_inclusive('\n');
    let header = lines.next().unwrap();
    let first: String = lines.by_ref().take(2).collect();
    let latest: String = lines.collect();
    let partial = format!("{{\"sessionId\":\"{GROK_ID}\",\"partial\":true}}\n");
    let one = format!("{partial}{latest}");
    for limit in [bytes.len() - 1, one.len()] {
        assert_eq!(pack(&session, bytes, limit).unwrap(), one.as_bytes());
    }
    skipped(&session, bytes, one.len() - 1);

    let three = format!("{header}{first}{first}{latest}");
    let two = format!("{partial}{first}{latest}");
    assert_eq!(
        pack(&session, three.as_bytes(), two.len()).unwrap(),
        two.as_bytes()
    );
    assert_eq!(
        pack(&session, three.as_bytes(), two.len() - 1).unwrap(),
        one.as_bytes()
    );
}

#[test]
fn grok_never_splits_an_inflight_exchange_or_exports_an_unanswered_tail() {
    let session = SessionSource::Grok(GROK_ID.into());
    let mut lines = GROK_HISTORY.split_inclusive('\n');
    let header = lines.next().unwrap();
    let question = lines.next().unwrap();
    let reply = lines.next().unwrap();
    let latest = lines.next().unwrap();
    let call = lines.next().unwrap();
    let results: String = lines.by_ref().take(2).collect();
    let prefix = format!("{header}{question}{reply}{latest}");
    let reminder = json!({"type":"user","synthetic_reason":"compaction_meta",
        "content":[{"type":"text","text":"summary"}]});
    for incomplete in [&prefix, &format!("{prefix}{call}{results}")] {
        skipped(&session, incomplete.as_bytes(), incomplete.len() - 1);
    }
    // Neither a synthetic reminder nor a queued prompt before the final
    // answer starts an independent turn, even with no outstanding tool IDs.
    for queued in [
        format!("{question}{results}"),
        format!("{results}{question}"),
        format!("{results}{reminder}\n"),
    ] {
        let input = format!("{prefix}{call}{queued}{reply}");
        let turn = format!("{latest}{call}{queued}{reply}");
        let marked = format!("{{\"sessionId\":\"{GROK_ID}\",\"partial\":true}}\n{turn}");
        assert_eq!(
            pack(&session, input.as_bytes(), marked.len()).unwrap(),
            marked.as_bytes()
        );
        skipped(&session, input.as_bytes(), marked.len() - 1);
    }

    let incomplete = GROK_HISTORY.replacen("read-warm-0", "unmatched", 1);
    assert!(matches!(
        pack(&session, incomplete.as_bytes(), incomplete.len() - 1),
        Err(SessionArchiveError::Invalid(_))
    ));
}

fn pi_session() -> SessionSource {
    SessionSource::Pi {
        id: PI_ID.to_owned(),
        file: "/home/user/.pi/agent/sessions/--home-user-workspace--/native.jsonl".into(),
    }
}

fn pi_branch() -> Vec<Value> {
    vec![
        json!({"type":"session","version":3,"id":PI_ID,"cwd":"/home/user/workspace"}),
        json!({"type":"message","id":"old","parentId":null,"message":{"role":"user","content":"x".repeat(4096)}}),
        json!({"type":"model_change","id":"m","parentId":"old","provider":"local","modelId":"model"}),
        json!({"type":"thinking_level_change","id":"t","parentId":"m","thinkingLevel":"medium"}),
        json!({"type":"session_info","id":"s","parentId":"t","name":"Current name"}),
        json!({"type":"message","id":"drop","parentId":"s","message":{"role":"user","content":"summarized"}}),
        json!({"type":"message","id":"kept","parentId":"drop","message":{"role":"user","content":"keep"}}),
        json!({"type":"compaction","id":"cp","parentId":"kept","summary":"summary","firstKeptEntryId":"kept"}),
        json!({"type":"message","id":"side","parentId":"old","message":{"role":"user","content":"other branch"}}),
        json!({"type":"message","id":"last","parentId":"cp","message":{"role":"user","content":"continue"}}),
    ]
}

#[test]
fn pi_preserves_the_active_context_and_settings_across_the_cut() {
    let mut records = pi_branch();
    let bytes = [b"\xef\xbb\xbf\n".as_slice(), &jsonl(&records)].concat();
    let retained = pack(&pi_session(), &bytes, 1024).unwrap();
    let actual: Vec<Value> = serde_json::Deserializer::from_slice(&retained)
        .into_iter()
        .collect::<Result<_, _>>()
        .unwrap();
    records[2]["parentId"] = Value::Null;
    records[6]["parentId"] = json!("s");
    records.retain(|r| !matches!(r["id"].as_str(), Some("old" | "drop" | "side")));
    assert_eq!(actual, records);
}

#[test]
fn pi_allows_a_checkpoint_with_no_earlier_messages_and_retains_extension_state() {
    let mut records = pi_branch();
    records[7]["firstKeptEntryId"] = json!("cp");
    records[9] = json!({"type":"custom","id":"last","parentId":"cp","data":{"key":42}});
    let bytes = pack(&pi_session(), &jsonl(&records), 1024).unwrap();
    let kept: Vec<Value> = serde_json::Deserializer::from_slice(&bytes)
        .into_iter()
        .collect::<Result<_, _>>()
        .unwrap();
    assert_eq!(kept[4]["parentId"], "s");
    assert_eq!(kept[4]["firstKeptEntryId"], "cp");
    assert_eq!(kept[5], records[9]);
}

#[test]
fn pi_rejects_lost_labels_extension_state_and_invalid_latest_cuts() {
    for (index, change) in [
        (5, json!({"type":"custom","data":{"extension":true}})),
        (8, json!({"type":"label","targetId":"s"})),
        (8, json!({"type":"session_info","name":"global title"})),
        (7, json!({"summary":" "})),
        (7, json!({"firstKeptEntryId":"side"})),
        (9, json!({"type":"context_edit","targetId":"drop"})),
    ] {
        let mut records = pi_branch();
        records[index]
            .as_object_mut()
            .unwrap()
            .extend(change.as_object().unwrap().clone());
        skipped(&pi_session(), &jsonl(&records), 1024);
    }
}

fn agy_database(extra: &str) -> Vec<u8> {
    let file = tempfile::NamedTempFile::new().unwrap();
    let db = Connection::open(file.path()).unwrap();
    db.execute_batch(
        "PRAGMA user_version=1;
         PRAGMA journal_mode=WAL;
         CREATE TABLE battle_mode_infos(idx INTEGER PRIMARY KEY, data BLOB);
         CREATE TABLE executor_metadata(idx INTEGER PRIMARY KEY, data BLOB);
         CREATE TABLE gen_metadata(idx INTEGER PRIMARY KEY, data BLOB, size INTEGER NOT NULL DEFAULT 0);
         CREATE TABLE parent_references(idx INTEGER PRIMARY KEY, data BLOB);
         CREATE TABLE steps(idx INTEGER PRIMARY KEY, step_type INTEGER NOT NULL DEFAULT 0,
            status INTEGER NOT NULL DEFAULT 0, has_subtrajectory NUMERIC NOT NULL DEFAULT false,
            metadata BLOB, error_details BLOB, permissions BLOB, task_details BLOB,
            render_info BLOB, step_payload BLOB, step_format INTEGER NOT NULL DEFAULT 0);
         CREATE INDEX idx_steps_status ON steps(status);
         CREATE INDEX idx_steps_step_type ON steps(step_type);
         CREATE TABLE trajectory_meta(trajectory_id TEXT PRIMARY KEY, cascade_id TEXT,
            trajectory_type INTEGER, source INTEGER);
         CREATE TABLE trajectory_metadata_blob(id TEXT PRIMARY KEY DEFAULT 'main', data BLOB);
         INSERT INTO executor_metadata VALUES(1, zeroblob(100000));
         INSERT INTO gen_metadata(idx, data) VALUES(1, zeroblob(100000));
         INSERT INTO steps(idx, step_type, status, step_payload) VALUES
            (0,14,3,x'01'), (1,23,3,x'02'), (2,132,3,x'03'), (3,23,3,x'04'), (4,15,3,x'05');"
    ).unwrap();
    db.execute_batch(extra).unwrap();
    db.close().unwrap();
    fs::read(file.path()).unwrap()
}

const DB_LIMIT: usize = 80 * 1024;

#[test]
fn agy_vacuums_metadata_first_and_only_then_uses_the_latest_completed_checkpoint() {
    for (setup, expected) in [
        (
            "UPDATE steps SET step_type = 15 WHERE step_type = 23",
            vec![0, 1, 2, 3, 4],
        ),
        (
            "UPDATE steps SET step_payload = zeroblob(100000) WHERE idx = 2;
          INSERT INTO steps(idx,step_type,status) VALUES(5,23,2)",
            vec![3, 4, 5],
        ),
    ] {
        let bytes = agy_database(setup);
        let session = SessionSource::Antigravity(AGY_ID.into());
        let output = pack(&session, &bytes, DB_LIMIT).unwrap();
        let file = tempfile::NamedTempFile::new().unwrap();
        fs::write(file.path(), output).unwrap();
        let db = Connection::open(file.path()).unwrap();
        let ids = db
            .prepare("SELECT idx FROM steps ORDER BY idx")
            .unwrap()
            .query_map([], |row| row.get::<_, i64>(0))
            .unwrap()
            .collect::<Result<Vec<_>, _>>()
            .unwrap();
        assert_eq!(ids, expected);
        assert_eq!(
            db.query_row("SELECT step_payload FROM steps WHERE idx = 3", [], |row| {
                row.get::<_, Vec<u8>>(0)
            })
            .unwrap(),
            [4]
        );
        assert!(db.query_row(
            "SELECT NOT EXISTS (SELECT 1 FROM gen_metadata) AND NOT EXISTS (SELECT 1 FROM executor_metadata)",
            [], |row| row.get::<_, bool>(0)).unwrap());
    }
}

#[test]
fn agy_refuses_unknown_schema_or_nonportable_state_before_removing_metadata() {
    let session = SessionSource::Antigravity(AGY_ID.into());
    for change in [
        "PRAGMA user_version=2",
        "ALTER TABLE steps ADD COLUMN future_data BLOB",
        "ALTER TABLE gen_metadata RENAME COLUMN size TO other",
        "INSERT INTO parent_references VALUES(0, NULL)",
        "INSERT INTO battle_mode_infos VALUES(0, NULL)",
        "UPDATE steps SET has_subtrajectory=1 WHERE idx=0",
        "CREATE TRIGGER clear_steps AFTER DELETE ON gen_metadata BEGIN DELETE FROM steps; END",
    ] {
        skipped(&session, &agy_database(change), DB_LIMIT);
    }
}

#[test]
fn agy_never_cuts_at_a_failed_checkpoint_or_truncates_the_retained_history() {
    let session = SessionSource::Antigravity(AGY_ID.into());
    for change in [
        "UPDATE steps SET status=2 WHERE step_type=23;
         UPDATE steps SET step_payload=zeroblob(100000) WHERE idx=0",
        "UPDATE steps SET step_payload=zeroblob(100000) WHERE idx=3",
        "DELETE FROM steps WHERE step_type=23;
         UPDATE steps SET step_payload=zeroblob(100000) WHERE idx=0",
    ] {
        skipped(&session, &agy_database(change), DB_LIMIT);
    }
}
