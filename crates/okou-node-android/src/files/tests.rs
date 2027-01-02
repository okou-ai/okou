mod transfer;

use super::*;
use okou_node_test_support::{REPORTS, check_file_contract};
use std::sync::Mutex;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[derive(Default)]
struct Documents {
    pages: DirectoryPages,
    batches: Mutex<std::collections::VecDeque<Value>>,
    index: std::sync::OnceLock<ProviderIndex>,
    request: Mutex<Option<Value>>,
    directory_reads: Mutex<usize>,
    deny_search: Mutex<bool>,
    written: Mutex<Vec<u8>>,
    received: tokio::sync::Notify,
    committed: Mutex<bool>,
    content: Mutex<Option<Vec<u8>>>,
    status: StatusCode,
    length: Option<u64>,
    version: Option<String>,
    commit_error: Option<(u16, Conflict)>,
    selected: Mutex<Option<(u64, u64)>>,
}

impl Operation for Documents {
    fn pages(&self) -> &DirectoryPages {
        &self.pages
    }

    fn index(&self) -> &ProviderIndex {
        self.index.get_or_init(|| ProviderIndex::new(2))
    }

    fn begin(&self, req: Value) -> io::Result<Opened> {
        let path = req["path"].as_str().unwrap_or_default();
        if path.starts_with("/drives/")
            || req["source"]
                .as_str()
                .is_some_and(|s| s.starts_with("/drives/"))
        {
            match req["op"].as_str() {
                Some("stat") => {
                    return Ok(Opened {
                        reason: None,
                        status: 200,
                        body: Some(
                            json!({"name":"junction","path":path,"kind":"symlink","readOnly":false}),
                        ),
                        ..Default::default()
                    });
                }
                Some("mkdir" | "rename" | "remove") => {
                    // Simulate a backend whose path syntax and name equivalence differ from Unix.
                    let target = req["destination"].as_str().unwrap_or(path);
                    let name = target.rsplit('/').next().unwrap();
                    let status = if target == "/drives/C" || target.contains("/denied/") {
                        403
                    } else if !target.starts_with("/drives/C/") {
                        501
                    } else if name.eq_ignore_ascii_case("con") || name.ends_with([' ', '.']) {
                        400
                    } else if name.eq_ignore_ascii_case("existing")
                        || matches!(name, "é" | "e\u{301}")
                    {
                        409
                    } else {
                        200
                    };
                    return Ok(Opened {
                        reason: (status == 409).then_some(json!(Conflict::AlreadyExists)),
                        status,
                        body: None,
                        ..Default::default()
                    });
                }
                _ => {}
            }
        }
        let body = match req["op"].as_str() {
            Some("read") => None,
            Some("entries" | "nextEntries") if !self.batches.lock().unwrap().is_empty() => {
                self.batches.lock().unwrap().pop_front()
            }
            Some("entries") => Some(json!({
                "entries":[
                    {"name":"note","path":format!("{path}/note"),"kind":"file","size":0,"readOnly":true},
                    {"name":"unknown","path":format!("{path}/unknown"),"kind":"file","readOnly":true}
                ],
                "incomplete":true
            })),
            Some("stat") => {
                Some(json!({"name":"note","path":path,"kind":"file","size":0,"readOnly":true}))
            }
            Some("mkdir") => {
                Some(json!({"name":"sub","path":path,"kind":"directory","readOnly":false}))
            }
            Some("remove") if path == "/f1/interrupted" => {
                return Ok(Opened {
                    status: 409,
                    changed: true,
                    reason: Some(json!("staging_conflict")),
                    ..Default::default()
                });
            }
            Some("remove") if path == "/f1/added.txt" => {
                *self.committed.lock().unwrap() = false;
                None
            }
            Some("commit") => {
                if let Some((status, reason)) = self.commit_error {
                    return Ok(Opened {
                        status,
                        reason: Some(json!(reason)),
                        body: None,
                        ..Default::default()
                    });
                }
                *self.committed.lock().unwrap() = true;
                return Ok(Opened {
                    status: 200,
                    changed: true,
                    version: Some("saved".into()),
                    ..Default::default()
                });
            }
            Some("list") => {
                let (path, directories) = match req["path"].as_str().unwrap() {
                    "~" | "/" => ("/", json!([{"name":"Reports","mount":"f1"}])),
                    "/f1" => ("/f1", json!([".hidden", REPORTS])),
                    path if path == format!("/f1/{REPORTS}") => (path, json!([])),
                    path => panic!("Unexpected listing: {path}"),
                };
                Some(
                    json!({"path":path,"homePath":"/","directories":directories,"truncated":false}),
                )
            }
            Some("search") if req["path"] == "~" => Some(json!({
                "revision":1,"truncated":false,"mounts":[{"name":"Reports","mount":"f1"}]
            })),
            Some("search") => Some(json!({"revision":1,"truncated":false})),
            Some("directory") => {
                *self.directory_reads.lock().unwrap() += 1;
                let mut entries = vec![json!({"name":"note"}), json!({"name":"n ote"})];
                if *self.committed.lock().unwrap() {
                    entries.push(json!({"name": "added.txt"}));
                }
                Some(json!({"entries":entries, "rules":[], "truncated":false}))
            }
            Some("checkSearch") if *self.deny_search.lock().unwrap() => {
                return Ok(Opened {
                    reason: None,
                    status: 403,
                    body: None,
                    ..Default::default()
                });
            }
            _ => None,
        };
        let created = req["op"] == "mkdir" && path != "/f1/existing";
        let changed = self.status == StatusCode::OK
            && (created || matches!(req["op"].as_str(), Some("rename" | "remove")));
        let version = (req["op"] == "read")
            .then(|| self.version.clone())
            .flatten();
        if !matches!(
            req["op"].as_str(),
            Some("checkSearch" | "directory" | "commit")
        ) {
            *self.request.lock().unwrap() = Some(req);
        }
        Ok(Opened {
            reason: (self.status == StatusCode::CONFLICT).then_some(json!(Conflict::AlreadyExists)),
            status: self.status.as_u16(),
            body,
            version,
            length: self.length,
            created,
            changed,
        })
    }
    fn select_range(&self, range: ByteRange) -> io::Result<i32> {
        *self.selected.lock().unwrap() = Some((range.start, range.length));
        let mut content = self.content.lock().unwrap();
        let data = content.take().unwrap();
        *content = Some(
            data.into_iter()
                .skip(range.start as usize)
                .take(range.length as usize)
                .collect(),
        );
        Ok(200)
    }
    fn read(&self) -> io::Result<Option<Vec<u8>>> {
        Ok(self.content.lock().unwrap().take())
    }
    fn write(&self, data: &[u8]) -> io::Result<i32> {
        self.written.lock().unwrap().extend_from_slice(data);
        self.received.notify_one();
        Ok(200)
    }
    fn open_basis(&self, _index: usize) -> files::Result<Option<std::fs::File>> {
        Ok(None)
    }
}

