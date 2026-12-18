import { appendFileSync, copyFileSync, writeFileSync } from "node:fs";
import type { Socket } from "node:net";
import { pipeline } from "node:stream/promises";
import {
  openNodeExec,
  type NodeExecChannel,
} from "@okouai/core/node-tunnel/exec";
import type { RemoteJobStatus } from "./job";
import type { DaemonExecEvent, DaemonRequest } from "./daemon";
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
  connectionId: string,
  req: Extract<DaemonRequest, { readonly type: "exec" }>,
  socket: Socket,
  newJobId: () => string,
): Promise<void> {
  const jobId = req.jobId ?? newJobId();
  const paths = jobFilePaths(connectionId, jobId);
  ensurePrivateDir(paths.dir);
  writeFileSync(paths.stdout, "", { mode: 0o600 });
  writeFileSync(paths.stderr, "", { mode: 0o600 });

  let status: RemoteJobStatus = {
    jobId,
    connectionId,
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
      ticket: tunnel.ticket(),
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
      ticket: tunnel.ticket(),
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
