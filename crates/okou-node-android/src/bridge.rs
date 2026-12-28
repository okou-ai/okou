//! Opaque IDs never expose Rust pointers to the JVM. Hold the registry lock
//! only to transfer ownership or clone an Arc, never during I/O or callbacks.
use std::{
    collections::HashMap,
    sync::{
        Arc, LazyLock, Mutex, MutexGuard,
        atomic::{AtomicI64, Ordering},
    },
};

use jni::{Env, JValue, errors::Result as JniResult, jni_sig, jni_str, objects::JObject};
use tokio::runtime::Runtime;
use tokio_util::sync::CancellationToken;

use crate::{
    host::{HostHandle, HostIdentity},
    transport::{Resource, Result, Stream, Viewer},
};

static RUNTIME: LazyLock<std::io::Result<Runtime>> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
});

#[derive(Default)]
struct Registry {
    jobs: HashMap<i64, CancellationToken>,
    resources: HashMap<i64, Resource>,
}

fn registry() -> MutexGuard<'static, Registry> {
    static STATE: LazyLock<Mutex<Registry>> = LazyLock::new(Default::default);
    STATE.lock().unwrap_or_else(|p| p.into_inner())
}

pub fn viewer(id: i64) -> Result<Arc<Viewer>> {
    match registry().resources.get(&id) {
        Some(Resource::Viewer(v)) => Ok(v.clone()),
        _ => Err("Closed connection".into()),
    }
}

pub fn stream(id: i64) -> Result<Arc<Stream>> {
    match registry().resources.get(&id) {
        Some(Resource::Stream(s)) => Ok(s.clone()),
        _ => Err("Closed stream".into()),
    }
}

pub fn take_host_identity(id: i64) -> Result<HostIdentity> {
    let mut state = registry();
    if !matches!(state.resources.get(&id), Some(Resource::HostIdentity(_))) {
        return Err("Missing host identity".into());
    }
    match state.resources.remove(&id) {
        Some(Resource::HostIdentity(identity)) => Ok(*identity),
        _ => Err("Missing host identity".into()),
    }
}

pub fn host(id: i64) -> Result<Arc<HostHandle>> {
    match registry().resources.get(&id) {
        Some(Resource::Host(h)) => Ok(h.clone()),
        _ => Err("Closed host".into()),
    }
}

pub fn reply_host(id: i64, reply_id: i64, payload: Option<&[u8]>) {
    if let Ok(handle) = host(id) {
        handle.reply(reply_id, payload);
    }
}

pub fn network_change(id: i64) {
    let resource = {
        let state = registry();
        match state.resources.get(&id) {
            Some(Resource::Viewer(v)) => Some(Ok(v.clone())),
            Some(Resource::Host(h)) => Some(Err(h.clone())),
            _ => None,
        }
    };
    match resource {
        Some(Ok(viewer)) => {
            if let Ok(runtime) = RUNTIME.as_ref() {
                runtime.spawn(async move { viewer.endpoint.network_change().await });
            }
        }
        Some(Err(host)) => host.network_change(),
        None => {}
    }
}

// An outbound JNI call or inbound file stream shares the same opaque job namespace.
// Dropping a session must also unregister its still-pending requests.
pub(crate) struct Job {
    pub id: i64,
    token: CancellationToken,
}

impl Job {
    pub fn register() -> Self {
        static NEXT: AtomicI64 = AtomicI64::new(1);
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        let token = CancellationToken::new();
        registry().jobs.insert(id, token.clone());
        Self { id, token }
    }

    pub async fn run<T>(self, operation: impl Future<Output = T>) -> Option<T> {
        tokio::select! {
            biased;
            _ = self.token.cancelled() => None,
            result = operation => Some(result),
        }
    }
}

impl Drop for Job {
    fn drop(&mut self) {
        registry().jobs.remove(&self.id);
    }
}

pub fn cancel(id: i64) {
    let job = registry().jobs.remove(&id);
    if let Some(token) = job {
        token.cancel();
    }
}

pub async fn close(id: i64) {
    let resource = registry().resources.remove(&id);
    if let Some(resource) = resource {
        resource.close().await;
    }
}

pub fn discard(id: i64) {
    if let Ok(runtime) = RUNTIME.as_ref() {
        runtime.spawn(close(id));
    }
}

#[derive(Default)]
pub struct Reply {
    pub resource: Option<Resource>,
    pub bytes: Option<Vec<u8>>,
}

pub fn launch(
    env: &mut Env,
    callback: JObject,
    operation: impl Future<Output = Result<Reply>> + Send + 'static,
) -> JniResult<i64> {
    let Ok(runtime) = RUNTIME.as_ref() else {
        env.throw_new(
            jni_str!("java/lang/IllegalStateException"),
            jni_str!("Cannot start native runtime"),
        )?;
        return Err(jni::errors::Error::JavaException);
    };
    let vm = env.get_java_vm()?;
    let callback = env.new_global_ref(callback)?;
    let job = Job::register();
    let id = job.id;
    runtime.spawn(async move {
        let Some(result) = job.run(operation).await else {
            return;
        };
        // If cancellation wins after acquisition Kotlin's resume handler
        // releases the transferred handle. No native errors or credentials
        // are forwarded to the app.
        let (handle, bytes) = match result {
            Ok(Reply { resource, bytes }) => {
                let handle = if let Some(resource) = resource {
                    registry().resources.insert(id, resource);
                    id
                } else {
                    0
                };
                (handle, bytes)
            }
            Err(_) => (-1, None),
        };
        // Runtime workers outlive sessions. Release the global reference
        // before detaching and never pin JVM shutdown to an idle worker.
        let delivered = vm.attach_current_thread_for_scope(move |env| -> JniResult<()> {
            let data = match bytes {
                Some(bytes) => JObject::from(env.byte_array_from_slice(&bytes)?),
                None => JObject::null(),
            };
            env.call_method(
                &callback,
                jni_str!("complete"),
                jni_sig!("(J[B)V"),
                &[JValue::Long(handle), JValue::Object(&data)],
            )?;
            Ok(())
        });
        if delivered.is_err() && handle > 0 {
            close(handle).await;
        }
    });
    Ok(id)
}