async fn exchange(docs: &Arc<Documents>, req: &str, expires: u64) -> String {
    let (mut client, server) = tokio::io::duplex(1024);
    let files = docs.clone();
    let serve = http::serve_once(server, move |req, slot| handle(req, slot, files, expires));
    let read = async move {
        client.write_all(req.as_bytes()).await.unwrap();
        client.shutdown().await.unwrap();
        let mut response = String::new();
        client.read_to_string(&mut response).await.unwrap();
        response
    };
    let (result, response) = tokio::join!(serve, read);
    result.unwrap();
    response
}

#[tokio::test]
async fn only_signed_file_routes_reach_the_provider() {
    let docs = Arc::new(Documents::default());
    for (request, deadline, status) in [
        ("GET /v1/fs/list?path=~", 0, "401"),
        ("DELETE /v1/fs/write?path=/f1/note", u64::MAX, "405"),
        ("POST /v1/exec", u64::MAX, "404"),
        ("GET /v1/fs/git/summary?path=~", u64::MAX, "405"),
        ("GET /v1/fs/read?path=relative", u64::MAX, "400"),
        ("GET /v1/fs/read", u64::MAX, "400"),
    ] {
        let result = exchange(&docs, &format!("{request} HTTP/1.1\r\n\r\n"), deadline).await;
        assert!(result.starts_with(&format!("HTTP/1.1 {status}")));
    }
    assert!(docs.request.lock().unwrap().is_none());
    for path in ["", "?path=", "?path=~"] {
        let request = format!("GET /v1/fs/list{path} HTTP/1.1\r\n\r\n");
        let listing = exchange(&docs, &request, u64::MAX).await;
        let (_, body) = listing.split_once("\r\n\r\n").unwrap();
        assert_eq!(
            serde_json::from_str::<Value>(body).unwrap(),
            json!({
                "path": "/", "parentPath": null, "homePath": "/", "truncated": false,
                "directories": [{"name": "Reports", "path": "/f1"}],
            })
        );
        assert_eq!(
            *docs.request.lock().unwrap(),
            Some(json!({"op":"list","path":"~"}))
        );
    }
    let search = exchange(
        &docs,
        "GET /v1/fs/search?workspace=%2Ff1&q=n%20o&limit=7 HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    let (_, body) = search.split_once("\r\n\r\n").unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(body).unwrap(),
        json!({"items":[{"kind":"file","path":"n ote"}],"truncated":false})
    );
    assert_eq!(
        *docs.request.lock().unwrap(),
        Some(json!({"op":"search","path":"/f1"}))
    );
}

