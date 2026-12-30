use serde::{Deserialize, Serialize, de::DeserializeOwned};
use std::io;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub(super) const MAX_HEADER_BYTES: usize = 64 * 1024;

pub async fn read_json<T: DeserializeOwned>(
    reader: &mut (impl AsyncRead + Unpin),
) -> io::Result<T> {
    Ok(serde_json::from_slice(
        &read_bytes(reader, MAX_HEADER_BYTES).await?,
    )?)
}

pub(super) async fn read_bytes(
    reader: &mut (impl AsyncRead + Unpin),
    limit: usize,
) -> io::Result<Vec<u8>> {
    let len = reader.read_u32().await? as usize;
    if len > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Tunnel header too large",
        ));
    }
    let mut bytes = vec![0; len];
    reader.read_exact(&mut bytes).await?;
    Ok(bytes)
}

pub async fn write_json(
    writer: &mut (impl AsyncWrite + Unpin),
    value: &impl Serialize,
) -> io::Result<()> {
    let bytes = serde_json::to_vec(value)?;
    write_bytes(writer, &bytes, MAX_HEADER_BYTES).await
}

pub(super) async fn write_bytes(
    writer: &mut (impl AsyncWrite + Unpin),
    bytes: &[u8],
    limit: usize,
) -> io::Result<()> {
    if bytes.len() > limit {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Tunnel header too large",
        ));
    }
    writer.write_u32(bytes.len() as u32).await?;
    writer.write_all(bytes).await?;
    writer.flush().await
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum StreamAuthorization {
    Ticket(String),
    Desktop(uuid::Uuid),
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct OpenPayload {
    pub target: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub authorization: Option<StreamAuthorization>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub operation: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub address: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    /// Chat thread the stream works for, shown in the Desktop activity log.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thread_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub thread_title: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClientInfo {
    pub kind: String,
    pub version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Limits {
    pub max_streams: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Control {
    Opened,
    Goaway {
        reason: String,
    },
    Hello {
        versions: [u32; 2],
        ticket: String,
        client: ClientInfo,
        #[serde(
            default,
            rename = "watchRelay",
            skip_serializing_if = "std::ops::Not::not"
        )]
        watch_relay: bool,
    },
    HomeRelay {
        host: Option<String>,
    },
    #[serde(rename_all = "camelCase")]
    Welcome {
        version: u32,
        node_id: String,
        kind: String,
        node_version: String,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        screen_features: Vec<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        fs_features: Vec<String>,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        chrome_tab_group_title: bool,
        services: Vec<String>,
        #[serde(default)]
        session_http: bool,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        stream_grants: bool,
        limits: Limits,
        session_id: String,
        ticket_exp: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        endpoint_id: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        transport_path: Option<String>,
    },
    Error {
        code: String,
        message: String,
    },
    Reauth {
        ticket: String,
    },
    #[serde(rename_all = "camelCase")]
    ReauthOk {
        ticket_exp: u64,
    },
}

#[cfg(test)]
pub(crate) mod tests_support {
    pub(crate) fn hex(input: &str) -> Vec<u8> {
        (0..input.len())
            .step_by(2)
            .map(|i| u8::from_str_radix(&input[i..i + 2], 16).unwrap())
            .collect()
    }
}
