//! HTTP contract for an already authorized svc:fs stream. The storage backend
//! resolves wire paths and owns the lifetime of each opened file.

#[cfg(not(target_os = "android"))]
mod native;
#[cfg(not(target_os = "android"))]
pub(super) use native::{Native, staging};

mod entries;
pub mod local;
pub use entries::{DirectoryPages, Entry, Kind, Page, Window};

use bytes::Bytes;
use hyper::{
    HeaderMap, Method, StatusCode,
    header::{self, HeaderValue},
};
use percent_encoding::percent_decode_str;
use serde_json::Value;

use super::http::{self, Request, Response, ResponseBody};

pub type Result<T> = std::result::Result<T, Error>;

pub(super) const FEATURES: &[&str] = &[
    "stat",
    "entries",
    "mkdir",
    "remove",
    "rename",
    "writeNoOverwrite",
    "writeConditional",
    "mkdirParents",
    "removeRecursive",
    "renameOverwrite",
];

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
    IfMatch(String),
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
    fn mutate(self, change: Mutation) -> impl Future<Output = Result<Option<Entry>>> + Send;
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
    fn etag(&self) -> Option<String>;
    fn into_body(
        self,
        range: Option<ByteRange>,
    ) -> impl Future<Output = Result<ResponseBody>> + Send;
}

pub struct ByteRange {
    pub start: u64,
    pub length: u64,
}

/// Dropping an unfinished writer must discard its staging file.
pub trait Writer: Send {
    fn append(&mut self, chunk: Bytes) -> impl Future<Output = Result<()>> + Send;
    fn commit(self) -> impl Future<Output = Result<()>> + Send;
}

#[derive(Debug, Clone, Copy, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Conflict {
    AlreadyExists,
    DirectoryNotEmpty,
    AmbiguousName,
    StaleCursor,
    ActiveUpload,
    DirectoryChanged,
    InvalidReplacement,
    VersionMismatch,
}

impl Conflict {
    fn response(self, status: StatusCode, code: &str) -> Response {
        http::json_response(
            status,
            &serde_json::json!({"error": {"code": code, "message": self.message(), "reason": self}}),
        )
    }