#[tokio::test]
async fn changing_query_and_limit_reuses_the_walk_but_rechecks_access() {
    let docs = Arc::new(Documents::default());
    for (params, path) in [("q=n&limit=1", "note"), ("q=n%20o&limit=5", "n ote")] {
        let request = format!("GET /v1/fs/search?workspace=~/f1&{params} HTTP/1.1\r\n\r\n");
        let result = exchange(&docs, &request, u64::MAX).await;
        let (_, body) = result.split_once("\r\n\r\n").unwrap();
        assert_eq!(
            serde_json::from_str::<Value>(body).unwrap(),
            json!({"items":[{"kind":"file","path":path}],"truncated":false})
        );
    }
    *docs.deny_search.lock().unwrap() = true;
    let result = exchange(
        &docs,
        "GET /v1/fs/search?workspace=/f1&q=note HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 403") && !result.contains("note"));
    assert_eq!(*docs.directory_reads.lock().unwrap(), 1);
}

#[tokio::test]
async fn file_changes_refresh_home_and_mounted_search_without_a_grant_change() {
    let docs = Arc::new(Documents::default());
    let queries = [("~", "f1/added.txt"), ("/f1", "added.txt")];
    for (change, present) in [
        (None, false),
        (Some("PUT /v1/fs/write"), true),
        (Some("POST /v1/fs/remove"), false),
    ] {
        if let Some(change) = change {
            let reply = exchange(
                &docs,
                &format!("{change}?path=/f1/added.txt HTTP/1.1\r\nContent-Length: 0\r\n\r\n"),
                u64::MAX,
            )
            .await;
            assert!(reply.starts_with("HTTP/1.1 204"));
        }
        for (workspace, path) in queries {
            let req = format!("GET /v1/fs/search?workspace={workspace}&q=added HTTP/1.1\r\n\r\n");
            let reply = exchange(&docs, &req, u64::MAX).await;
            let body: Value =
                serde_json::from_str(reply.split_once("\r\n\r\n").unwrap().1).unwrap();
            if present {
                assert_eq!(body["items"][0]["path"], path);
            } else {
                assert_eq!(body["items"], json!([]));
            }
        }
    }
}

#[tokio::test]
async fn upload_invalidates_cached_search_and_directory_pages() {
    let docs = Arc::new(Documents::default());
    let search = "GET /v1/fs/search?workspace=/f2/work&q=note HTTP/1.1\r\n\r\n";
    assert!(exchange(&docs, search, u64::MAX).await.contains("note"));
    assert_eq!(*docs.directory_reads.lock().unwrap(), 1);
    let route = "GET /v1/fs/entries?path=~/f2/work&limit=1";
    docs.batches.lock().unwrap().push_back(json!({
        "entries":[
            {"name":"a","path":"~/f2/work/a","kind":"file","readOnly":false},
            {"name":"b","path":"~/f2/work/b","kind":"file","readOnly":false}
        ],"incomplete":false,"directory":"~/f2/work"
    }));
    let first = exchange(&docs, &format!("{route} HTTP/1.1\r\n\r\n"), u64::MAX).await;
    let page: Value = serde_json::from_str(first.split_once("\r\n\r\n").unwrap().1).unwrap();
    let cursor = page["nextCursor"].as_str().unwrap();
    let continuation = format!("{route}&cursor={cursor} HTTP/1.1\r\n\r\n");

    let put = "PUT /v1/fs/write?path=/f1/new HTTP/1.1\r\nContent-Length: 0\r\n\r\n";
    assert!(
        exchange(&docs, put, u64::MAX)
            .await
            .starts_with("HTTP/1.1 204")
    );
    assert!(exchange(&docs, search, u64::MAX).await.contains("note"));
    assert_eq!(*docs.directory_reads.lock().unwrap(), 2);

    docs.batches.lock().unwrap().push_back(json!({
        "entries":[],"incomplete":false,"directory":"~/f2/work"
    }));
    let reply = exchange(&docs, &continuation, u64::MAX).await;
    assert!(reply.contains("stale_cursor"));
}

#[test]
fn android_files_handler_advertises_transfer_and_omits_rename_overwrite() {
    assert!(!JavaObject::supports_feature_name("renameOverwrite"));
    for feature in [
        "stat",
        "entries",
        "mkdir",
        "remove",
        "rename",
        "writeNoOverwrite",
        "writeConditional",
        "fileVersion",
        "mkdirParents",
        "removeRecursive",
        "transfer",
    ] {
        assert!(JavaObject::supports_feature_name(feature), "{feature}");
    }
}

