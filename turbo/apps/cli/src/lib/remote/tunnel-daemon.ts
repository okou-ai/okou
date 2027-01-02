import { appendFileSync, copyFileSync, writeFileSync } from "node:fs";
import type { Socket } from "node:net";
import { pipeline } from "node:stream/promises";
import {
  openNodeExec,
  type NodeExecChannel,
} from "@okouai/core/node-tunnel/exec";
import type { RemoteJobStatus } from "./job";
import type {
  DaemonAgentEvent,
  DaemonExecEvent,
  DaemonRequest,
} from "./daemon";
import { ensurePrivateDir, jobFilePaths, writeJobStatus } from "./paths";
import type { CliTunnel } from "./tunnel";

function writeLine(socket: Socket | null, payload: unknown): void {
  if (!socket || socket.destroyed || !socket.writable) return;
  try {
    socket.write(`${JSON.stringify(payload)}\n`);
  } catch {
    // Client detached early; background streaming continues to disk.
  }
}

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

async function drainOutput(
  stream: ReadableStream<Uint8Array>,
  onChunk: (chunk: Uint8Array) => Promise<void> | void,
): Promise<void> {
  const reader = stream.getReader();
  for (;;) {
    const { value, done } = await reader.read();
    if (done) return;
    await onChunk(value);
  }
}

/** Runs one `okou remote exec` job through `svc:exec` on the node tunnel. */
export async function handleTunnelExecRequest(
  tunnel: CliTunnel,
  deviceId: string,
  req: Extract<DaemonRequest, { readonly type: "exec" }>,
  socket: Socket,
  newJobId: () => string,
): Promise<void> {
  const jobId = req.jobId ?? newJobId();
  const paths = jobFilePaths(deviceId, jobId);
  ensurePrivateDir(paths.dir);
  writeFileSync(paths.stdout, "", { mode: 0o600 });
  writeFileSync(paths.stderr, "", { mode: 0o600 });

  let status: RemoteJobStatus = {
    jobId,
    deviceId,
    pid: null,
    state: "running",
    exitCode: null,
    signal: null,
    stdoutBytes: 0,
    stderrBytes: 0,
    stdoutTruncatedRemote: false,
    stderrTruncatedRemote: false,
    remoteStdoutPath: null,
    remoteStderrPath: null,
    startedAt: new Date().toISOString(),
    finishedAt: null,
    error: null,
  };
  writeJobStatus(paths.status, status);

  let clientSocket: Socket | null = socket;
  const detachClient = () => {
    clientSocket = null;
  };
  socket.once("close", detachClient);
  socket.once("error", detachClient);

  writeLine(clientSocket, {
    type: "created",
    jobId,
    dir: paths.dir,
    stdoutPath: paths.stdout,
    stderrPath: paths.stderr,
    statusPath: paths.status,
  } satisfies DaemonExecEvent);

  const failJob = (message: string) => {
    status = {
      ...status,
      state: "failed",
      finishedAt: new Date().toISOString(),
      error: message,
    };
    writeJobStatus(paths.status, status);
    writeLine(clientSocket, {
      type: "error",
      message,
    } satisfies DaemonExecEvent);
    clientSocket?.end();
  };

  let channel: NodeExecChannel;
  try {
    channel = await openNodeExec(tunnel.session, {
      script: req.command,
      maxTransferBytes: req.maxTransferBytes,
      previewBytes: req.previewBytes,
      onStarted: ({ pid }) => {
        status = { ...status, pid };
        writeJobStatus(paths.status, status);
        writeLine(clientSocket, {
          type: "started",
          pid,
        } satisfies DaemonExecEvent);
      },
      onTruncated: ({ stream, bytesSent, path }) => {
        status = {
          ...status,
          ...(stream === "stdout"
            ? { stdoutTruncatedRemote: true, remoteStdoutPath: path }
            : { stderrTruncatedRemote: true, remoteStderrPath: path }),
        };
        writeJobStatus(paths.status, status);
        writeLine(clientSocket, {
          type: "truncated",
          stream,
          bytesSent,
          remotePath: path,
        } satisfies DaemonExecEvent);
      },
      ...(req.cwd === undefined ? {} : { cwd: req.cwd }),
      ...(tunnel.managed || req.reason === undefined
        ? {}
        : { reason: req.reason }),
      ...tunnel.thread,
    });
    await channel.closeStdin();
  } catch (error) {
    failJob(messageOf(error));
    return;
  }

  const forward = (name: "stdout" | "stderr") => {
    return drainOutput(channel[name], (chunk) => {
      appendFileSync(paths[name], chunk);
      status =
        name === "stdout"
          ? { ...status, stdoutBytes: status.stdoutBytes + chunk.byteLength }
          : { ...status, stderrBytes: status.stderrBytes + chunk.byteLength };
      writeLine(clientSocket, {
        type: "data",
        stream: name,
        base64: Buffer.from(chunk).toString("base64"),
      } satisfies DaemonExecEvent);
    });
  };

  try {
    const [exit] = await Promise.all([
      channel.exit,
      forward("stdout"),
      forward("stderr"),
    ]);
    if (req.outFile) {
      copyFileSync(paths.stdout, req.outFile);
    }
    status = {
      ...status,
      state: "exited",
      exitCode: exit.code,
      signal: exit.signal,
      stdoutBytes: exit.stdoutBytes ?? status.stdoutBytes,
      stderrBytes: exit.stderrBytes ?? status.stderrBytes,
      finishedAt: new Date().toISOString(),
    };
    writeJobStatus(paths.status, status);
    writeLine(clientSocket, {
      type: "exited",
      status,
    } satisfies DaemonExecEvent);
    clientSocket?.end();
  } catch (error) {
    failJob(messageOf(error));
  }
}

