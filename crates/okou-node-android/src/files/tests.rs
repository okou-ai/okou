use super::*;
use std::sync::Mutex;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

#[derive(Default)]
struct Documents {
    request: Mutex<Option<Value>>,
    written: Mutex<Vec<u8>>,
    received: tokio::sync::Notify,
    committed: Mutex<bool>,
    content: Mutex<Option<Vec<u8>>>,
    status: StatusCode,
    length: Option<u64>,
    range: Option<&'static str>,
}

impl Operation for Documents {
    fn begin(&self, req: Value) -> io::Result<Opened> {
        let body = match req["op"].as_str() {
            Some("list") => Some(
                json!({"path":"/","homePath":"/","parentPath":null,"directories":[{"name":"Reports","path":"/f1"}],"truncated":false}),
            ),
            Some("search") => {
                Some(json!({"items":[{"path":"note","kind":"file"}],"truncated":false}))
            }
            _ => None,
        };
        *self.request.lock().unwrap() = Some(req);
        Ok(Opened {
            status: self.status.as_u16(),
            body,
            length: self.length,
            range: self.range.map(String::from),
        })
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
        ("DELETE /v1/fs/write?path=/f1/note", u64::MAX, "400"),
        ("POST /v1/exec", u64::MAX, "400"),
        ("GET /v1/fs/read", u64::MAX, "400"),
    ] {
        let result = exchange(&docs, &format!("{request} HTTP/1.1\r\n\r\n"), deadline).await;
        assert!(result.starts_with(&format!("HTTP/1.1 {status}")));
    }
    assert!(docs.request.lock().unwrap().is_none());
    for path in ["", "?path=", "?path=~"] {
        let request = format!("GET /v1/fs/list{path} HTTP/1.1\r\n\r\n");
        let listing = exchange(&docs, &request, u64::MAX).await;
        assert!(listing.contains(r#""directories":[{"name":"Reports","path":"/f1"}]"#));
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
    assert!(search.contains(r#""kind":"file""#));
    assert_eq!(
        *docs.request.lock().unwrap(),
        Some(json!({"op":"search","path":"/f1","q":"n o","limit":7}))
    );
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

    let unsupported = Arc::new(Documents {
        status: StatusCode::RANGE_NOT_SATISFIABLE,
        ..Default::default()
    });
    let result = exchange(
        &unsupported,
        "GET /v1/fs/read?path=/f1/note HTTP/1.1\r\nRange: bytes=-2\r\n\r\n",
        u64::MAX,
    )
    .await;
    assert!(result.starts_with("HTTP/1.1 416"));
    assert!(!result.contains("Content-Range:"));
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
        status: StatusCode::PARTIAL_CONTENT,
        length: Some(3),
        range: Some("bytes 1-3/5"),
        content: Mutex::new(Some(b"bcd".to_vec())),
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
        Some(json!({"op":"read","path":"/f1/note","range":"bytes=1-3"}))
    );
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
