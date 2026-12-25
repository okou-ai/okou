//! Android supplies one cancellable SAF operation per authorized V3 stream.
//! Keep HTTP parsing and flow control in the existing node HTTP server.
#[cfg(test)]
mod tests;

use std::{io, sync::Arc};

use crate::bridge::Job;
use futures_util::future::BoxFuture;
use hyper::{Method, StatusCode, header};
use jni::{
    Env, JValue, JavaVM,
    errors::Result as JniResult,
    jni_sig, jni_str,
    objects::{Global, JByteArray, JObject},
};
use okou_node::node::{
    embedded::{Files, Handlers},
    http::{self, Request, Response, ResponseBody},
    iroh::stream::IrohBiStream,
    ticket::now_unix,
};
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::{sync::mpsc, task::spawn_blocking};

pub(crate) fn handlers(env: &mut Env, owner: JObject) -> JniResult<Handlers> {
    let mut handlers = Handlers::default();
    if !owner.is_null() {
        handlers.files = Some(Box::new(JavaObject {
            vm: env.get_java_vm()?,
            object: env.new_global_ref(owner)?,
        }));
    }
    Ok(handlers)
}

struct JavaObject {
    vm: JavaVM,
    object: Global<JObject<'static>>,
}

impl Files for JavaObject {
    fn serve(
        &self,
        stream: IrohBiStream,
        access_deadline: Option<u64>,
    ) -> BoxFuture<'_, io::Result<()>> {
        Box::pin(async move {
            let expires = access_deadline.unwrap_or(u64::MAX);
            let job = Job::register();
            // Allocation only. The ContentResolver is never called from an iroh worker.
            let object = self
                .vm
                .attach_current_thread_for_scope(|env| -> JniResult<_> {
                    let local = env
                        .call_method(
                            &self.object,
                            jni_str!("request"),
                            jni_sig!("(JJ)Ljava/lang/Object;"),
                            &[
                                JValue::Long(i64::try_from(expires).unwrap_or(i64::MAX)),
                                JValue::Long(job.id),
                            ],
                        )?
                        .l()?;
                    env.new_global_ref(local)
                })
                .map_err(io::Error::other)?;
            let request = Arc::new(JavaObject {
                vm: self.vm.clone(),
                object,
            });
            let _lifetime = CancelOnDrop(request.clone());
            // A local revocation can arrive while the peer sends no body or reads no reply.
            let serve = http::serve_once(stream, move |req, _| handle(req, request, expires));
            job.run(serve).await.unwrap_or(Ok(()))
        })
    }
}

struct CancelOnDrop(Arc<JavaObject>);

impl Drop for CancelOnDrop {
    fn drop(&mut self) {
        // Revoke immediately, including while a provider query or read is blocked.
        let file = &self.0;
        let _ = file
            .vm
            .attach_current_thread_for_scope(|env| -> JniResult<()> {
                env.call_method(&file.object, jni_str!("cancel"), jni_sig!("()V"), &[])?;
                Ok(())
            });
    }
}

#[derive(Deserialize)]
struct Opened {
    status: u16,
    body: Option<Value>,
    length: Option<u64>,
    range: Option<String>,
}

trait Operation: Send + Sync + 'static {
    fn begin(&self, request: Value) -> io::Result<Opened>;
    fn read(&self) -> io::Result<Option<Vec<u8>>>;
    // None is sent only after a correctly framed, complete request body.
    fn write(&self, data: Option<&[u8]>) -> io::Result<i32>;
}

impl Operation for JavaObject {
    fn begin(&self, request: Value) -> io::Result<Opened> {
        let bytes = self
            .vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                let arg = env.byte_array_from_slice(request.to_string().as_bytes())?;
                let result = env
                    .call_method(
                        &self.object,
                        jni_str!("begin"),
                        jni_sig!("([B)[B"),
                        &[JValue::Object(&arg)],
                    )?
                    .l()?;
                let bytes = JByteArray::cast_local(env, result)?;
                env.convert_byte_array(bytes)
            })
            .map_err(io::Error::other)?;
        Ok(serde_json::from_slice(&bytes)?)
    }

    fn read(&self) -> io::Result<Option<Vec<u8>>> {
        self.vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                let data = env
                    .call_method(&self.object, jni_str!("read"), jni_sig!("()[B"), &[])?
                    .l()?;
                if data.is_null() {
                    return Ok(None);
                }
                let bytes = JByteArray::cast_local(env, data)?;
                env.convert_byte_array(bytes).map(Some)
            })
            .map_err(io::Error::other)
    }

    fn write(&self, data: Option<&[u8]>) -> io::Result<i32> {
        self.vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                let bytes = match data {
                    Some(data) => JObject::from(env.byte_array_from_slice(data)?),
                    None => JObject::null(),
                };
                env.call_method(
                    &self.object,
                    jni_str!("write"),
                    jni_sig!("([B)I"),
                    &[JValue::Object(&bytes)],
                )?
                .i()
            })
            .map_err(io::Error::other)
    }
}

