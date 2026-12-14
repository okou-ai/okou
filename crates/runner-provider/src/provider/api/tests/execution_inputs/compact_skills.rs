use super::*;
use api_contracts::generated::constants::runners::DISPATCH_MAX_BODY_BYTES;
use serde_json::json;

// Literal URLs from createContentBundleUrlSigner at 2026-12-13T00:00:00Z
// with test-only FIXTURE/fixture credentials. Node's Buffer encodes the
// concatenated digest and signature bytes, independently of the Rust reader.
fn fixture() -> Value {
    serde_json::from_str(include_str!("compact_skills.json")).unwrap()
}

fn publication(skills: Value) -> Vec<u8> {
    let mut body: Value = serde_json::from_str(RUNNER_EXECUTION_CONTEXT_FIXTURE).unwrap();
    let bundles = &mut body["startupInputs"]["contentBundles"];
    bundles["skills"] = skills;
    bundles["templates"] = json!([template_guidance::template("user-template")]);
    serde_json::to_vec(&body).unwrap()
}

#[test]
fn compact_and_literal_inputs_produce_identical_mounts_and_signed_urls() {
    let mut sample = fixture();
    let mut literal = sample["literal"].take();
    let mut compact = sample["compact"].take();
    // A second mount of the first archive must survive in its original position.
    let mut alias = literal[0].clone();
    alias["name"] = json!("alias");
    literal.as_array_mut().unwrap().push(alias);
    let mut alias = compact["entries"][0].clone();
    alias[0] = json!("alias");
    compact["entries"].as_array_mut().unwrap().push(alias);

    let expected = decode_execution_publication(&publication(literal)).unwrap();
    let body = publication(compact);
    let actual = decode_execution_publication(&body).unwrap();
    assert_eq!(actual.instruction_file, expected.instruction_file);
    assert_eq!(actual.storage_manifest, expected.storage_manifest);
    // JSON can also escape the slashes inside Base64 and URL strings.
    let escaped = String::from_utf8(body).unwrap().replace('/', r"\/");
    assert_eq!(
        decode_execution_publication(escaped.as_bytes())
            .unwrap()
            .storage_manifest,
        expected.storage_manifest
    );
    let manifest = actual.storage_manifest.unwrap();
    assert_eq!(manifest.storages.len(), 5);
    assert_eq!(manifest.artifacts.len(), 1);
    assert_eq!(
        manifest.storages[2].mount_path,
        "/home/user/.agents/skills/alias"
    );
}

#[test]
fn empty_compact_lists_still_require_a_valid_download_prefix() {
    let mut skills = fixture()["compact"].take();
    skills["entries"] = json!([]);
    let empty = decode_execution_publication(&publication(json!([]))).unwrap();
    assert_eq!(
        decode_execution_publication(&publication(skills.clone()))
            .unwrap()
            .storage_manifest,
        empty.storage_manifest
    );
    for prefix in [
        "http://example.test/bundles/v1/",
        "https://user:private-secret@example.test/bundles/v1/",
        "example.test/bundles/v1/",
    ] {
        skills["prefix"] = json!(prefix);
        assert_eq!(
            decode_execution_publication(&publication(skills.clone())).unwrap_err(),
            "Invalid startup inputs"
        );
    }
}

#[test]
fn signature_text_in_a_query_value_is_preserved_verbatim() {
    let mut sample = fixture();
    let skills = &mut sample["compact"];
    let extra = "&note=keep-X-Amz-Signature=example%2f%26%22%27";
    skills["suffix"] = json!(skills["suffix"].as_str().unwrap().to_owned() + extra);
    let context = decode_execution_publication(&publication(skills.take())).unwrap();
    let original = sample["literal"][0]["bundle"]["downloadUrl"]
        .as_str()
        .unwrap();
    assert_eq!(
        context.storage_manifest.unwrap().storages[0].archive_url,
        format!("{original}{extra}")
    );
}