    fn message(self) -> &'static str {
        match self {
            Self::AlreadyExists => "Destination already exists",
            Self::DirectoryNotEmpty => "Directory is not empty",
            Self::AmbiguousName => "Multiple entries have the same name",
            Self::StaleCursor => "Cursor does not match the current directory",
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
    MethodNotAllowed,
    PermissionDenied,
    NotFound(&'static str),
    Conflict(Conflict),
    PreconditionFailed(Conflict),
    Unsupported,
    Internal(String),
}

impl Error {
    fn response(self) -> Response {
        let (status, code, message) = match &self {
            Self::BadRequest(message) => (StatusCode::BAD_REQUEST, "bad_request", *message),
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
            Self::Conflict(reason) => return reason.response(StatusCode::CONFLICT, "conflict"),
            Self::PreconditionFailed(reason) => {
                return reason.response(StatusCode::PRECONDITION_FAILED, "precondition_failed");
            }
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
        http::error_response(status, code, message)
    }
}

pub async fn handle(req: Request, backend: impl Backend) -> Response {
    dispatch(req, backend).await.unwrap_or_else(Error::response)
}

async fn dispatch<B: Backend>(req: Request, backend: B) -> Result<Response> {
    let uri = req.uri();
    let file_path = || address(path_parameter(uri, "path")?);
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
            reject_conditions(req.headers())?;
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
                Some(entry) => Ok(http::json_response(
                    StatusCode::CREATED,
                    &serde_json::json!(entry),
                )),
                None => Ok(http::empty_response(StatusCode::NO_CONTENT)),
            }
        }
        (&Method::GET, "/v1/fs/read") => {
            let mut ranges = req.headers().get_all(header::RANGE).iter();
            let range = ranges.next();
            if ranges.next().is_some() {
                return Ok(unsatisfiable(None));
            }
            read(backend.open_read(file_path()?).await?, range).await
        }
        (&Method::PUT, "/v1/fs/write") => {
            let path = file_path()?;
            let mode = write_mode(uri, req.headers())?;
            let create = req.headers().contains_key(header::IF_NONE_MATCH);
            // Some backends can reject an occupied name before receiving the body.
            let conditional = |err| match err {
                Error::Conflict(Conflict::AlreadyExists) if create => {
                    Error::PreconditionFailed(Conflict::AlreadyExists)
                }
                other => other,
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
            writer.commit().await.map_err(conditional)?;
            Ok(http::empty_response(StatusCode::NO_CONTENT))
        }
        _ if uri.path().starts_with("/v1/fs/") => Err(Error::MethodNotAllowed),
        _ => Err(Error::NotFound("Route is not served by this target")),
    }
}

fn conditions(headers: &HeaderMap) -> impl Iterator<Item = (&header::HeaderName, &HeaderValue)> {
    headers
        .iter()
        .filter(|(name, _)| name.as_str().starts_with("if-"))
}

fn reject_conditions(headers: &HeaderMap) -> Result<()> {
    if conditions(headers).next().is_some() {
        return Err(Error::BadRequest("Conditions are only supported on PUT"));
    }
    Ok(())
}

fn write_mode(uri: &hyper::Uri, headers: &HeaderMap) -> Result<WriteMode> {
    let mut conditions = conditions(headers);
    let Some((name, value)) = conditions.next() else {
        return Ok(if flag(uri, "overwrite", true)? {
            WriteMode::Replace
        } else {
            WriteMode::Create
        });
    };
    if conditions.next().is_some() || option(uri, "overwrite")?.is_some() {
        return Err(Error::BadRequest("Supply only one write condition"));
    }
    if name == header::IF_NONE_MATCH && value == "*" {
        return Ok(WriteMode::Create);
    }
    if name == header::IF_MATCH
        && let Ok(tag) = value.to_str()
        && let Some(opaque) = tag.strip_prefix('"').and_then(|s| s.strip_suffix('"'))
        && opaque.bytes().all(|b| b.is_ascii_graphic() && b != b'"')
    {
        return Ok(WriteMode::IfMatch(tag.to_owned()));
    }
    Err(Error::BadRequest(
        "Expected If-None-Match: * or one strong If-Match tag",
    ))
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
    option(uri, name)?;
    let path = address(path_parameter(uri, name)?)?;
    if matches!(path.as_str(), "/" | "~" | "~/") {
        return Err(Error::PermissionDenied);
    }
    Ok(path)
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
    if method == Method::POST {
        reject_conditions(headers).map_err(|_| "Unsupported file condition")?;
    }
    let feature = match route {
        "mkdir" if enabled("parents", false)? => "mkdirParents",
        "remove" if enabled("recursive", false)? => "removeRecursive",
        "rename" if enabled("overwrite", false)? => "renameOverwrite",
        "stat" | "entries" | "mkdir" | "remove" | "rename" => route,
        "write" if method == Method::PUT => {
            match write_mode(uri, headers).map_err(|_| "Invalid write condition")? {
                WriteMode::Replace => return Ok(()),
                WriteMode::Create if !headers.contains_key(header::IF_NONE_MATCH) => {
                    "writeNoOverwrite"
                }
                _ => "writeConditional",
            }
        }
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

async fn read(file: impl Reader, range: Option<&HeaderValue>) -> Result<Response> {
    let size = file.size();
    let etag = file.etag();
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
    if let Some(etag) = etag {
        headers.insert(
            header::ETAG,
            HeaderValue::from_str(&etag)
                .map_err(|_| Error::Internal("Invalid file version".into()))?,
        );
    }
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
    Ok(response)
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
        for (name, value) in [(IF_MATCH, "\"v1\""), (IF_NONE_MATCH, "*")] {
            let mut headers = HeaderMap::new();
            headers.append(name.clone(), HeaderValue::from_static(value));
            for old in [vec![], vec!["writeNoOverwrite".into()]] {
                assert!(check_support(&Method::PUT, &write, &headers, &old).is_err());
            }
            assert!(check_support(&Method::PUT, &write, &headers, &features).is_ok());
            assert!(
                check_support(
                    &Method::POST,
                    &"/v1/fs/remove?path=/a".parse().unwrap(),
                    &headers,
                    &["remove".into()]
                )
                .is_err()
            );
            for flag in ["true", "false"] {
                let mixed = format!("{write}&overwrite={flag}").parse().unwrap();
                assert!(check_support(&Method::PUT, &mixed, &headers, &features).is_err());
            }
            headers.append(name, HeaderValue::from_static(value));
            assert!(check_support(&Method::PUT, &write, &headers, &features).is_err());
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
