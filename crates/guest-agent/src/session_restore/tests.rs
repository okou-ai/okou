use super::*;
use httpmock::prelude::*;
use uuid::Uuid;

const PATH: &str = ".claude/projects/-home-user-workspace/previous.jsonl";
const CONTENT: &[u8] = b"{\"sessionId\":\"previous\"}\n";

fn archive() -> Vec<u8> {
    let mut tar = tar::Builder::new(Vec::new());
    let mut header = tar::Header::new_ustar();
    header.set_path(PATH).unwrap();
    header.set_mode(0o600);
    header.set_entry_type(tar::EntryType::Regular);
    header.set_size(CONTENT.len() as u64);
    header.set_mtime(1234);
    header.set_cksum();
    tar.append(&header, CONTENT).unwrap();
    zstd::encode_all(tar.into_inner().unwrap().as_slice(), 1).unwrap()
}

#[test]
fn download_deadline_leaves_the_guest_fresh() {
    let server = MockServer::start();
    let source = Uuid::new_v4();
    let slow = server.mock(|when, then| {
        when.method(GET).header("If-Match", "\"pinned\"");
        then.status(200)
            .header("x-amz-meta-source-run-id", source.to_string())
            .delay(Duration::from_secs(2))
            .body(archive());
    });
    let home = tempfile::tempdir().unwrap();
    let request = RestoreRequest {
        url: server.url("/slow"),
        if_match: "\"pinned\"".into(),
        source_run_id: source,
        framework: "claude-code".into(),
    };
    let reader = ureq::Agent::config_builder()
        .timeout_global(Some(Duration::from_millis(250)))
        .build()
        .new_agent();
    let report = download(&reader, &request, home.path()).unwrap();
    slow.assert_calls(1);
    assert!(!report.restored);
    assert_eq!(home.path().read_dir().unwrap().count(), 0);
}

#[test]
fn conditional_get_accepts_only_the_committed_producer_without_retries() {
    let server = MockServer::start();
    let unpinned = server.mock(|when, then| {
        when.header_missing("if-match");
        then.status(400);
    });
    let redirected = server.mock(|when, then| {
        when.path("/other");
        then.status(400);
    });
    let archive = archive();
    let reader = ureq::Agent::config_builder()
        .max_redirects(0)
        .build()
        .new_agent();
    let source = Uuid::new_v4();
    let other = Uuid::new_v4();
    for (name, status, producer, restored) in [
        ("committed", 200, source, true),
        ("same-etag-new-run", 200, other, false),
        ("replaced", 412, other, false),
        ("missing", 404, source, false),
        ("unauthorized", 403, source, false),
        ("partial", 206, source, false),
        ("redirect", 307, source, false),
    ] {
        let path = format!("/{name}");
        let signed = server.mock(|when, then| {
            when.method(GET)
                .path(&path)
                .header("If-Match", "\"pinned\"");
            then.status(status)
                .header("x-amz-meta-source-run-id", producer.to_string())
                .header("Location", "/other")
                .body(archive.clone());
        });
        let home = tempfile::tempdir().unwrap();
        let request = RestoreRequest {
            url: server.url(&path),
            if_match: "\"pinned\"".into(),
            source_run_id: source,
            framework: "claude-code".into(),
        };
        let report = download(&reader, &request, home.path()).unwrap();
        signed.assert_calls(1);
        assert_eq!(report.restored, restored, "{name}");
        if restored {
            assert_eq!(report.downloaded_bytes, archive.len() as u64);
            assert_eq!(std::fs::read(home.path().join(PATH)).unwrap(), CONTENT);
        } else {
            assert_eq!(home.path().read_dir().unwrap().count(), 0);
        }
    }
    unpinned.assert_calls(0);
    redirected.assert_calls(0);
}