// Run the bundled herdr-core (falling back to PATH) in the device's login
// shell so HC_SESSION, HC_SOCKET, and XDG match the Agent panel. Save stdin,
// stdout, and stderr on fds 3, 4, and 5 so startup scripts cannot consume
// input or mix greetings into herdr-core output.
const runHerdrCore = `set -eu
dir=""
case "$(/usr/bin/uname -s)" in
  Linux)
    shell="\${SHELL:-/bin/sh}"
    if [ -x "$HOME/.local/share/okou/agent-tools/herdr-core" ]; then
      dir="$HOME/.local/share/okou/agent-tools"
    fi ;;
  Darwin)
    shell="\${SHELL:-/bin/zsh}"
    node=$(/bin/ps -ww -p "$PPID" -o comm= 2>/dev/null || true)
    case "$node" in
      /*.app/Contents/MacOS/*|/*.app/Contents/Helpers/*)
        if [ -x "\${node%/*/*}/Helpers/herdr-core" ]; then
          dir="\${node%/*/*}/Helpers"
        fi ;;
    esac ;;
  *)
    shell="\${SHELL:-/bin/sh}" ;;
esac
if [ -n "$dir" ]; then
  export OKOU_AGENT_CORE="$dir/herdr-core"
else
  export OKOU_AGENT_CORE="herdr-core"
fi
exec "$shell" -l -i -c 'exec "$OKOU_AGENT_CORE" "$@" <&3 >&4 2>&5 3<&- 4>&- 5<&-' _ "$@" 3<&0 4>&1 5>&2 </dev/null >/dev/null 2>&1`;

