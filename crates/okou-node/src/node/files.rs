//! HTTP contract for an already authorized svc:fs stream. The storage backend
//! resolves wire paths and owns the lifetime of each opened file.

#[cfg(not(target_os = "android"))]
mod native;
pub mod transfer;
#[cfg(not(target_os = "android"))]
pub(super) use native::{Native, staging};

mod entries;
pub mod local;
pub use entries::{DirectoryPages, Entry, Kind, ListingKey, Page, Window};

use bytes::Bytes;
use hyper::{
    HeaderMap, Method, StatusCode,
    header::{self, HeaderValue},
};
use percent_encoding::percent_decode_str;
use serde_json::Value;

use super::http::{self, Request, Response, ResponseBody};

pub type Result<T> = std::result::Result<T, Error>;

// Android addresses start with / or ~/, followed by an opaque mount ID.
// Virtual home has no mount of its own and depends on every selection.
fn mount_id(path: &std::path::Path) -> Option<&str> {
    path.iter().nth(1)?.to_str()
}

pub(crate) fn in_mounts(path: &std::path::Path, mounts: &[String]) -> bool {
    mount_id(path).is_some_and(|id| mounts.iter().any(|mount| id == mount))
}

pub(super) const FEATURES: &[&str] = &[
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
    "renameOverwrite",
    "transfer",
];

pub(super) fn supports_transfer(kind: super::context::NodeKind) -> bool {
    use super::context::NodeKind;
    matches!(
        kind,
        NodeKind::Desktop | NodeKind::Standalone | NodeKind::Sandbox
    )
}

#[derive(serde::Serialize)]
#[serde(tag = "op", rename_all = "lowercase")]
pub enum Mutation {
    Mkdir {
        path: String,
        parents: bool,
    },
    Remove {
        path: String,
        recursive: bool,
    },
    Rename {
        source: String,
        destination: String,
        overwrite: bool,
    },
}

pub enum WriteMode {
    Replace,
    Create,
    IfVersion(String),
}

pub struct DirectoryResult {
    pub entry: Entry,
    pub created: bool,
}

pub trait Backend: Send + Sized {
    type Reader: Reader;
    type Writer: Writer;

    fn list(self, path: String) -> impl Future<Output = Result<Value>> + Send;
    fn search(
        self,
        path: String,
        query: String,
        limit: usize,
    ) -> impl Future<Output = Result<Value>> + Send;
    fn stat(self, path: String) -> impl Future<Output = Result<Entry>> + Send;
    fn entries(self, path: String, page: Page) -> impl Future<Output = Result<Value>> + Send;
    fn mutate(
        self,
        change: Mutation,
    ) -> impl Future<Output = Result<Option<DirectoryResult>>> + Send;
    fn open_read(self, path: String) -> impl Future<Output = Result<Self::Reader>> + Send;
    fn open_write(
        self,
        path: String,
        mode: WriteMode,
    ) -> impl Future<Output = Result<Self::Writer>> + Send;
}

pub trait Reader: Send {
    /// Use the open file, since directory metadata may describe a different revision.
    fn size(&self) -> Option<u64>;
    fn version(&self) -> Option<String>;
    fn into_body(
        self,
        range: Option<ByteRange>,
    ) -> impl Future<Output = Result<ResponseBody>> + Send;
}

pub struct ByteRange {
    pub start: u64,
    pub length: u64,
}

fn check_active(cancelled: &tokio_util::sync::CancellationToken) -> Result<()> {
    if cancelled.is_cancelled() {
        return Err(Error::PermissionDenied);
    }
    Ok(())
}

/// Dropping an unfinished writer must discard its staging file.
pub trait Writer: Send {
    fn append(&mut self, chunk: Bytes) -> impl Future<Output = Result<()>> + Send;
    fn commit(self) -> impl Future<Output = Result<Option<String>>> + Send;
}

#[derive(Debug, Clone, Copy, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Conflict {
    AlreadyExists,
    DirectoryNotEmpty,
    AmbiguousName,
    StaleCursor,
    ActiveUpload,
    StagingConflict,
    DirectoryChanged,
    InvalidReplacement,
    VersionMismatch,
}

