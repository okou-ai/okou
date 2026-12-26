use super::*;
use std::sync::Mutex;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[derive(Default)]
struct Documents {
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
    selected: Mutex<Option<(u64, u64)>>,
}

impl Operation for Documents {
    fn index(&self) -> &ProviderIndex {
        self.index.get_or_init(|| ProviderIndex::new(2))
    }

    fn begin(&self, req: Value) -> io::Result<Opened> {
        let body = match req["op"].as_str() {
            Some("list") => {
                let (path, directories) = match req["path"].as_str().unwrap() {
                    "~" | "/" => ("/", json!([{"name":"Reports","mount":"f1"}])),
                    "/f1" => ("/f1", json!([".hidden", "Reports"])),
                    "/f1/Reports" => ("/f1/Reports", json!([])),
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
                    status: 403,
                    body: None,
                    length: None,
                });
            }
            _ => None,
        };
        if !matches!(req["op"].as_str(), Some("checkSearch" | "directory")) {
            *self.request.lock().unwrap() = Some(req);
        }
        Ok(Opened {
            status: self.status.as_u16(),
            body,
            length: self.length,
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
    fn write(&self, data: Option<&[u8]>) -> io::Result<i32> {
        if let Some(data) = data {
            self.written.lock().unwrap().extend_from_slice(data);
            self.received.notify_one();
            Ok(200)
        } else {
            *self.committed.lock().unwrap() = true;
            Ok(204)
        }
    }
}

async fn exchange(docs: &Arc<Documents>, req: &str, expires: u64) -> String {
    let (mut client, server) = tokio::io::duplex(1024);
    let files = docs.clone();
    let serve = http::serve_once(server, move |req, _| handle(req, files, expires));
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
async fn committed_upload_refreshes_both_virtual_home_and_mounted_search() {
    let docs = Arc::new(Documents::default());
    let queries = [("~", "f1/added.txt"), ("/f1", "added.txt")];
    for committed in [false, true] {
        if committed {
            let reply = exchange(
                &docs,
                "PUT /v1/fs/write?path=/f1/added.txt HTTP/1.1\r\nContent-Length: 0\r\n\r\n",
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
            if committed {
                assert_eq!(body["items"][0]["path"], path);
            } else {
                assert_eq!(body["items"], json!([]));
            }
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

    let unsupported = Arc::new(Documents::default());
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
async fn removing_access_interrupts_a_stalled_put_without_waiting_for_another_chunk() {
    let docs = Arc::new(Documents::default());
    let files = docs.clone();
    let (mut peer, stream) = tokio::io::duplex(1024);
    let job = Job::register();
    let id = job.id;
    let serve = http::serve_once(stream, move |req, _| handle(req, files, u64::MAX));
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
    #[derive(serde::Deserialize)]
    struct Case {
        request: String,
        status: u16,
        json: Option<Value>,
        error: Option<String>,
        #[serde(default)]
        contains: Vec<String>,
    }
    let path = concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../fixtures/node-tunnel/fs-requests.json"
    );
    let docs = Arc::new(Documents::default());
    let home = exchange(&docs, "GET /v1/fs/list?path=~ HTTP/1.1\r\n\r\n", u64::MAX).await;
    let listing: Value = serde_json::from_str(home.split_once("\r\n\r\n").unwrap().1).unwrap();
    let root = listing["directories"][0]["path"].as_str().unwrap();
    let fixture = std::fs::read_to_string(path)
        .unwrap()
        .replace("{home}", "/")
        .replace("{root}", root);
    let cases: Vec<Case> = serde_json::from_str(&fixture).unwrap();
    let mut saved = b"previous".to_vec();
    let mut child = String::new();
    let mut file = String::new();
    for case in cases {
        let docs = Arc::new(Documents {
            length: Some(saved.len() as u64),
            content: Mutex::new(Some(saved.clone())),
            ..Default::default()
        });
        let request = case
            .request
            .replace("{child}", &child)
            .replace("{file}", &file);
        let response = exchange(&docs, &request, u64::MAX).await;
        assert!(
            response.starts_with(&format!("HTTP/1.1 {}", case.status)),
            "{request}: {response}"
        );
        let (_, body) = response.split_once("\r\n\r\n").unwrap();
        if let Some(expected) = case.json {
            let actual: Value = serde_json::from_str(body).unwrap();
            assert_eq!(actual, expected, "{request}");
            if let Some(path) = actual["directories"][0]["path"].as_str() {
                child = path.to_owned();
            }
            if let Some(path) = actual["items"][0]["path"].as_str() {
                file = format!("{child}/{path}");
            }
        }
        if let Some(code) = case.error {
            assert_eq!(
                serde_json::from_str::<Value>(body).unwrap()["error"]["code"],
                code,
                "{request}"
            );
        }
        for expected in case.contains {
            assert!(
                response.contains(&expected),
                "{request}: expected {expected} in {response}"
            );
        }
        if let Some(op) = docs.request.lock().unwrap().as_ref() {
            match op["op"].as_str().unwrap() {
                "search" => assert_eq!(op["path"], "/f1/Reports"),
                "read" | "write" => assert_eq!(op["path"], "/f1/Reports/note"),
                "list" => {}
                _ => panic!("Unexpected provider operation: {op}"),
            }
        }
        if *docs.committed.lock().unwrap() {
            saved = docs.written.lock().unwrap().clone();
        }
    }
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
