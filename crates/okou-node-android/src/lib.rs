//! Android transport for the Okou computer viewer and embedded host.
mod bridge;
mod files;
mod host;
mod transport;

#[cfg(test)]
mod tests;

use bridge::{Reply, launch};
use host::{HostHandle, HostIdentity};
use jni::{
    Env, NativeMethod,
    errors::Result,
    native_method,
    objects::{JByteArray, JLongArray, JObject},
    sys::{jboolean, jint, jlong},
};
use transport::{Resource, Viewer};

macro_rules! export {
    ($class:literal, $name:ident($($arg:ident: $ty:ty),* $(,)?) -> $ret:tt) => {
        const _: NativeMethod = native_method! {
            java_type = $class,
            extern fn $name($($arg: $ty),*) -> $ret,
        };
    };
}

#[cfg(target_os = "android")]
export!(
    "ai.okou.android.remotedevices.NodeTransport",
    initialize(context: JObject) -> void
);
#[cfg(target_os = "android")]
fn initialize(env: &mut Env, _: JObject, context: JObject) -> Result<()> {
    let vm = env.get_java_vm()?;
    let app = env.new_global_ref(&context)?;
    rustls_platform_verifier::android::init_with_env(env, context)?;
    // SAFETY: the JVM and this global Application reference live for the
    // process. Kotlin calls this once before starting any native work.
    unsafe {
        iroh::dns::install_android_jni_context(vm.get_raw().cast(), app.into_raw().cast());
    }
    Ok(())
}