#[tokio::test]
async fn unchanged_operations_keep_search_and_pages_but_partial_changes_retire_both() {
    let docs = Arc::new(Documents::default());
    let search = "GET /v1/fs/search?workspace=/f1&q=note HTTP/1.1\r\n\r\n";
    assert!(exchange(&docs, search, u64::MAX).await.contains("note"));
    let route = "GET /v1/fs/entries?path=/f1&limit=1";
    docs.batches.lock().unwrap().push_back(json!({"entries":[
        {"name":"a","path":"/f1/a","kind":"file","readOnly":false},
        {"name":"b","path":"/f1/b","kind":"file","readOnly":false}
    ],"incomplete":false,"stamp":"v1"}));
    let first = exchange(&docs, &format!("{route} HTTP/1.1\r\n\r\n"), u64::MAX).await;
    let page: Value = serde_json::from_str(first.split_once("\r\n\r\n").unwrap().1).unwrap();
    let cursor = page["nextCursor"].as_str().unwrap();
    let next = format!("{route}&cursor={cursor} HTTP/1.1\r\n\r\n");
    for (change, status, reads) in [
        ("mkdir?path=/f1/existing&parents=true", 200, 1),
        ("remove?path=/drives/C&recursive=true", 403, 1),
        ("remove?path=/f1/interrupted&recursive=true", 409, 2),
    ] {
        let request = format!("POST /v1/fs/{change} HTTP/1.1\r\nContent-Length: 0\r\n\r\n");
        assert!(
            exchange(&docs, &request, u64::MAX)
                .await
                .starts_with(&format!("HTTP/1.1 {status}"))
        );
        assert!(exchange(&docs, search, u64::MAX).await.contains("note"));
        assert_eq!(*docs.directory_reads.lock().unwrap(), reads);
        if reads == 1 {
            docs.batches
                .lock()
                .unwrap()
                .push_back(json!({"entries":[],"incomplete":false,"stamp":"v1"}));
            assert!(exchange(&docs, &next, u64::MAX).await.contains("/f1/b"));
        } else {
            // The refreshed provider listing has different names.
            assert!(
                exchange(&docs, &next, u64::MAX)
                    .await
                    .contains("stale_cursor")
            );
        }
    }
}

#[tokio::test]
async fn unknown_length_reads_stream_to_eof_without_advertising_ranges() {
    let docs = Arc::new(Documents {
        content: Mutex::new(Some(b"hello".to_vec())),
        ..Default::default()
    });
    let result = exchange(
        &docs,
        "GET /v1/fs/read?path=/f1/note HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 200"));
    assert!(result.contains("Transfer-Encoding: chunked"));
    assert!(!result.contains("Accept-Ranges:"));
    assert!(result.ends_with("\r\n\r\n5\r\nhello\r\n0\r\n\r\n"));

    assert!(!result.to_ascii_lowercase().contains("x-okou-file-version:"));
    let unsupported = Arc::new(Documents::default());
    let conditional = exchange(
        &unsupported,
        "GET /v1/fs/read?path=/f1/note&expectedVersion=v1 HTTP/1.1\r\nRange: bytes=-2\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(conditional.starts_with("HTTP/1.1 501"), "{conditional}");
    let result = exchange(
        &unsupported,
        "GET /v1/fs/read?path=/f1/note HTTP/1.1\r\nRange: bytes=-2\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 416"));
    assert!(!result.contains("Content-Range:"));
    assert!(unsupported.selected.lock().unwrap().is_none());
    assert!(result.ends_with("\r\n\r\n"));
}

#[tokio::test]
async fn known_length_reads_advertise_ranges_and_stream_the_selected_bytes() {
    let full = Arc::new(Documents {
        length: Some(5),
        content: Mutex::new(Some(b"abcde".to_vec())),
        ..Default::default()
    });
    let result = exchange(
        &full,
        "GET /v1/fs/read?path=/f1/note HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 200") && result.ends_with("\r\n\r\nabcde"));
    assert!(result.contains("Accept-Ranges: bytes"));
    assert!(result.contains("Content-Length: 5"));

    let docs = Arc::new(Documents {
        length: Some(5),
        content: Mutex::new(Some(b"abcde".to_vec())),
        ..Default::default()
    });
    let result = exchange(
        &docs,
        "GET /v1/fs/read?path=/f1/note HTTP/1.1\r\nRange: bytes=1-3\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 206") && result.ends_with("\r\n\r\nbcd"));
    assert!(result.contains("Accept-Ranges: bytes"));
    assert!(result.contains("Content-Length: 3"));
    assert!(result.contains("Content-Range: bytes 1-3/5"));
    assert_eq!(
        *docs.request.lock().unwrap(),
        Some(json!({"op":"read","path":"/f1/note"}))
    );
    assert_eq!(*docs.selected.lock().unwrap(), Some((1, 3)));
}