impl Conflict {
    fn message(self) -> &'static str {
        match self {
            Self::AlreadyExists => "Destination already exists",
            Self::DirectoryNotEmpty => "Directory is not empty",
            Self::AmbiguousName => "Multiple entries have the same name",
            Self::StaleCursor => "Cursor does not match the current directory",
            Self::StagingConflict => "Directory contains an unrecognized staging file",
            Self::ActiveUpload => "Directory contains an active upload",
            Self::DirectoryChanged => "Directory changed during the operation",
            Self::InvalidReplacement => {
                "Expected a distinct regular file with matching permissions"
            }
            Self::VersionMismatch => "File was changed or removed",
        }
    }
}

#[derive(Debug)]
pub enum Error {
    BadRequest(&'static str),
    NotDirectory,
    IsDirectory,
    InsufficientSpace,
    Partial(Box<Error>),
    MethodNotAllowed,
    PermissionDenied,
    NotFound(&'static str),
    Conflict(Conflict),
    PreconditionFailed(Conflict),
    Unsupported,
    Internal(String),
}

impl Error {
    pub fn with_partial(self, changed: bool) -> Self {
        if changed {
            Self::Partial(Box::new(self))
        } else {
            self
        }
    }

    pub fn details(&self) -> (StatusCode, serde_json::Map<String, Value>) {
        let (status, code, message) = match self {
            Self::Partial(cause) => {
                let (status, mut error) = cause.details();
                error.insert("partial".into(), true.into());
                return (status, error);
            }
            Self::BadRequest(message) => (StatusCode::BAD_REQUEST, "bad_request", *message),
            Self::NotDirectory => (
                StatusCode::BAD_REQUEST,
                "bad_request",
                "Expected a directory",
            ),
            Self::IsDirectory => (
                StatusCode::BAD_REQUEST,
                "bad_request",
                "Path is a directory",
            ),
            Self::InsufficientSpace => (
                StatusCode::INSUFFICIENT_STORAGE,
                "insufficient_space",
                "Insufficient storage space",
            ),
            Self::MethodNotAllowed => (
                StatusCode::METHOD_NOT_ALLOWED,
                "bad_request",
                "Method not allowed",
            ),
            Self::PermissionDenied => (
                StatusCode::FORBIDDEN,
                "permission_denied",
                "Permission denied",
            ),
            Self::NotFound(message) => (StatusCode::NOT_FOUND, "not_found", *message),
            Self::Conflict(reason) => (StatusCode::CONFLICT, "conflict", reason.message()),
            Self::PreconditionFailed(reason) => (
                StatusCode::PRECONDITION_FAILED,
                "precondition_failed",
                reason.message(),
            ),
            Self::Unsupported => (
                StatusCode::NOT_IMPLEMENTED,
                "unsupported",
                "Storage cannot guarantee this operation",
            ),
            Self::Internal(message) => (
                StatusCode::INTERNAL_SERVER_ERROR,
                "internal",
                message.as_str(),
            ),
        };
        let mut error = serde_json::Map::new();
        error.insert("code".into(), code.into());
        error.insert("message".into(), message.into());
        let reason = match self {
            Self::Conflict(reason) | Self::PreconditionFailed(reason) => serde_json::json!(reason),
            Self::NotDirectory => "not_directory".into(),
            Self::IsDirectory => "is_directory".into(),
            Self::InsufficientSpace => "insufficient_space".into(),
            _ => return (status, error),
        };
        error.insert("reason".into(), reason);
        (status, error)
    }

    pub fn response(self) -> Response {
        let (status, error) = self.details();
        http::json_response(status, &serde_json::json!({"error": error}))
    }
}

pub async fn handle(req: Request, backend: impl Backend) -> Response {
    dispatch(req, backend).await.unwrap_or_else(Error::response)
}

async fn dispatch<B: Backend>(req: Request, backend: B) -> Result<Response> {
    let uri = req.uri();
    let expected = validate_request(req.method(), uri, req.headers())?;
    let file_path = || address(path_parameter(uri, "path")?);
    // A backend can detect a missing or occupied name at open or at commit.
    let create = req.headers().contains_key(header::IF_NONE_MATCH);
    let versioned = expected.is_some();
    let conditional = |err| match err {
        Error::NotFound(_) if versioned => Error::PreconditionFailed(Conflict::VersionMismatch),
        Error::Conflict(Conflict::AlreadyExists) if create => {
            Error::PreconditionFailed(Conflict::AlreadyExists)
        }
        other => other,
    };
    match (req.method(), uri.path()) {
        (&Method::GET, "/v1/fs/list") => {
            let path = path_parameter(uri, "path")?;
            let path = if path.is_empty() { "~".into() } else { path };
            let listing = backend.list(directory_address(path)?).await?;
            Ok(http::json_response(StatusCode::OK, &listing))
        }
        (&Method::GET, "/v1/fs/search") => {
            let workspace = directory_address(path_parameter(uri, "workspace")?)?;
            let query = http::query_param(uri, "q").unwrap_or_default();
            let limit = http::query_param(uri, "limit")
                .and_then(|l| l.parse::<usize>().ok())
                .unwrap_or(30)
                .clamp(1, 100);
            let hits = backend.search(workspace, query, limit).await?;
            Ok(http::json_response(StatusCode::OK, &hits))
        }
        (&Method::GET, "/v1/fs/stat") => {
            let entry = backend.stat(file_path()?).await?;
            Ok(http::json_response(
                StatusCode::OK,
                &serde_json::json!(entry),
            ))
        }
        (&Method::GET, "/v1/fs/entries") => {
            let path = directory_address(path_parameter(uri, "path")?)?;
            let page = entries::Page::parse(uri)?;
            let listing = backend.entries(path, page).await?;
            Ok(http::json_response(StatusCode::OK, &listing))
        }
        (&Method::POST, route @ ("/v1/fs/mkdir" | "/v1/fs/remove" | "/v1/fs/rename")) => {
            let change = match route {
                "/v1/fs/mkdir" => Mutation::Mkdir {
                    path: target(uri, "path")?,
                    parents: flag(uri, "parents", false)?,
                },
                "/v1/fs/remove" => Mutation::Remove {
                    path: target(uri, "path")?,
                    recursive: flag(uri, "recursive", false)?,
                },
                _ => Mutation::Rename {
                    source: target(uri, "source")?,
                    destination: target(uri, "destination")?,
                    overwrite: flag(uri, "overwrite", false)?,
                },
            };
            match backend.mutate(change).await? {
                Some(DirectoryResult { entry, created }) => Ok(http::json_response(
                    if created {
                        StatusCode::CREATED
                    } else {
                        StatusCode::OK
                    },
                    &serde_json::json!(entry),
                )),
                None => Ok(http::empty_response(StatusCode::NO_CONTENT)),
            }
        }
        (&Method::GET, "/v1/fs/read") => {
            let file = backend.open_read(file_path()?).await.map_err(conditional)?;
            read(file, req.headers(), expected.as_deref()).await
        }
        (&Method::PUT, "/v1/fs/write") => {
            let path = target(uri, "path")?;
            let mode = if let Some(version) = expected {
                WriteMode::IfVersion(version)
            } else if create || !flag(uri, "overwrite", true)? {
                WriteMode::Create
            } else {
                WriteMode::Replace
            };
            let mut writer = backend.open_write(path, mode).await.map_err(conditional)?;
            let mut body = req.into_body();
            loop {
                match http::next_body_chunk(&mut body).await {
                    Ok(Some(chunk)) => writer.append(chunk).await?,
                    Ok(None) => break,
                    Err(err) => return Ok(http::body_error_response(err)),
                }
            }
            let version = writer.commit().await.map_err(conditional)?;
            Ok(with_version(
                http::empty_response(StatusCode::NO_CONTENT),
                version,
            ))
        }
        _ if uri.path().starts_with("/v1/fs/") => Err(Error::MethodNotAllowed),
        _ => Err(Error::NotFound("Route is not served by this target")),
    }
}

// Validate before dispatch and before opening a stream to a peer that could
// silently ignore new options. Only legacy lookups accept repeated paths.
fn validate_request(
    method: &Method,
    uri: &hyper::Uri,
    headers: &HeaderMap,
) -> Result<Option<String>> {
    let write = method == Method::PUT && uri.path() == "/v1/fs/write";
    let read = method == Method::GET && uri.path() == "/v1/fs/read";
    if write || (method == Method::POST && matches!(uri.path(), "/v1/fs/mkdir" | "/v1/fs/remove")) {
        option(uri, "path")?;
    } else if method == Method::POST && uri.path() == "/v1/fs/rename" {
        option(uri, "source")?;
        option(uri, "destination")?;
    }
    let expected = option(uri, "expectedVersion")?;
    let mut conditions = headers
        .iter()
        .filter(|(name, _)| name.as_str().starts_with("if-"));
    if let Some((name, value)) = conditions.next()
        && (!write
            || name != header::IF_NONE_MATCH
            || value != "*"
            || conditions.next().is_some()
            || expected.is_some()
            || option(uri, "overwrite")?.is_some())
    {
        return Err(Error::BadRequest("Unsupported file condition"));
    }
    if let Some(version) = &expected
        && (version.is_empty() || !(write || read) || option(uri, "overwrite")?.is_some())
    {
        return Err(Error::BadRequest("Invalid expectedVersion"));
    }
    Ok(expected)
}

fn option(uri: &hyper::Uri, name: &str) -> Result<Option<String>> {
    let mut values = url::form_urlencoded::parse(uri.query().unwrap_or_default().as_bytes())
        .filter(|(key, _)| key == name);
    let value = values.next().map(|(_, v)| v.into_owned());
    if values.next().is_some() {
        return Err(Error::BadRequest("Duplicate option"));
    }
    Ok(value)
}

fn target(uri: &hyper::Uri, name: &str) -> Result<String> {
    target_address(path_parameter(uri, name)?)
}

fn target_address(path: String) -> Result<String> {
    if matches!(path.as_str(), "/" | "~" | "~/") {
        return Err(Error::PermissionDenied);
    }
    address(path)
}

fn flag(uri: &hyper::Uri, name: &str, default: bool) -> Result<bool> {
    match option(uri, name)?.as_deref() {
        None => Ok(default),
        Some("true") => Ok(true),
        Some("false") => Ok(false),
        _ => Err(Error::BadRequest("Expected a boolean option")),
    }
}

// Gate the request before opening a stream. Older peers ignore unknown PUT options.
pub(super) fn check_support(
    method: &Method,
    uri: &hyper::Uri,
    headers: &HeaderMap,
    features: &[String],
) -> std::result::Result<(), String> {
    let Some(route) = uri.path().strip_prefix("/v1/fs/") else {
        return Ok(());
    };
    let enabled =
        |name, default| flag(uri, name, default).map_err(|_| format!("Invalid {name} option"));
    let expected = validate_request(method, uri, headers).map_err(|_| "Invalid file request")?;
    let feature = match route {
        _ if expected.is_some() => "fileVersion",
        "mkdir" if enabled("parents", false)? => "mkdirParents",
        "remove" if enabled("recursive", false)? => "removeRecursive",
        "rename" if enabled("overwrite", false)? => "renameOverwrite",
        "stat" | "entries" | "mkdir" | "remove" | "rename" | "transfer" => route,
        "write" if method == Method::PUT && headers.contains_key(header::IF_NONE_MATCH) => {
            "writeConditional"
        }
        "write" if method == Method::PUT && !enabled("overwrite", true)? => "writeNoOverwrite",
        _ => return Ok(()),
    };
    if features.iter().any(|f| f == feature) {
        Ok(())
    } else {
        Err(format!("Node does not support {feature}"))
    }
}

// Keep form decoding and last-value semantics, but never replace invalid
// bytes with U+FFFD. That could select a different file for a write.
fn path_parameter(uri: &hyper::Uri, name: &str) -> Result<String> {
    for pair in uri.query().unwrap_or_default().rsplit('&') {
        let (key, value) = pair.split_once('=').unwrap_or((pair, ""));
        if percent_decode_str(key).eq(name.bytes()) {
            return percent_decode_str(&value.replace('+', " "))
                .decode_utf8()
                .map(|text| text.into_owned())
                .map_err(|_| Error::BadRequest("Path must be UTF-8"));
        }
    }
    Ok(String::new())
}

// The folder picker accepts a final separator. Do not strip it on a file
// operation, where doing so could silently change the target of a PUT.
fn directory_address(mut path: String) -> Result<String> {
    if path.len() > 1 && path.ends_with('/') && !path.ends_with("//") {
        path.pop();
    }
    address(path)
}

/// Validate slash-separated wire paths before any storage operation. Never
/// trim names or collapse parent components across a link or mount boundary.
fn address(path: String) -> Result<String> {
    if matches!(path.as_str(), "~" | "~/" | "/") {
        return Ok(path);
    }
    let suffix = path.strip_prefix("~/").or_else(|| path.strip_prefix('/'));
    if suffix.is_some_and(|tail| {
        !tail.contains('\0') && tail.split('/').all(|part| !matches!(part, "" | "." | ".."))
    }) {
        Ok(path)
    } else {
        Err(Error::BadRequest(
            "Expected an absolute or ~ path with valid components",
        ))
    }
}

fn with_version(mut response: Response, version: Option<String>) -> Response {
    // A committed write must not become a failure if no version can be sent.
    if let Some(token) = version
        && let Ok(value) = HeaderValue::from_str(&token)
    {
        response.headers_mut().insert("x-okou-file-version", value);
    }
    response
}

async fn read(file: impl Reader, headers: &HeaderMap, expected: Option<&str>) -> Result<Response> {
    let version = file.version();
    if let Some(expected) = expected
        && version.as_deref().ok_or(Error::Unsupported)? != expected
    {
        return Err(Error::PreconditionFailed(Conflict::VersionMismatch));
    }
    let mut ranges = headers.get_all(header::RANGE).iter();
    let range = ranges.next();
    if ranges.next().is_some() {
        return Ok(unsatisfiable(None));
    }
    let size = file.size();
    let (status, selection, length, content_range) = match range {
        Some(header) => {
            let Some(size) = size else {
                return Ok(unsatisfiable(None));
            };
            let Some((start, end)) = header
                .to_str()
                .ok()
                .and_then(|value| parse_range(value, size))
            else {
                return Ok(unsatisfiable(Some(size)));
            };
            let length = end - start + 1;
            (
                StatusCode::PARTIAL_CONTENT,
                Some(ByteRange { start, length }),
                Some(length),
                Some(format!("bytes {start}-{end}/{size}")),
            )
        }
        None => (StatusCode::OK, None, size, None),
    };
    let mut response = http::response_with_body(status, file.into_body(selection).await?);
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/octet-stream"),
    );
    if let Some(length) = length {
        headers.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
        headers.insert(header::CONTENT_LENGTH, length.into());
    }
    if let Some(range) = content_range
        && let Ok(value) = HeaderValue::from_str(&range)
    {
        headers.insert(header::CONTENT_RANGE, value);
    }
    Ok(with_version(response, version))
}

fn unsatisfiable(size: Option<u64>) -> Response {
    let mut response = http::empty_response(StatusCode::RANGE_NOT_SATISFIABLE);
    if let Some(size) = size
        && let Ok(value) = HeaderValue::from_str(&format!("bytes */{size}"))
    {
        response.headers_mut().insert(header::CONTENT_RANGE, value);
    }
    response
}

fn parse_range_u64(raw: &str) -> Option<u64> {
    (!raw.is_empty() && raw.bytes().all(|b| b.is_ascii_digit()))
        .then(|| raw.parse().ok())
        .flatten()
}

fn parse_range(header: &str, size: u64) -> Option<(u64, u64)> {
    let spec = header.trim().strip_prefix("bytes=")?;
    if spec.contains(',') {
        return None;
    }
    let (start, end) = spec.split_once('-')?;
    let (start, end) = match (start.trim(), end.trim()) {
        ("", suffix) => {
            let len = parse_range_u64(suffix)?;
            (size.saturating_sub(len), size.checked_sub(1)?)
        }
        (start, "") => (parse_range_u64(start)?, size.checked_sub(1)?),
        (start, end) => (
            parse_range_u64(start)?,
            parse_range_u64(end)?.min(size.checked_sub(1)?),
        ),
    };
    (start <= end && end < size).then_some((start, end))
}

#[cfg(test)]
mod tests {
    use super::parse_range;