// Only Kotlin-resolved names under pinned local directories cross this boundary.
export!(
    "ai.okou.android.remotedevices.NodeTransport",
    touch_file(path: [jbyte], expected: [jbyte], seconds: jlong, nanos: jint) -> jint
);
fn touch_file(
    env: &mut Env,
    _: JObject,
    path: JByteArray,
    expected: JByteArray,
    seconds: jlong,
    nanos: jint,
) -> Result<jint> {
    use std::{ffi::OsStr, os::unix::ffi::OsStrExt, path::Path};
    let path = env.convert_byte_array(path)?;
    let Ok(version) = serde_json::from_slice(&env.convert_byte_array(expected)?) else {
        return Ok(400);
    };
    let result = okou_node::node::files::transfer::touch_basis(
        Path::new(OsStr::from_bytes(&path)),
        &version,
        seconds,
        nanos as u32,
    );
    Ok(match result {
        Ok(()) => 204,
        Err(err) => err.details().0.as_u16().into(),
    })
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    move_file(
        source: [jbyte],
        destination: [jbyte],
        overwrite: jboolean,
        upload: jboolean,
        expected_version: [jbyte],
    ) -> [jbyte]
);
fn move_file<'local>(
    env: &mut Env<'local>,
    _: JObject,
    source: JByteArray,
    destination: JByteArray,
    overwrite: jboolean,
    upload: jboolean,
    expected_version: JByteArray,
) -> Result<JByteArray<'local>> {
    use okou_node::node::files::{WriteMode, local};
    use serde_json::json;
    use std::{ffi::OsStr, os::unix::ffi::OsStrExt, path::Path};
    let from = env.convert_byte_array(source)?;
    let to = env.convert_byte_array(destination)?;
    let from = Path::new(OsStr::from_bytes(&from));
    let to = Path::new(OsStr::from_bytes(&to));
    let result = if upload {
        let mode = if !expected_version.is_null() {
            let Ok(version) = String::from_utf8(env.convert_byte_array(expected_version)?) else {
                return env.byte_array_from_slice(br#"{"status":400}"#);
            };
            WriteMode::IfVersion(version)
        } else if overwrite {
            WriteMode::Replace
        } else {
            WriteMode::Create
        };
        local::publish(from, to, mode)
    } else {
        local::rename(from, to, overwrite).map(|()| None)
    };
    let response = match result {
        Ok(version) => json!({"status": 204, "version": version}),
        Err(err) => {
            let (status, error) = err.details();
            json!({"status": status.as_u16(), "reason": error.get("reason")})
        }
    };
    env.byte_array_from_slice(response.to_string().as_bytes())
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    connect(offer: [jbyte]) -> jlong
);
fn connect(env: &mut Env, this: JObject, offer: JByteArray) -> Result<jlong> {
    let bytes = env.convert_byte_array(offer)?;
    launch(env, this, async move {
        let viewer = Viewer::connect(&bytes).await?;
        Ok(Reply {
            resource: Some(Resource::Viewer(viewer.into())),
            bytes: None,
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    open(connection: jlong) -> jlong
);
fn open(env: &mut Env, this: JObject, connection: jlong) -> Result<jlong> {
    launch(env, this, async move {
        let stream = bridge::viewer(connection)?.open().await?;
        Ok(Reply {
            resource: Some(Resource::Stream(stream.into())),
            bytes: None,
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    read(stream: jlong, size: jint, exact: jboolean) -> jlong
);
fn read(env: &mut Env, this: JObject, stream: jlong, size: jint, exact: jboolean) -> Result<jlong> {
    launch(env, this, async move {
        let bytes = bridge::stream(stream)?
            .read(size.try_into()?, exact)
            .await?;
        Ok(Reply {
            resource: None,
            bytes,
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    write(stream: jlong, bytes: [jbyte]) -> jlong
);
fn write(env: &mut Env, this: JObject, stream: jlong, bytes: JByteArray) -> Result<jlong> {
    let bytes = env.convert_byte_array(bytes)?;
    launch(env, this, async move {
        bridge::stream(stream)?
            .tx
            .lock()
            .await
            .write_all(&bytes)
            .await?;
        Ok(Reply::default())
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    finish(stream: jlong) -> jlong
);
fn finish(env: &mut Env, this: JObject, stream: jlong) -> Result<jlong> {
    launch(env, this, async move {
        bridge::stream(stream)?.tx.lock().await.finish()?;
        Ok(Reply::default())
    })
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    path(connection: jlong, stats: [jlong]) -> jboolean
);
fn path(env: &mut Env, _: JObject, connection: jlong, stats: JLongArray) -> Result<jboolean> {
    let Some(path) = bridge::viewer(connection).ok().and_then(|v| v.path()) else {
        return Ok(false);
    };
    stats.set_region(env, 0, &path)?;
    Ok(true)
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    network_change(connection: jlong) -> void
);
fn network_change(_: &mut Env, _: JObject, connection: jlong) -> Result<()> {
    bridge::network_change(connection);
    Ok(())
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    cancel(job: jlong) -> void
);
fn cancel(_: &mut Env, _: JObject, job: jlong) -> Result<()> {
    bridge::cancel(job);
    Ok(())
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    discard(handle: jlong) -> void
);
fn discard(_: &mut Env, _: JObject, handle: jlong) -> Result<()> {
    bridge::discard(handle);
    Ok(())
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    close(handle: jlong) -> jlong
);
fn close(env: &mut Env, this: JObject, handle: jlong) -> Result<jlong> {
    launch(env, this, async move {
        bridge::close(handle).await;
        Ok(Reply::default())
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    create_host_identity(installation_id: [jbyte]) -> jlong
);
fn create_host_identity(
    env: &mut Env,
    this: JObject,
    installation_id: JByteArray,
) -> Result<jlong> {
    let bytes = env.convert_byte_array(installation_id)?;
    launch(env, this, async move {
        let id = String::from_utf8(bytes)?;
        let (identity, registration) = HostIdentity::create(&id)?;
        Ok(Reply {
            resource: Some(Resource::HostIdentity(Box::new(identity))),
            bytes: Some(registration),
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    start_host(identity: jlong, config: [jbyte], files: JObject) -> jlong
);
fn start_host(
    env: &mut Env,
    this: JObject,
    identity: jlong,
    config: JByteArray,
    files: JObject,
) -> Result<jlong> {
    let handlers = files::handlers(env, files)?;
    let config = env.convert_byte_array(config)?;
    launch(env, this, async move {
        let identity = bridge::take_host_identity(identity)?;
        let (handle, registration) = HostHandle::start(identity, &config, handlers).await?;
        Ok(Reply {
            resource: Some(Resource::Host(handle.into())),
            bytes: Some(registration),
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    host_registration(host: jlong, installation_id: [jbyte]) -> jlong
);
fn host_registration(
    env: &mut Env,
    this: JObject,
    host: jlong,
    installation_id: JByteArray,
) -> Result<jlong> {
    let bytes = env.convert_byte_array(installation_id)?;
    launch(env, this, async move {
        let id = String::from_utf8(bytes)?;
        let registration = bridge::host(host)?.registration(id).await?;
        Ok(Reply {
            resource: None,
            bytes: Some(registration),
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    host_configure_relays(host: jlong, config: [jbyte]) -> jlong
);
fn host_configure_relays(
    env: &mut Env,
    this: JObject,
    host: jlong,
    config: JByteArray,
) -> Result<jlong> {
    let config = env.convert_byte_array(config)?;
    launch(env, this, async move {
        let reply = bridge::host(host)?.configure_relays(&config).await?;
        Ok(Reply {
            resource: None,
            bytes: Some(reply),
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeCall",
    host_next_event(host: jlong) -> jlong
);
fn host_next_event(env: &mut Env, this: JObject, host: jlong) -> Result<jlong> {
    launch(env, this, async move {
        let event = bridge::host(host)?.next_event().await;
        Ok(Reply {
            resource: None,
            bytes: event,
        })
    })
}

export!(
    "ai.okou.android.remotedevices.NodeTransport",
    reply_host(host: jlong, reply_id: jlong, payload: [jbyte]) -> void
);
fn reply_host(
    env: &mut Env,
    _: JObject,
    host: jlong,
    reply_id: jlong,
    payload: JByteArray,
) -> Result<()> {
    let bytes = if payload.is_null() {
        None
    } else {
        Some(env.convert_byte_array(payload)?)
    };
    bridge::reply_host(host, reply_id, bytes.as_deref());
    Ok(())
}

const _: NativeMethod = native_method! {
    java_type = "ai.okou.android.remotedevices.NodeProbe",
    extern fn start(callback: JObject) -> jlong,
};
fn start(env: &mut Env, _: JObject, callback: JObject) -> Result<jlong> {
    launch(env, callback, async {
        let (host, target) = transport::probe().await?;
        Ok(Reply {
            resource: Some(Resource::Probe(Box::new(host))),
            bytes: Some(target),
        })
    })
}