#[tokio::test]
async fn local_read_versions_reach_the_commit_and_preserve_conflict_reasons() {
    let version = "android-saf-v1";
    let docs = Arc::new(Documents {
        version: Some(version.into()),
        length: Some(3),
        content: Mutex::new(Some(b"abc".to_vec())),
        ..Default::default()
    });
    let read = exchange(
        &docs,
        "GET /v1/fs/read?path=/f1/a HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    let header_version = read
        .lines()
        .find_map(|line| {
            let (name, value) = line.split_once(": ")?;
            name.eq_ignore_ascii_case("x-okou-file-version")
                .then_some(value)
        })
        .unwrap();
    assert_eq!(header_version, version);

    let matched = Arc::new(Documents {
        version: Some(version.into()),
        length: Some(3),
        content: Mutex::new(Some(b"abc".to_vec())),
        ..Default::default()
    });
    let conditional_ok = exchange(
        &matched,
        &format!("GET /v1/fs/read?path=/f1/a&expectedVersion={version} HTTP/1.1\r\n\r\n"),
        u64::MAX,
    )
    .await;
    assert!(
        conditional_ok.starts_with("HTTP/1.1 200 ") && conditional_ok.ends_with("\r\n\r\nabc"),
        "{conditional_ok}"
    );

    let stale_read = exchange(
        &matched,
        "GET /v1/fs/read?path=/f1/a&expectedVersion=stale HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(
        stale_read.starts_with("HTTP/1.1 412 ") && stale_read.contains("version_mismatch"),
        "{stale_read}"
    );

    let request = format!(
        "PUT /v1/fs/write?path=/f1/a&expectedVersion={version} HTTP/1.1\r\nContent-Length: 0\r\n\r\n"
    );
    let saved = exchange(&docs, &request, u64::MAX).await;
    assert!(saved.starts_with("HTTP/1.1 204 "), "{saved}");
    assert!(
        saved
            .to_ascii_lowercase()
            .contains("x-okou-file-version: saved\r\n")
    );
    for (query, header, status, reason, expected, wire) in [
        (
            format!("&expectedVersion={version}"),
            "",
            412,
            Conflict::VersionMismatch,
            412,
            json!({"op":"write","path":"/f1/a","overwrite":true,"expectedVersion":version}),
        ),
        (
            String::new(),
            "If-None-Match: *\r\n",
            409,
            Conflict::AlreadyExists,
            412,
            json!({"op":"write","path":"/f1/a","overwrite":false}),
        ),
        (
            String::new(),
            "If-None-Match: *\r\n",
            409,
            Conflict::AmbiguousName,
            409,
            json!({"op":"write","path":"/f1/a","overwrite":false}),
        ),
    ] {
        let docs = Arc::new(Documents {
            commit_error: Some((status, reason)),
            ..Default::default()
        });
        let req = format!(
            "PUT /v1/fs/write?path=/f1/a{query} HTTP/1.1\r\n{header}Content-Length: 3\r\n\r\nnew"
        );
        let reply = exchange(&docs, &req, u64::MAX).await;
        assert!(
            reply.starts_with(&format!("HTTP/1.1 {expected} ")),
            "{reply}"
        );
        let body: Value = serde_json::from_str(reply.split_once("\r\n\r\n").unwrap().1).unwrap();
        assert_eq!(body["error"]["reason"], json!(reason));
        assert_eq!(docs.request.lock().unwrap().as_ref(), Some(&wire));
        assert!(!*docs.committed.lock().unwrap());
    }
}

#[tokio::test]
async fn removing_access_interrupts_a_stalled_put_without_waiting_for_another_chunk() {
    let docs = Arc::new(Documents::default());
    let files = docs.clone();
    let (mut peer, stream) = tokio::io::duplex(1024);
    let job = Job::register();
    let id = job.id;
    let serve = http::serve_once(stream, move |req, slot| handle(req, slot, files, u64::MAX));
    let task = tokio::spawn(job.run(serve));
    peer.write_all(b"PUT /v1/fs/write?path=/f1/note HTTP/1.1\r\nContent-Length: 6\r\n\r\nabc")
        .await
        .unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        docs.received.notified().await;
        crate::bridge::cancel(id);
        assert!(task.await.unwrap().is_none());
    })
    .await
    .unwrap();
    assert_eq!(*docs.written.lock().unwrap(), b"abc");
    assert!(!*docs.committed.lock().unwrap());
    assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
}

#[tokio::test]
async fn put_commits_only_a_complete_authorized_body_including_zero_bytes() {
    let prefix = "PUT /v1/fs/write?path=/f1/note HTTP/1.1\r\n";
    let request =
        format!("{prefix}Transfer-Encoding: chunked\r\n\r\n2\r\nab\r\n1\r\nc\r\n0\r\n\r\n");
    let denied = Arc::new(Documents {
        status: StatusCode::FORBIDDEN,
        ..Default::default()
    });
    let reply = exchange(&denied, &request, u64::MAX).await;
    assert!(reply.starts_with("HTTP/1.1 403") && reply.contains("permission_denied"));
    assert!(denied.written.lock().unwrap().is_empty());
    assert!(!*denied.committed.lock().unwrap());

    for (raw, expected) in [
        (request, "abc"),
        (format!("{prefix}Content-Length: 0\r\n\r\n"), ""),
    ] {
        let docs = Arc::new(Documents::default());
        let reply = exchange(&docs, &raw, u64::MAX).await;
        assert!(reply.starts_with("HTTP/1.1 204"));
        assert_eq!(*docs.written.lock().unwrap(), expected.as_bytes());
        assert!(*docs.committed.lock().unwrap());
    }
}

