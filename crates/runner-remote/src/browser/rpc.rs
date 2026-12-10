use std::time::Duration;

use runner_rpc_proto::{Delivery, ErrorCode, Response, ResponseWriter};
use serde::{Deserialize, Deserializer, Serialize, de::DeserializeOwned};
use tokio::time::Instant;
use uuid::Uuid;

use super::{
    Failure, LastExit, Run,
    authority::{BusinessError, Open, SanitizedBrowser},
};
use crate::guest_rpc::{Request, Scope, standard_request_deadline};

const TERMINAL_RESERVE: Duration = Duration::from_secs(1);

pub(super) struct Budget<'a> {
    scope: &'a Scope,
    pub(super) work: Instant,
}

impl Budget<'_> {
    pub(super) fn check(&self) -> Result<(), Failure> {
        if self.scope.cancelled.is_cancelled() || self.scope.sandbox_cancelled.is_cancelled() {
            Err(Failure::Cancelled)
        } else if Instant::now() >= self.work {
            Err(Failure::TimedOut)
        } else {
            Ok(())
        }
    }

    pub(super) async fn wait<T>(&self, future: impl Future<Output = T>) -> Result<T, Failure> {
        tokio::select! {
            biased;
            () = self.scope.cancelled.cancelled() => Err(Failure::Cancelled),
            () = self.scope.sandbox_cancelled.cancelled() => Err(Failure::Cancelled),
            () = tokio::time::sleep_until(self.work) => Err(Failure::TimedOut),
            result = future => Ok(result),
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Empty {}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Create {
    #[serde(default, deserialize_with = "provided_name")]
    name: Option<String>,
}

fn provided_name<'de, D: Deserializer<'de>>(value: D) -> Result<Option<String>, D::Error> {
    String::deserialize(value).map(Some)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Restart {
    instance_id: Uuid,
}

enum Operation {
    Open(Open),
    Restart(Uuid),
    Diagnose,
}

impl Operation {
    fn parse(method: &str, raw: &str) -> Option<Self> {
        fn object<T: DeserializeOwned>(raw: &str) -> Option<T> {
            if !raw.trim_start().starts_with('{') {
                return None;
            }
            serde_json::from_str(raw).ok()
        }
        Some(match method {
            "browser.use" => {
                object::<Empty>(raw)?;
                Self::Open(Open::Use)
            }
            "browser.create" => {
                let Create { name } = object(raw)?;
                let name = name.as_deref().map(str::trim);
                if name.is_some_and(|name| name.is_empty() || name.encode_utf16().count() > 64) {
                    return None;
                }
                Self::Open(Open::Create {
                    name: name.map(ToOwned::to_owned),
                })
            }
            "browser.restart" => Self::Restart(object::<Restart>(raw)?.instance_id),
            "browser.diagnose" => {
                object::<Empty>(raw)?;
                Self::Diagnose
            }
            _ => return None,
        })
    }
}

#[derive(Serialize)]
#[serde(untagged)]
enum ResultBody {
    Open {
        ok: bool,
        browser: SanitizedBrowser,
    },
    Restart {
        ok: bool,
    },
    #[serde(rename_all = "camelCase")]
    Diagnose {
        ok: bool,
        last_proxy_exit: Option<LastExit>,
    },
    Error {
        ok: bool,
        error: BusinessError,
    },
}

fn body(result: ResultBody) -> Response {
    const ENVELOPE_BYTES: usize = br#"{"type":"result","data":}"#.len();
    match serde_json::value::to_raw_value(&result) {
        Ok(data) if data.get().len() <= runner_rpc_proto::MAX_RESPONSE_BYTES - ENVELOPE_BYTES => {
            Response::Result { data }
        }
        _ => Response::error(ErrorCode::Protocol, Delivery::Unknown),
    }
}

impl Run {
    pub(crate) async fn dispatch(self: &std::sync::Arc<Self>, request: Request) {
        let Request {
            input,
            lease,
            started,
            deadline,
            cancelled,
            sandbox_cancelled,
            request,
            ..
        } = request;
        let _lease = lease;
        let scope = Scope {
            deadline,
            cancelled,
            sandbox_cancelled,
        };
        let Some(terminal) = standard_request_deadline(request.remaining_ms, started, deadline)
        else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let scope = Scope {
            deadline: terminal,
            ..scope
        };
        let Some(operation) = Operation::parse(&request.method, request.params.get()) else {
            scope.error(input, ErrorCode::InvalidRequest).await;
            return;
        };
        let budget = Budget {
            scope: &scope,
            work: terminal - TERMINAL_RESERVE,
        };
        let result = match budget.check() {
            Ok(()) => match operation {
                Operation::Open(operation) => self
                    .open(operation, &budget)
                    .await
                    .map(|browser| ResultBody::Open { ok: true, browser }),
                Operation::Restart(instance) => self
                    .restart(instance, &budget)
                    .await
                    .map(|()| ResultBody::Restart { ok: true }),
                Operation::Diagnose => Ok(ResultBody::Diagnose {
                    ok: true,
                    last_proxy_exit: self
                        .state()
                        .last_exit
                        .as_ref()
                        .map(|(_, exit)| exit.clone()),
                }),
            },
            Err(Failure::TimedOut) => {
                scope.error(input, ErrorCode::TimedOut).await;
                return;
            }
            Err(_) => return,
        };
        let response = match result {
            Ok(result) => body(result),
            Err(Failure::Business(error)) => body(ResultBody::Error { ok: false, error }),
            Err(Failure::TimedOut) => Response::error(ErrorCode::TimedOut, Delivery::Unknown),
            Err(Failure::Cancelled) => Response::error(ErrorCode::Unavailable, Delivery::Unknown),
        };
        let mut writer = ResponseWriter::new(input);
        let _ = scope.wait(writer.send(&response)).await;
    }
}
