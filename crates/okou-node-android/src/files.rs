//! Android supplies one cancellable SAF operation per authorized V3 stream.
//! Keep HTTP parsing and flow control in the existing node HTTP server.
#[cfg(test)]
mod tests;
mod transfer;

use std::{io, sync::Arc};

use crate::bridge::Job;
use futures_util::future::BoxFuture;
use hyper::{StatusCode, body::Bytes};
use jni::{
    Env, JValue, JavaVM,
    errors::Result as JniResult,
    jni_sig, jni_str,
    objects::{Global, JByteArray, JObject},
};
use okou_node::directories::DirectoryListing;
use okou_node::node::{
    embedded::{Files, Handlers},
    files::{
        self, Backend, ByteRange, Conflict, DirectoryPages, DirectoryResult, Entry, Error,
        ListingKey, Mutation, Page, Reader, WriteMode, Writer, local::FileVersion,
    },
    fs_search::provider::ProviderIndex,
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
            index: Arc::new(ProviderIndex::new(2)),
            pages: Arc::default(),
            vm: env.get_java_vm()?,
            object: env.new_global_ref(owner)?,
        }));
    }
    Ok(handlers)
}

struct JavaObject {
    index: Arc<ProviderIndex>,
    pages: Arc<DirectoryPages>,
    vm: JavaVM,
    object: Global<JObject<'static>>,
}

impl JavaObject {
    pub(crate) fn supports_feature_name(feature: &str) -> bool {
        feature != "renameOverwrite"
    }
}

impl Files for JavaObject {
    fn supports_feature(&self, feature: &str) -> bool {
        Self::supports_feature_name(feature)
    }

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
                index: self.index.clone(),
                pages: self.pages.clone(),
                vm: self.vm.clone(),
                object,
            });
            let _lifetime = CancelOnDrop(request.clone());
            // A local revocation can arrive while the peer sends no body or reads no reply.
            let serve =
                http::serve_once(stream, move |req, slot| handle(req, slot, request, expires));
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

#[derive(Default, Deserialize)]
struct Opened {
    status: u16,
    reason: Option<Value>,
    #[serde(default)]
    changed: bool,
    #[serde(default)]
    created: bool,
    version: Option<String>,
    body: Option<Value>,
    length: Option<u64>,
}

trait Operation: Send + Sync + 'static {
    fn index(&self) -> &ProviderIndex;
    fn pages(&self) -> &DirectoryPages;
    fn begin(&self, request: Value) -> io::Result<Opened>;
    fn select_range(&self, range: ByteRange) -> io::Result<i32>;
    fn read(&self) -> io::Result<Option<Vec<u8>>>;
    fn write(&self, data: &[u8]) -> io::Result<i32>;
    fn open_basis(&self, index: usize) -> files::Result<Option<std::fs::File>>;
}

impl Operation for JavaObject {
    fn pages(&self) -> &DirectoryPages {
        &self.pages
    }

    fn index(&self) -> &ProviderIndex {
        &self.index
    }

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

    fn select_range(&self, range: ByteRange) -> io::Result<i32> {
        let start = i64::try_from(range.start).map_err(io::Error::other)?;
        let length = i64::try_from(range.length).map_err(io::Error::other)?;
        self.vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                env.call_method(
                    &self.object,
                    jni_str!("selectRange"),
                    jni_sig!("(JJ)I"),
                    &[JValue::Long(start), JValue::Long(length)],
                )?
                .i()
            })
            .map_err(io::Error::other)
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

    fn write(&self, data: &[u8]) -> io::Result<i32> {
        self.vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                let bytes = env.byte_array_from_slice(data)?;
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

    fn open_basis(&self, index: usize) -> files::Result<Option<std::fs::File>> {
        use std::os::fd::FromRawFd;
        let index = i32::try_from(index).map_err(|_| unavailable())?;
        let fd = self
            .vm
            .attach_current_thread_for_scope(|env| -> JniResult<_> {
                env.call_method(
                    &self.object,
                    jni_str!("openBasis"),
                    jni_sig!("(I)I"),
                    &[JValue::Int(index)],
                )?
                .i()
            })
            .map_err(|_| unavailable())?;
        if fd >= 0 {
            // SAFETY: PhoneFileTransfer.openBasis returns a freshly detached
            // ParcelFileDescriptor exclusively owned by this call.
            return Ok(Some(unsafe { std::fs::File::from_raw_fd(fd) }));
        }
        if fd == -1 {
            return Ok(None);
        }
        check_status(-fd, 200)?;
        Ok(None)
    }
}