#[tokio::test]
async fn shared_request_contract_preserves_the_last_committed_document() {
    let docs = Arc::new(Documents::default());
    let home = exchange(&docs, "GET /v1/fs/list?path=~ HTTP/1.1\r\n\r\n", u64::MAX).await;
    let listing: Value = serde_json::from_str(home.split_once("\r\n\r\n").unwrap().1).unwrap();
    let root = listing["directories"][0]["path"].as_str().unwrap();
    let mut saved = b"previous".to_vec();
    let reports = format!("/f1/{REPORTS}");
    check_file_contract("/", root, async |request| {
        let docs = Arc::new(Documents {
            length: Some(saved.len() as u64),
            content: Mutex::new(Some(saved.clone())),
            ..Default::default()
        });
        let response = exchange(&docs, &request, u64::MAX).await;
        if let Some(op) = docs.request.lock().unwrap().as_ref() {
            match op["op"].as_str().unwrap() {
                "search" => assert_eq!(op["path"], reports),
                "read" | "write" => assert_eq!(op["path"], format!("{reports}/note")),
                "list" => {}
                _ => panic!("Unexpected provider operation: {op}"),
            }
        }
        if *docs.committed.lock().unwrap() {
            saved = docs.written.lock().unwrap().clone();
        }
        response
    })
    .await
    .unwrap();
    assert_eq!(saved, b"hello");
}

#[tokio::test]
async fn wire_addresses_reach_the_provider_without_native_path_expansion() {
    let docs = Arc::new(Documents::default());
    let request = "GET /v1/fs/search?workspace=%2Fdrives%2FC%2FUsers%2FAda%20L&q=report&limit=999 HTTP/1.1\r\n\r\n";
    let response = exchange(&docs, request, u64::MAX).await;
    assert!(response.starts_with("HTTP/1.1 200"));
    assert_eq!(
        *docs.request.lock().unwrap(),
        Some(json!({
            "op":"search","path":"/drives/C/Users/Ada L"
        }))
    );
}