    #[test]
    fn transfers_require_a_capable_host_and_an_explicit_feature() {
        use crate::node::context::NodeKind;
        let check = |features: &[String]| {
            super::check_support(
                &hyper::Method::POST,
                &"/v1/fs/transfer".parse().unwrap(),
                &hyper::HeaderMap::new(),
                features,
            )
        };
        assert!(check(&[]).is_err());
        assert!(check(&["fileVersion".into()]).is_err());
        assert!(check(&["transfer".into()]).is_ok());
        assert!(!super::supports_transfer(NodeKind::Android));
        assert!(super::supports_transfer(NodeKind::Sandbox));
    }

    #[test]
    fn legacy_and_partial_peers_cannot_receive_an_unnegotiated_create_only_put() {
        use super::check_support;
        use hyper::Method;
        let request = |path: &str, features: &[String]| {
            check_support(
                &Method::PUT,
                &path.parse().unwrap(),
                &Default::default(),
                features,
            )
        };
        let create = "/v1/fs/write?path=/a&over%77rite=false";
        assert!(request(create, &[]).is_err());
        assert!(request(create, &["stat".into()]).is_err());
        assert!(request(create, &["writeNoOverwrite".into()]).is_ok());
        assert!(request("/v1/fs/write?path=/a", &[]).is_ok());
        assert!(request("/v1/fs/write?path=/a&overwrite=true", &[]).is_ok());
        assert!(request("/v1/fs/write?path=/a&overwrite=false&overwrite=true", &[]).is_err());
    }