async fn handle(
    req: Request,
    slot: http::UpgradeSlot,
    operation: Arc<impl Operation>,
    expires: u64,
) -> Response {
    if now_unix() >= expires {
        return http::error_response(StatusCode::UNAUTHORIZED, "unauthorized", "Access expired");
    }
    let saf = Saf(operation);
    if req.method() == hyper::Method::POST && req.uri().path() == files::transfer::wire::ROUTE {
        return saf.transfer(req, slot).await;
    }
    files::handle(req, saf).await
}

struct Saf<T>(Arc<T>);

fn unavailable() -> Error {
    Error::Internal("Storage unavailable".into())
}

fn check_status(status: i32, expected: i32) -> files::Result<()> {
    match status {
        s if s == expected => Ok(()),
        400 => Err(Error::BadRequest("Invalid file request")),
        403 => Err(Error::PermissionDenied),
        404 => Err(Error::NotFound("File does not exist")),
        412 => Err(Error::PreconditionFailed(Conflict::VersionMismatch)),
        501 => Err(Error::Unsupported),
        507 => Err(Error::InsufficientSpace),
        _ => Err(unavailable()),
    }
}

fn open(file: &impl Operation, request: Value) -> files::Result<Opened> {
    check_reply(file.begin(request))
}

fn apply_change(file: &impl Operation, request: Value) -> files::Result<Opened> {
    let reply = file.begin(request);
    // An error can follow partial progress. If the bridge reply was lost,
    // invalidate cached search results and directory windows.
    match &reply {
        Ok(result) if !result.changed => return check_reply(reply),
        Ok(_) | Err(_) => {}
    }
    file.index().retain_mounts(&[]);
    file.pages().retain_mounts(&[]);
    check_reply(reply)
}

fn check_reply(reply: io::Result<Opened>) -> files::Result<Opened> {
    let mut opened = reply.map_err(|_| unavailable())?;
    let status = match (
        opened.status,
        opened.reason.as_ref().and_then(Value::as_str),
    ) {
        (400, Some("not_directory")) => Err(Error::NotDirectory),
        (400, Some("is_directory")) => Err(Error::IsDirectory),
        (409, _) => Err(Error::Conflict(
            serde_json::from_value(opened.reason.take().ok_or_else(unavailable)?)
                .map_err(|_| unavailable())?,
        )),
        _ => check_status(i32::from(opened.status), 200),
    };
    status.map_err(|err| err.with_partial(opened.changed))?;
    Ok(opened)
}

impl<T: Operation> Saf<T> {
    async fn call<R: Send + 'static>(
        &self,
        action: impl FnOnce(&T) -> files::Result<R> + Send + 'static,
    ) -> files::Result<R> {
        let file = self.0.clone();
        spawn_blocking(move || action(&file))
            .await
            .map_err(|_| unavailable())?
    }
}

impl<T: Operation> Backend for Saf<T> {
    type Reader = Document<T>;
    type Writer = Self;

    async fn list(self, path: String) -> files::Result<Value> {
        self.call(move |file| {
            let opened = open(file, json!({"op": "list", "path": path}))?;
            let listing: DirectoryListing =
                serde_json::from_value(opened.body.ok_or_else(unavailable)?)
                    .map_err(|_| unavailable())?;
            Ok(listing.into_json())
        })
        .await
    }

    async fn search(self, path: String, query: String, limit: usize) -> files::Result<Value> {
        self.call(move |file| {
            let request = |req| open(file, req).map(|opened| opened.body);
            let scope = request(json!({"op": "search", "path": path}))?.ok_or_else(unavailable)?;
            let result = file.index().search(
                &path,
                &query,
                limit,
                serde_json::from_value(scope).map_err(|_| unavailable())?,
                |id| {
                    request(json!({"op": "directory", "id": id}))?
                        .map(serde_json::from_value)
                        .transpose()
                        .map_err(|_| unavailable())
                },
                || request(json!({"op": "checkSearch"})).map(|_| ()),
            )?;
            serde_json::to_value(result).map_err(|_| unavailable())
        })
        .await
    }