#[test]
fn malformed_compact_entries_and_fragments_fail_without_echoing_input() {
    let skills = fixture()["compact"].take();
    for (path, value) in [
        ("/entries/0", json!(["alpha", 1])),
        (
            "/entries/0",
            json!(["alpha", 1, skills["entries"][0][2], "extra"]),
        ),
        ("/entries/0/2", json!("private-secret")),
        ("/entries/0/2", json!("A".repeat(84))), // 63 bytes
        ("/entries/0/2", json!("A".repeat(87) + "=")), // 65 bytes
        ("/entries/0/2", json!("A".repeat(86))), // missing padding
        ("/entries/0/2", json!("A".repeat(85) + "B==")), // nonzero trailing bits
        ("/prefix", json!("https://example.test/?key=/bundles/v1/")),
        ("/prefix", json!("https://bundles/v1/")),
        ("/prefix", json!("https:///bundles/v1/")),
        ("/prefix", json!("https:///bucket/bundles/v1/")),
        ("/prefix", json!("https:/example.test/bundles/v1/")),
        // The HTTP client resolves dot segments and escapes raw query quotes.
        (
            "/prefix",
            json!("https://example.test/bucket/../bundles/v1/"),
        ),
        (
            "/prefix",
            json!("https://example.test/bucket/%2e./bundles/v1/"),
        ),
        ("/between", json!(r#".tar.gz?note="raw"&X-Amz-Signature="#)),
        ("/suffix", json!("&note=it's-raw")),
        ("/prefix", json!(r"https://example.test\bucket/bundles/v1/")),
        ("/prefix", json!("https://example.test/\n/bundles/v1/")),
        ("/between", json!(".tar.gz?X-Amz-Date=private-secret")),
        (
            "/between",
            json!(".tar.gz?X-Amz-Signature=private-secret&X-Amz-Signature="),
        ),
        ("/suffix", json!("extra&X-Amz-SignedHeaders=host")),
        ("/suffix", json!("&X-Amz-Signature=private-secret")),
        ("/suffix", json!("&%58-Amz-Signature=private-secret")),
        (
            "/between",
            json!(".tar.gz?X-Amz-Signature&X-Amz-Signature="),
        ),
        ("/suffix", json!("&note=%2G")),
        ("/suffix", json!("&key=#private-secret")),
    ] {
        let mut invalid = skills.clone();
        *invalid.pointer_mut(path).unwrap() = value;
        assert_eq!(
            decode_execution_publication(&publication(invalid)).unwrap_err(),
            "Invalid startup inputs",
            "{path}"
        );
    }
}

#[test]
fn compact_inputs_retain_bundle_and_mount_validation() {
    let skills = fixture()["compact"].take();
    for (path, value, expected) in [
        (
            "/entries/0/0",
            json!("../private-secret"),
            "Invalid Workflow skill name",
        ),
        (
            "/entries/0/0",
            json!("beta"),
            "Conflicting content bundle mount",
        ),
        (
            "/entries/0/1",
            json!(0),
            "Invalid content bundle identity or size",
        ),
        (
            "/entries/0/1",
            json!(33554433),
            "Invalid content bundle identity or size",
        ),
        (
            "/prefix",
            json!("http://example.test/bundles/v1/"),
            "Invalid content bundle URL",
        ),
        (
            "/prefix",
            json!("https://user:private-secret@example.test/bundles/v1/"),
            "Invalid content bundle URL",
        ),
    ] {
        let mut invalid = skills.clone();
        *invalid.pointer_mut(path).unwrap() = value;
        assert_eq!(
            decode_execution_publication(&publication(invalid)).unwrap_err(),
            expected,
            "{path}"
        );
    }
}

#[test]
fn compact_expansion_is_bounded_even_for_small_requests() {
    let mut sample = fixture();
    let mut skills = sample["compact"].take();
    let row = &skills["entries"][0];
    let count = 128;
    let rows = (0..count)
        .map(|i| json!([format!("skill-{i}"), row[1], row[2]]))
        .collect();
    skills["entries"] = Value::Array(rows);

    let bundle = &sample["literal"][0]["bundle"];
    let limit = DISPATCH_MAX_BODY_BYTES as usize;
    let padding = limit / count
        - bundle["downloadUrl"].as_str().unwrap().len()
        - bundle["sha256"].as_str().unwrap().len();
    let suffix = skills["suffix"].as_str().unwrap().to_owned() + &"a".repeat(padding);
    skills["suffix"] = json!(suffix);
    decode_execution_publication(&publication(skills.clone())).unwrap();

    skills["suffix"] = json!(suffix + "a");
    let body = publication(skills);
    assert!(body.len() < limit / 10);
    assert_eq!(
        decode_execution_publication(&body).unwrap_err(),
        "Invalid startup inputs"
    );
}