    #[test]
    fn conditional_changes_never_fall_back_to_ordinary_writes() {
        use super::check_support;
        use hyper::{HeaderMap, Method, header::*};
        let write = "/v1/fs/write?path=/a".parse().unwrap();
        let features = ["writeConditional".into()];
        let mut headers = HeaderMap::new();
        headers.append(IF_NONE_MATCH, HeaderValue::from_static("*"));
        for old in [vec![], vec!["writeNoOverwrite".into()]] {
            assert!(check_support(&Method::PUT, &write, &headers, &old).is_err());
        }
        assert!(check_support(&Method::PUT, &write, &headers, &features).is_ok());
        for (method, route) in [(Method::PUT, "write"), (Method::GET, "read")] {
            let uri = format!("/v1/fs/{route}?path=/a&expectedVersion=v1")
                .parse()
                .unwrap();
            let versions = ["fileVersion".into()];
            assert!(check_support(&method, &uri, &HeaderMap::new(), &features).is_err());
            assert!(check_support(&method, &uri, &HeaderMap::new(), &versions).is_ok());
            assert!(check_support(&method, &uri, &headers, &versions).is_err());
        }
        for query in ["overwrite=false", "overwrite=true", "expectedVersion=v1"] {
            let uri = format!("{write}&{query}").parse().unwrap();
            assert!(check_support(&Method::PUT, &uri, &headers, &features).is_err());
        }
        headers.append(IF_NONE_MATCH, HeaderValue::from_static("*"));
        assert!(check_support(&Method::PUT, &write, &headers, &features).is_err());
        for (method, route) in [
            (Method::PUT, "write?path=/a&path=/b"),
            (Method::POST, "remove?path=/a&path=/b"),
            (Method::POST, "rename?source=/a&source=/b&destination=/c"),
            (Method::POST, "mkdir?path=/a&expectedVersion=v1"),
        ] {
            let uri = format!("/v1/fs/{route}").parse().unwrap();
            let features = super::FEATURES
                .iter()
                .map(|s| s.to_string())
                .collect::<Vec<_>>();
            assert!(check_support(&method, &uri, &HeaderMap::new(), &features).is_err());
        }
    }