    async fn stat(self, path: String) -> files::Result<Entry> {
        self.call(move |file| {
            let opened = open(file, json!({"op": "stat", "path": path}))?;
            serde_json::from_value(opened.body.ok_or_else(unavailable)?).map_err(|_| unavailable())
        })
        .await
    }

    async fn entries(self, path: String, page: Page) -> files::Result<Value> {
        self.call(move |file| {
            page.read(&path, file.pages(), |cached, window| {
                #[derive(Deserialize)]
                struct Batch {
                    entries: Vec<Entry>,
                    incomplete: bool,
                    #[serde(default)]
                    more: bool,
                    #[serde(default)]
                    discard: bool,
                    stamp: Option<String>,
                    directory: Option<String>,
                }
                let mut request = json!({
                    "op":"entries", "path":path, "cached":cached, "snapshot":page.is_snapshot()
                });
                loop {
                    let reply = open(file, request)?;
                    let batch: Batch = serde_json::from_value(reply.body.ok_or_else(unavailable)?)
                        .map_err(|_| unavailable())?;
                    if batch.discard {
                        *window = files::Window::default();
                        window.incomplete = true;
                        return Ok(None);
                    }
                    window.incomplete |= batch.incomplete;
                    for row in batch.entries {
                        window.push(&page, row);
                    }
                    if !batch.more {
                        return Ok(batch
                            .stamp
                            .map(ListingKey::Stamp)
                            .or_else(|| batch.directory.map(ListingKey::Directory)));
                    }
                    request = json!({"op":"nextEntries"});
                }
            })
        })
        .await
    }

    async fn mutate(self, change: Mutation) -> files::Result<Option<DirectoryResult>> {
        self.call(move |file| {
            let opened = apply_change(file, json!(change))?;
            opened
                .body
                .map(|body| {
                    let entry = serde_json::from_value(body).map_err(|_| unavailable())?;
                    Ok(DirectoryResult {
                        entry,
                        created: opened.created,
                    })
                })
                .transpose()
        })
        .await
    }

    async fn open_read(self, path: String) -> files::Result<Document<T>> {
        let opened = self
            .call(move |file| open(file, json!({"op": "read", "path": path})))
            .await?;
        Ok(Document {
            operation: self,
            length: opened.length,
            version: opened
                .body
                .map(serde_json::from_value)
                .transpose()
                .map_err(|_| unavailable())?,
        })
    }

    async fn open_write(self, path: String, mode: WriteMode) -> files::Result<Self> {
        self.call(move |file| {
            let request = match mode {
                WriteMode::IfVersion(version) => {
                    json!({"op":"write","path":path,"overwrite":true,"expectedVersion":version})
                }
                _ => {
                    json!({"op":"write","path":path,"overwrite":matches!(mode, WriteMode::Replace)})
                }
            };
            open(file, request)
        })
        .await?;
        Ok(self)
    }
}

impl<T: Operation> Writer for Saf<T> {
    async fn append(&mut self, chunk: Bytes) -> files::Result<()> {
        self.call(move |file| check_status(file.write(&chunk).map_err(|_| unavailable())?, 200))
            .await
    }

    async fn commit(self) -> files::Result<Option<String>> {
        self.call(|file| {
            // Publication can return a structured destination conflict.
            let committed = apply_change(file, json!({"op": "commit"}))?;
            Ok(committed.version)
        })
        .await
    }
}

struct Document<T> {
    operation: Saf<T>,
    length: Option<u64>,
    version: Option<FileVersion>,
}

impl<T: Operation> Reader for Document<T> {
    fn size(&self) -> Option<u64> {
        self.length
    }

    fn version(&self) -> Option<String> {
        self.version.as_ref().map(FileVersion::token)
    }

    async fn into_body(self, range: Option<ByteRange>) -> files::Result<ResponseBody> {
        if let Some(range) = range {
            self.operation
                .call(move |file| {
                    check_status(file.select_range(range).map_err(|_| unavailable())?, 200)
                })
                .await?;
        }
        let operation = self.operation.0;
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
        Ok(ResponseBody::stream(rx))
    }
}
