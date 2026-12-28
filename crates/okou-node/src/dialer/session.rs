use super::Result;
use iroh::{Endpoint, EndpointId};
use okou_node::node::iroh::{
    client::IrohSession,
    endpoint::{IrohEndpointConfig, build_endpoint, build_endpoint_addr},
    identity::IrohIdentity,
};
use serde::Deserialize;
use serde_json::json;
use std::time::Duration;

#[derive(Clone)]
struct Credential {
    client: reqwest::Client,
    url: String,
    verifier: String,
    permit: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Target {
    node_id: String,
    endpoint_id: String,
    relay_urls: Vec<String>,
    direct_addrs: Vec<String>,
    relay_token: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Ticket {
    target: Target,
    service: String,
    ticket: String,
    expires_at: i64,
}

impl Credential {
    async fn issue(&self, operation: &str, renew: Option<&str>) -> Result<Ticket> {
        let mut body = json!({"permit":self.permit,"verifier":self.verifier,"operation":operation});
        if let Some(endpoint) = renew {
            body.as_object_mut()
                .ok_or("Missing ticket request")?
                .insert("renewEndpoint".into(), json!(endpoint));
        }
        let response = self.client.post(&self.url).json(&body).send().await?;
        if !response.status().is_success() {
            return Err(format!(
                "Ticket refused ({}). Check remote_list and request fresh access through MCP",
                response.status()
            )
            .into());
        }
        Ok(response.json().await?)
    }
}

#[derive(Clone)]
pub(super) struct Link {
    auth: Credential,
    pub device_id: String,
    pub service: String,
    pub expires_at: i64,
    endpoint: String,
}

pub(super) struct Tunnel {
    _endpoint: Endpoint,
    pub session: IrohSession,
    link: Link,
    operation: &'static str,
}

impl Link {
    pub async fn authorize(url: &str, verifier: &str, permit: String) -> Result<Self> {
        let auth = Credential {
            client: reqwest::Client::builder()
                .redirect(reqwest::redirect::Policy::none())
                .timeout(Duration::from_secs(15))
                .build()?,
            url: url.to_string(),
            verifier: verifier.to_string(),
            permit,
        };
        let reply = auth.issue("connect", None).await?;
        let link = Self {
            device_id: reply.target.node_id.clone(),
            endpoint: reply.target.endpoint_id.clone(),
            service: reply.service.clone(),
            expires_at: reply.expires_at,
            auth,
        };
        let tunnel = link.dial("connect", reply).await?;
        tunnel.session.close();
        Ok(link)
    }

    pub async fn open(&self, operation: &'static str) -> Result<Tunnel> {
        let reply = self.auth.issue(operation, None).await?;
        self.dial(operation, reply).await
    }

    async fn dial(&self, operation: &'static str, reply: Ticket) -> Result<Tunnel> {
        self.verify(&reply)?;
        let target = reply.target;
        let addr = build_endpoint_addr(
            target.endpoint_id.parse::<EndpointId>()?,
            &target.relay_urls,
            &target.direct_addrs,
        )?;
        let endpoint = build_endpoint(
            &IrohIdentity::ephemeral(),
            &IrohEndpointConfig {
                relay_urls: target.relay_urls,
                relay_auth_token: target.relay_token,
                relay_only: false,
                bind_addr: None,
                accept_inbound: false,
            },
        )
        .await?;
        let session = IrohSession::connect(&endpoint, addr, &reply.ticket, "cli").await?;
        if session.welcome().node_id != self.device_id {
            return Err("Unexpected device".into());
        }
        Ok(Tunnel {
            _endpoint: endpoint,
            session,
            link: self.clone(),
            operation,
        })
    }

    fn verify(&self, reply: &Ticket) -> Result<()> {
        if reply.target.node_id != self.device_id
            || reply.target.endpoint_id != self.endpoint
            || reply.service != self.service
            || reply.expires_at != self.expires_at
            || self.expires_at <= chrono::Utc::now().timestamp()
        {
            return Err("Connection changed or expired. Reconnect through MCP".into());
        }
        Ok(())
    }
}

impl Tunnel {
    // Abort the operation on failed renewal. Never replay commands after connection loss.
    pub async fn during<T>(&self, work: impl Future<Output = Result<T>>) -> Result<T> {
        tokio::select! {
            result=work=>result,
            result=self.renew()=>Err(result),
        }
    }

    async fn renew(&self) -> Box<dyn std::error::Error + Send + Sync> {
        let mut exp = self.session.welcome().ticket_exp;
        loop {
            let remaining = exp.saturating_sub(chrono::Utc::now().timestamp().cast_unsigned());
            if remaining == 0 {
                return "Ticket expired".into();
            }
            // The final ticket already covers the entire remaining authorization.
            if exp >= self.link.expires_at.cast_unsigned() {
                tokio::time::sleep(Duration::from_secs(remaining)).await;
                return "Connection expired".into();
            }
            let delay = remaining.saturating_sub(30).max(remaining / 2).max(1);
            tokio::time::sleep(Duration::from_secs(delay)).await;
            let refresh = async {
                let next = self
                    .link
                    .auth
                    .issue(self.operation, Some(&self.link.endpoint))
                    .await?;
                self.link.verify(&next)?;
                Ok::<_, Box<dyn std::error::Error + Send + Sync>>(
                    self.session.renew(&next.ticket).await?,
                )
            };
            match tokio::time::timeout(Duration::from_secs(remaining - delay), refresh).await {
                Ok(Ok(next)) if next > exp => exp = next,
                Ok(Err(err)) => return err,
                _ => return "Ticket expired".into(),
            }
        }
    }
}