    #[test]
    fn extended_changes_require_the_specific_feature_before_sending() {
        for (route, option, feature) in [
            ("mkdir", "parents", "mkdirParents"),
            ("remove", "recursive", "removeRecursive"),
            ("rename", "overwrite", "renameOverwrite"),
        ] {
            let call = |value: &str, supported: &str| {
                super::check_support(
                    &hyper::Method::POST,
                    &format!("/v1/fs/{route}?{option}={value}").parse().unwrap(),
                    &Default::default(),
                    &[supported.to_owned()],
                )
            };
            assert!(call("false", route).is_ok());
            assert!(call("true", route).is_err());
            assert!(call("true", feature).is_ok());
            assert!(call("1", feature).is_err());
            assert!(call(&format!("true&{option}=false"), feature).is_err());
        }
    }

    #[test]
    fn parses_single_byte_ranges() {
        assert_eq!(parse_range("bytes=0-9", 100), Some((0, 9)));
        assert_eq!(parse_range("bytes=90-", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=-10", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=95-200", 100), Some((95, 99)));
        assert_eq!(parse_range("bytes=100-", 100), None);
        assert_eq!(parse_range("bytes=0-1,4-5", 100), None);
        assert_eq!(parse_range("bytes=-0", 100), None);
        assert_eq!(parse_range("bytes=+0-9", 100), None);
        assert_eq!(parse_range("bytes=0-+9", 100), None);
        assert_eq!(parse_range("bytes=-+10", 100), None);
        assert_eq!(parse_range("bytes=1-18446744073709551615", 5), Some((1, 4)));
        assert_eq!(parse_range("bytes=-18446744073709551615", 5), Some((0, 4)));
        assert_eq!(parse_range("bytes=0-", 0), None);
        for invalid in [
            "bytes=2-1",
            "bytes=0--1",
            "bytes=0--0",
            "bytes=--9223372036854775808",
            "bytes=0-18446744073709551616",
        ] {
            assert_eq!(parse_range(invalid, 5), None);
        }
    }
}