/** Runs native `herdr-core` arguments over `svc:exec` on the Control tunnel. */
export async function handleTunnelAgentRequest(
  tunnel: CliTunnel,
  req: Extract<DaemonRequest, { readonly type: "agent" }>,
  socket: Socket,
  initialRest: Buffer,
): Promise<void> {
  socket.pause();
  const controller = new AbortController();
  const cancel = () => {
    controller.abort();
  };
  socket.once("close", cancel);
  socket.once("error", cancel);

  let channel: NodeExecChannel;
  try {
    channel = await openNodeExec(tunnel.session, {
      argv: ["/bin/sh", "-c", runHerdrCore, "herdr-core", ...req.args],
      ...(tunnel.managed ? {} : { reason: "herdr-core" }),
      ...tunnel.thread,
      signal: controller.signal,
    });
  } catch (error) {
    socket.off("close", cancel);
    socket.off("error", cancel);
    writeLine(socket, {
      type: "error",
      message: messageOf(error),
    } satisfies DaemonAgentEvent);
    socket.end();
    return;
  }

  const forwardStdin = async () => {
    if (initialRest.byteLength > 0) {
      await channel.writeStdin(initialRest);
    }
    if (!socket.readableEnded) {
      socket.resume();
      for await (const chunk of socket.iterator({ destroyOnReturn: false })) {
        await channel.writeStdin(
          typeof chunk === "string" ? Buffer.from(chunk) : Buffer.from(chunk),
        );
      }
    }
    await channel.closeStdin();
  };

  void forwardStdin().catch(() => {
    channel.cancel();
  });

  const forwardOutput = (stream: "stdout" | "stderr") => {
    return drainOutput(channel[stream], (chunk) => {
      writeLine(socket, {
        type: "data",
        stream,
        base64: Buffer.from(chunk).toString("base64"),
      } satisfies DaemonAgentEvent);
    });
  };

  try {
    const [exit] = await Promise.all([
      channel.exit,
      forwardOutput("stdout"),
      forwardOutput("stderr"),
    ]);
    writeLine(socket, {
      type: "exited",
      code: exit.code,
      signal: exit.signal,
    } satisfies DaemonAgentEvent);
    socket.end();
  } catch (error) {
    writeLine(socket, {
      type: "error",
      message: messageOf(error),
    } satisfies DaemonAgentEvent);
    socket.end();
  } finally {
    socket.off("close", cancel);
    socket.off("error", cancel);
    channel.cancel();
  }
}

/** Bridges one local `rsync -e` session to `rsync --server` via `svc:exec`. */
export async function handleTunnelRsyncRequest(
  tunnel: CliTunnel,
  req: Extract<DaemonRequest, { readonly type: "rsync" }>,
  socket: Socket,
  initialRest: Buffer,
  log: (message: string) => void,
): Promise<void> {
  socket.pause();
  let channel: NodeExecChannel;
  try {
    channel = await openNodeExec(tunnel.session, {
      argv: ["rsync", ...req.args],
      ...(tunnel.managed || req.reason === undefined
        ? {}
        : { reason: req.reason }),
      ...tunnel.thread,
    });
  } catch (error) {
    writeLine(socket, { ok: false, error: messageOf(error) });
    socket.end();
    return;
  }

  socket.on("error", () => {
    channel.cancel();
  });
  writeLine(socket, { ok: true });

  const toNode = async () => {
    if (initialRest.byteLength > 0) await channel.writeStdin(initialRest);
    socket.resume();
    // Keep the socket open after its read side ends (half-close).
    for await (const chunk of socket.iterator({ destroyOnReturn: false })) {
      await channel.writeStdin(
        typeof chunk === "string" ? Buffer.from(chunk) : Buffer.from(chunk),
      );
    }
    await channel.closeStdin();
  };
  // Let pipeline handle backpressure and premature close. Keep the write
  // half open until stderr and the remote exit have also arrived.
  const fromNode = pipeline(channel.stdout, socket, { end: false });
  const stderr = drainOutput(channel.stderr, (chunk) => {
    log(`rsync: ${Buffer.from(chunk).toString("utf8").trimEnd()}`);
  });

  // rsync ends its side only after the node side ends, so do not wait for
  // local stdin before ending the socket.
  void toNode().catch((error: unknown) => {
    log(`rsync upload stream failed: ${messageOf(error)}`);
    channel.cancel();
  });
  try {
    await Promise.all([fromNode, stderr, channel.exit]);
    socket.end();
  } catch (error) {
    log(`rsync stream failed: ${messageOf(error)}`);
    channel.cancel();
    socket.destroy();
  }
}