fn error(status: i32) -> Response {
    let (s, code, message) = match status {
        400 => (
            StatusCode::BAD_REQUEST,
            "bad_request",
            "Invalid file request",
        ),
        403 => (
            StatusCode::FORBIDDEN,
            "permission_denied",
            "Permission denied",
        ),
        404 => (StatusCode::NOT_FOUND, "not_found", "File does not exist"),
        409 => (StatusCode::CONFLICT, "conflict", "Ambiguous document name"),
        _ => (
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal",
            "Storage unavailable",
        ),
    };
    http::error_response(s, code, message)
}

async fn handle(req: Request, operation: Arc<impl Operation>, expires: u64) -> Response {
    if now_unix() >= expires {
        return http::error_response(StatusCode::UNAUTHORIZED, "unauthorized", "Access expired");
    }
    let uri = req.uri();
    let path = http::query_param(uri, "path");
    let request = match (req.method(), uri.path()) {
        (&Method::GET, "/v1/fs/list") => {
            json!({"op":"list","path":path.filter(|p| !p.trim().is_empty()).unwrap_or_else(||"~".into())})
        }
        (&Method::GET, "/v1/fs/search") => json!({
            "op":"search","path":http::query_param(uri,"workspace"),
            "q":http::query_param(uri,"q").unwrap_or_default(),
            "limit":http::query_param(uri,"limit").and_then(|l|l.parse::<usize>().ok()).unwrap_or(30).clamp(1,100)
        }),
        (&Method::GET, "/v1/fs/read") => {
            let mut ranges = req.headers().get_all(header::RANGE).iter();
            let range = ranges.next().map(|r| r.to_str().unwrap_or_default());
            if ranges.next().is_some() {
                return http::empty_response(StatusCode::RANGE_NOT_SATISFIABLE);
            }
            json!({"op":"read","path":path,"range":range})
        }
        (&Method::PUT, "/v1/fs/write") => json!({"op":"write","path":path}),
        _ => return error(400),
    };
    if request.get("path").and_then(Value::as_str).is_none() {
        return error(400);
    }
    let file = operation.clone();
    let Ok(Ok(open)) = spawn_blocking(move || file.begin(request)).await else {
        return error(500);
    };
    if open.status >= 400 && open.status != 416 {
        return error(i32::from(open.status));
    }
    if let Some(body) = open.body {
        return http::json_response(StatusCode::OK, &body);
    }
    if req.method() == Method::PUT {
        let mut body = req.into_body();
        loop {
            let Ok(chunk) = http::next_body_chunk(&mut body).await else {
                return error(400);
            };
            let finished = chunk.is_none();
            let file = operation.clone();
            match spawn_blocking(move || file.write(chunk.as_deref())).await {
                Ok(Ok(204)) if finished => return http::empty_response(StatusCode::NO_CONTENT),
                Ok(Ok(200)) if !finished => {}
                Ok(Ok(status)) => return error(status),
                _ => return error(500),
            }
        }
    }

    let mut response = if open.status == 416 {
        http::empty_response(StatusCode::RANGE_NOT_SATISFIABLE)
    } else {
        let (tx, rx) = mpsc::channel(1);
        spawn_blocking(move || {
            while !tx.is_closed() {
                match operation.read() {
                    Ok(Some(bytes)) => {
                        if tx.blocking_send(Ok(bytes.into())).is_err() {
                            break;
                        }
                    }
                    Ok(None) => break,
                    Err(e) => {
                        let _ = tx.blocking_send(Err(e));
                        break;
                    }
                }
            }
        });
        let status = if open.status == 206 {
            StatusCode::PARTIAL_CONTENT
        } else {
            StatusCode::OK
        };
        let mut res = http::response_with_body(status, ResponseBody::stream(rx));
        res.headers_mut().insert(
            header::CONTENT_TYPE,
            header::HeaderValue::from_static("application/octet-stream"),
        );
        if let Some(length) = open.length {
            res.headers_mut().insert(
                header::ACCEPT_RANGES,
                header::HeaderValue::from_static("bytes"),
            );
            res.headers_mut()
                .insert(header::CONTENT_LENGTH, length.into());
        }
        res
    };
    if let Some(content_range) = open
        .range
        .and_then(|r| header::HeaderValue::from_str(&r).ok())
    {
        response
            .headers_mut()
            .insert(header::CONTENT_RANGE, content_range);
    }
    response
}