#[tokio::test]
async fn provider_metadata_keeps_incomplete_zero_and_unknown_distinct() {
    let docs = Arc::new(Documents::default());
    let page = exchange(
        &docs,
        "GET /v1/fs/entries?path=/f1 HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    let body: Value = serde_json::from_str(page.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert_eq!(body["incomplete"], true);
    assert!(body["nextCursor"].is_null());
    assert_eq!(body["entries"][0]["size"], 0);
    assert_eq!(body["entries"][1]["size"], Value::Null);
    assert_eq!(body["entries"][1]["readOnly"], true);
    let stat = exchange(
        &docs,
        "GET /v1/fs/stat?path=/f1/note HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(stat.contains("\"size\":0"));
    let denied = Arc::new(Documents {
        status: StatusCode::FORBIDDEN,
        ..Default::default()
    });
    let page = exchange(
        &denied,
        "GET /v1/fs/entries?path=/f1 HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(page.starts_with("HTTP/1.1 403"));
    assert!(!page.contains("note"));
}

#[tokio::test]
async fn cached_entries_still_require_provider_approval_for_each_page() {
    let mut docs = Arc::new(Documents::default());
    let root = "GET /v1/fs/entries?path=/f1&limit=1";
    *docs.batches.lock().unwrap() = [
        json!({"entries":[
            {"name":"a","path":"/f1/a","kind":"file","readOnly":false},
            {"name":"b","path":"/f1/b","kind":"file","readOnly":false}
        ],"incomplete":false,"stamp":"v1"}),
        json!({"entries":[],"incomplete":false,"stamp":"v1"}),
    ]
    .into();
    let first = exchange(&docs, &format!("{root} HTTP/1.1\r\n\r\n"), u64::MAX).await;
    let page: Value = serde_json::from_str(first.split_once("\r\n\r\n").unwrap().1).unwrap();
    let cursor = page["nextCursor"].as_str().unwrap();
    let next = format!("{root}&cursor={cursor} HTTP/1.1\r\n\r\n");
    let second = exchange(&docs, &next, u64::MAX).await;
    assert_eq!(
        docs.request.lock().unwrap().as_ref().unwrap()["cached"],
        "v1"
    );
    assert!(second.contains("/f1/b"));
    Arc::get_mut(&mut docs).unwrap().status = StatusCode::FORBIDDEN;
    let denied = exchange(&docs, &next, u64::MAX).await;
    assert!(denied.starts_with("HTTP/1.1 403"));
    assert!(!denied.contains("/f1/b"));
}

#[tokio::test]
async fn unstamped_next_cursor_is_bound_to_one_authorized_scan() {
    let mut docs = Arc::new(Documents::default());
    let route = "GET /v1/fs/entries?path=/f1&limit=1";
    let first = format!("{route} HTTP/1.1\r\n\r\n");
    let row = |name: &str, kind: &str| {
        json!({"name":name,"path":format!("/f1/{name}"),"kind":kind,
            "size":null,"modifiedAt":null,"readOnly":true})
    };
    let a = row("a", "file");
    let b = row("b", "file");
    let batch = |entries: Value, directory: &str| json!({"entries":entries,"directory":directory,"incomplete":false});
    let original = batch(json!([a, b]), "folder");
    let body = |reply: &str| {
        serde_json::from_str::<Value>(reply.split_once("\r\n\r\n").unwrap().1).unwrap()
    };
    let next = |page: &Value| {
        format!(
            "{route}&cursor={} HTTP/1.1\r\n\r\n",
            page["nextCursor"].as_str().unwrap()
        )
    };
    for changed in [
        json!([a, b, row("c", "file")]),
        json!([a]),
        json!([a, row("c", "file")]),
        json!([a, row("b", "directory")]),
    ] {
        docs.batches.lock().unwrap().extend([
            original.clone(),
            batch(json!([]), "folder"),
            batch(changed.clone(), "folder"),
        ]);
        let page = body(&exchange(&docs, &first, u64::MAX).await);
        assert_eq!(
            page,
            json!({"entries":[a],"nextCursor":page["nextCursor"],"incomplete":false})
        );
        let saved = body(&exchange(&docs, &next(&page), u64::MAX).await);
        assert_eq!(
            saved,
            json!({"entries":[b],"nextCursor":null,"incomplete":false})
        );
        assert_eq!(
            docs.request.lock().unwrap().as_ref().unwrap()["snapshot"],
            true
        );
        let refresh = "GET /v1/fs/entries?path=/f1 HTTP/1.1\r\n\r\n";
        assert_eq!(
            body(&exchange(&docs, refresh, u64::MAX).await)["entries"],
            changed
        );
    }
    // A different directory at the same path and a new scan of the same
    // directory must both reject the previous snapshot, even with equal names.
    docs.batches.lock().unwrap().extend([
        original.clone(),
        batch(json!([]), "other"),
        original,
        batch(json!([]), "folder"),
    ]);
    let page = body(&exchange(&docs, &first, u64::MAX).await);
    let stale = exchange(&docs, &next(&page), u64::MAX).await;
    assert!(stale.starts_with("HTTP/1.1 409"));
    assert_eq!(body(&stale)["error"]["reason"], "stale_cursor");
    let fresh = body(&exchange(&docs, &first, u64::MAX).await);
    assert!(
        exchange(&docs, &next(&page), u64::MAX)
            .await
            .starts_with("HTTP/1.1 409")
    );
    Arc::get_mut(&mut docs).unwrap().status = StatusCode::FORBIDDEN;
    let denied = exchange(&docs, &next(&fresh), u64::MAX).await;
    assert!(denied.starts_with("HTTP/1.1 403"));
    assert!(!denied.contains("/f1/b"));
}

#[tokio::test]
async fn provider_pages_check_late_duplicates_and_validate_structure_on_rescan() {
    let docs = Arc::new(Documents::default());
    let row = |name: &str, size: u64, modified: i64| {
        json!({"name":name, "path":format!("/f1/{name}"), "kind":"file",
            "readOnly":false, "size":size, "modifiedAt":modified})
    };
    let batches = |size, time, last: &str, directory: Option<&str>| {
        *docs.batches.lock().unwrap() = [
            json!({"entries":[row("a",1,1),row("b",size,time)],"more":true,"incomplete":false}),
            json!({"entries":[row(last,1,1),row("a",2,2)],"incomplete":false,"directory":directory}),
        ]
        .into();
    };
    let route = "GET /v1/fs/entries?path=/f1&limit=1";
    let body = |reply: &str| {
        serde_json::from_str::<Value>(reply.split_once("\r\n\r\n").unwrap().1).unwrap()
    };
    *docs.batches.lock().unwrap() = [
        json!({"entries":[row("unverified",1,1)],"more":true,"incomplete":false}),
        json!({"entries":[],"incomplete":true,"discard":true}),
    ]
    .into();
    let partial = body(&exchange(&docs, &format!("{route} HTTP/1.1\r\n\r\n"), u64::MAX).await);
    assert_eq!(
        partial,
        json!({"entries":[],"nextCursor":null,"incomplete":true})
    );
    batches(0, 0, "c", Some("folder"));
    let first = body(&exchange(&docs, &format!("{route} HTTP/1.1\r\n\r\n"), u64::MAX).await);
    assert_eq!(first["entries"][0]["name"], "b");
    assert_eq!(first["incomplete"], true);
    docs.batches
        .lock()
        .unwrap()
        .push_back(json!({"entries":[],"incomplete":false,"directory":"folder"}));
    let next = format!(
        "{route}&cursor={} HTTP/1.1\r\n\r\n",
        first["nextCursor"].as_str().unwrap()
    );
    let saved = body(&exchange(&docs, &next, u64::MAX).await);
    assert_eq!(saved["entries"][0]["name"], "c");
    assert_eq!(saved["incomplete"], true);
    assert_eq!(saved["nextCursor"], Value::Null);
    // Listings without a directory identity must still scan each page.
    batches(0, 0, "c", None);
    let first = body(&exchange(&docs, &format!("{route} HTTP/1.1\r\n\r\n"), u64::MAX).await);
    let next = format!(
        "{route}&cursor={} HTTP/1.1\r\n\r\n",
        first["nextCursor"].as_str().unwrap()
    );
    for (size, time) in [(1, 0), (0, 1)] {
        batches(size, time, "c", None);
        let second = body(&exchange(&docs, &next, u64::MAX).await);
        assert_eq!(second["entries"][0]["name"], "c");
        assert_eq!(second["incomplete"], true);
        assert_eq!(second["nextCursor"], Value::Null);
    }
    batches(0, 0, "renamed", None);
    assert!(
        exchange(&docs, &next, u64::MAX)
            .await
            .starts_with("HTTP/1.1 409")
    );
}

#[tokio::test]
async fn provider_failure_keeps_both_the_reason_and_partial_progress() {
    let docs = Arc::new(Documents::default());
    let result = exchange(&docs,"POST /v1/fs/remove?path=/f1/interrupted&recursive=true HTTP/1.1\r\nContent-Length: 0\r\n\r\n",u64::MAX).await;
    assert!(result.starts_with("HTTP/1.1 409"), "{result}");
    let body: Value = serde_json::from_str(result.split_once("\r\n\r\n").unwrap().1).unwrap();
    assert_eq!(body["error"]["reason"], "staging_conflict");
    assert_eq!(body["error"]["partial"], true);
}

#[tokio::test]
async fn mutations_forward_both_paths_and_keep_provider_status() {
    for (route, op, expected) in [
        (
            "POST /v1/fs/mkdir?path=/f1/sub",
            json!({"op":"mkdir","path":"/f1/sub","parents":false}),
            201,
        ),
        (
            "POST /v1/fs/rename?source=/f1/a&destination=/f1/sub/b",
            json!({"op":"rename","source":"/f1/a","destination":"/f1/sub/b","overwrite":false}),
            204,
        ),
        (
            "POST /v1/fs/remove?path=/f1/a",
            json!({"op":"remove","path":"/f1/a","recursive":false}),
            204,
        ),
        (
            "POST /v1/fs/remove?path=/f1/a&recursive=true",
            json!({"op":"remove","path":"/f1/a","recursive":true}),
            204,
        ),
        (
            "POST /v1/fs/mkdir?path=/f1/existing&parents=true",
            json!({"op":"mkdir","path":"/f1/existing","parents":true}),
            200,
        ),
        (
            "POST /v1/fs/mkdir?path=/f1/sub&parents=true",
            json!({"op":"mkdir","path":"/f1/sub","parents":true}),
            201,
        ),
        (
            "POST /v1/fs/rename?source=/f1/a&destination=/f2/b&overwrite=true",
            json!({"op":"rename","source":"/f1/a","destination":"/f2/b","overwrite":true}),
            204,
        ),
        (
            "PUT /v1/fs/write?path=/f1/a&overwrite=false",
            json!({"op":"write","path":"/f1/a","overwrite":false}),
            204,
        ),
    ] {
        for status in [200, 403, 404, 409, 501, 507] {
            let docs = Arc::new(Documents {
                status: StatusCode::from_u16(status).unwrap(),
                ..Default::default()
            });
            let reply = exchange(
                &docs,
                &format!("{route} HTTP/1.1\r\nContent-Length: 0\r\n\r\n"),
                u64::MAX,
            )
            .await;
            let code = if status == 200 { expected } else { status };
            assert!(reply.starts_with(&format!("HTTP/1.1 {code} ")), "{reply}");
            assert_eq!(docs.request.lock().unwrap().as_ref(), Some(&op));
        }
    }
}

#[tokio::test]
async fn drive_and_component_rules_belong_to_the_storage_provider() {
    let docs = Arc::new(Documents::default());
    let response = exchange(
        &docs,
        "GET /v1/fs/stat?path=/drives/C/junction HTTP/1.1\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(response.contains("\"kind\":\"symlink\""));
    for (query, status) in [
        ("remove?path=/drives/C", 403),
        ("mkdir?path=/drives/C/CON", 400),
        ("mkdir?path=/drives/C/name%20", 400),
        ("mkdir?path=/drives/C/name.", 400),
        (
            "rename?source=/drives/C/a&destination=/drives/C/EXISTING",
            409,
        ),
        (
            "rename?source=/drives/C/a&destination=/drives/C/%C3%A9",
            409,
        ),
        (
            "rename?source=/drives/C/a&destination=/drives/C/e%CC%81",
            409,
        ),
        (
            "rename?source=/drives/C/a&destination=/drives/C/denied/a",
            403,
        ),
        ("rename?source=/drives/C/a&destination=/drives/D/a", 501),
    ] {
        let request = format!("POST /v1/fs/{query} HTTP/1.1\r\n\r\n");
        let reply = exchange(&docs, &request, u64::MAX).await;
        assert!(
            reply.starts_with(&format!("HTTP/1.1 {status} ")),
            "{query}: {reply}"
        );
    }
    assert!(docs.written.lock().unwrap().is_empty());
}
