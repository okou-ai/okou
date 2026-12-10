use std::{ffi::OsString, fs::File, process::ExitCode};

#[cfg(test)]
mod tests;

enum Mode {
    Rpc { streaming: bool },
    BrowserBridge { ready: File },
}

fn mode(mut args: impl Iterator<Item = OsString>) -> Option<Mode> {
    match (args.next(), args.next()) {
        (None, None) => Some(Mode::Rpc { streaming: false }),
        (Some(arg), None) if arg == "--stream" => Some(Mode::Rpc { streaming: true }),
        (Some(command), Some(flag)) if command == "browser-bridge" && flag == "--ready-fd" => {
            let fd = args.next()?;
            let fd = fd.to_str()?;
            if args.next().is_some() || !fd.bytes().all(|byte| byte.is_ascii_digit()) {
                return None;
            }
            // SAFETY: only the startup parser consumes this descriptor inherited from the parent.
            let ready =
                unsafe { runner_rpc_client::bridge::take_ready_pipe(fd.parse().ok()?) }.ok()?;
            Some(Mode::BrowserBridge { ready })
        }
        _ => None,
    }
}

fn main() -> ExitCode {
    // Consume the inherited descriptor before Tokio opens any descriptors of its own.
    let Some(mode) = mode(std::env::args_os().skip(1)) else {
        eprintln!("usage: runner-rpc-client [--stream] | browser-bridge --ready-fd <fd>");
        return ExitCode::FAILURE;
    };
    let runtime = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(_) => return ExitCode::FAILURE,
    };
    match mode {
        Mode::Rpc { streaming } => run(runtime, streaming),
        Mode::BrowserBridge { ready } => {
            match runtime.block_on(runner_rpc_client::bridge::run(ready)) {
                Ok(()) => ExitCode::SUCCESS,
                Err(_) => ExitCode::FAILURE,
            }
        }
    }
}

fn run(runtime: tokio::runtime::Runtime, streaming: bool) -> ExitCode {
    let succeeded = runtime
        .block_on(async {
            if streaming {
                runner_rpc_client::stream::run().await
            } else {
                runner_rpc_client::run().await
            }
        })
        .unwrap_or(false);
    // Cancelled Tokio stdin/stdout work must not hold runtime shutdown open.
    // The process exits immediately afterward; no request work is detached.
    runtime.shutdown_background();
    if succeeded {
        ExitCode::SUCCESS
    } else {
        ExitCode::FAILURE
    }
}
