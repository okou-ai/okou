import { spawn, spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  closeSync,
  existsSync,
  mkdirSync,
  openSync,
  readdirSync,
  readSync,
  rmSync,
  statSync,
} from "node:fs";
import { homedir, tmpdir } from "node:os";
import { join } from "node:path";
import {
  appendPipeActivityRecord,
  parseRsyncActivityMeta,
  readBoundedTextPreview,
} from "./activity-log";
import type { PipeConnection, PipeStream } from "./connection";
import {
  EXEC_MSG,
  MAX_EXEC_REQUEST_BYTES,
  encodeExecJson,
  encodeExecMessage,
  parseRemoteExecRequest,
  type RemoteExecError,
  type RemoteExecExited,
  type RemoteExecRequest,
  type RemoteExecStarted,
  type RemoteExecTruncated,
} from "./remote-protocol";
import { deliverTo, pumpToStream } from "./streams";

type Log = (message: string) => void;

const STREAM_CHUNK_BYTES = 32 * 1024;
const FILE_TAIL_INTERVAL_MS = 25;
const REMOTE_JOB_TTL_MS = 60 * 60 * 1000;
const ENV_CAPTURE_TIMEOUT_MS = 3_000;

let cachedLoginEnv: {
  readonly basePath: string;
  readonly env: Record<string, string>;
} | null = null;
let gcRan = false;

function remoteJobsRoot(): string {
  const uid =
    typeof process.getuid === "function" ? String(process.getuid()) : "user";
  return join(tmpdir(), `okou-remote-host-${uid}`);
}

function cleanupExpiredJobDirs(): void {
  if (gcRan) return;
  gcRan = true;
  const root = remoteJobsRoot();
  if (!existsSync(root)) return;
  const cutoff = Date.now() - REMOTE_JOB_TTL_MS;
  try {
    for (const entry of readdirSync(root)) {
      const full = join(root, entry);
      try {
        const stats = statSync(full);
        if (stats.mtimeMs < cutoff) {
          rmSync(full, { recursive: true, force: true });
        }
      } catch {
        // Ignore racing cleanup of another job.
      }
    }
  } catch {
    // Best-effort TTL garbage collection.
  }
}

function captureLoginEnv(): Record<string, string> {
  const basePath = process.env.PATH ?? "";
  if (cachedLoginEnv && cachedLoginEnv.basePath === basePath) {
    return cachedLoginEnv.env;
  }
  const base: Record<string, string> = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (value !== undefined) base[key] = value;
  }
  const shell =
    base.SHELL || (process.platform === "darwin" ? "/bin/zsh" : "/bin/sh");
  const probe = spawnSync(shell, ["-lc", "env -0"], {
    encoding: "buffer",
    timeout: ENV_CAPTURE_TIMEOUT_MS,
    stdio: ["ignore", "pipe", "ignore"],
    env: base,
  });
  if (probe.status === 0 && probe.stdout && probe.stdout.byteLength > 0) {
    const parsed: Record<string, string> = {};
    for (const item of probe.stdout.toString("utf8").split("\0")) {
      const eq = item.indexOf("=");
      if (eq > 0) {
        parsed[item.slice(0, eq)] = item.slice(eq + 1);
      }
    }
    // Preserve caller PATH entries (e.g. Desktop helpers or test bins) ahead of login PATH.
    const prefixEntries = [
      base.OKOU_HELPERS_DIR,
      ...basePath.split(":"),
    ].filter((item): item is string => {
      return Boolean(item);
    });
    const loginEntries = (parsed.PATH ?? "").split(":").filter(Boolean);
    const mergedPath = [...new Set([...prefixEntries, ...loginEntries])].join(
      ":",
    );
    if (mergedPath) {
      parsed.PATH = mergedPath;
    }
    if (Object.keys(parsed).length > 0) {
      cachedLoginEnv = { basePath, env: parsed };
      return cachedLoginEnv.env;
    }
  }
  cachedLoginEnv = { basePath, env: base };
  return cachedLoginEnv.env;
}

interface StreamTailState {
  readonly kind: "stdout" | "stderr";
  readonly tag: typeof EXEC_MSG.STDOUT | typeof EXEC_MSG.STDERR;
  readonly path: string;
  readonly fd: number;
  offset: number;
  truncated: boolean;
}

function fileSize(path: string): number {
  try {
    return statSync(path).size;
  } catch {
    return 0;
  }
}

async function pumpFileTail(
  tail: StreamTailState,
  stream: PipeStream,
  maxTransferBytes: number,
): Promise<void> {
  if (stream.closed || tail.truncated) return;
  const readBuf = Buffer.allocUnsafe(STREAM_CHUNK_BYTES);
  while (!stream.closed && !tail.truncated) {
    const remainingBudget = maxTransferBytes - tail.offset;
    if (remainingBudget <= 0) {
      const currentSize = fileSize(tail.path);
      if (currentSize > tail.offset) {
        tail.truncated = true;
        const msg: RemoteExecTruncated = {
          stream: tail.kind,
          bytesSent: tail.offset,
          remotePath: tail.path,
        };
        await stream.write(encodeExecJson(EXEC_MSG.TRUNCATED, msg));
      }
      return;
    }
    const toRead = Math.min(readBuf.byteLength, remainingBudget);
    const bytesRead = readSync(tail.fd, readBuf, 0, toRead, tail.offset);
    if (bytesRead === 0) {
      return;
    }
    tail.offset += bytesRead;
    await stream.write(
      encodeExecMessage(tail.tag, readBuf.subarray(0, bytesRead)),
    );
  }
}

async function checkOverflowTruncation(
  tail: StreamTailState,
  totalBytes: number,
  maxTransferBytes: number,
  stream: PipeStream,
): Promise<void> {
  if (!tail.truncated && totalBytes > maxTransferBytes) {
    tail.truncated = true;
    await stream.write(
      encodeExecJson(EXEC_MSG.TRUNCATED, {
        stream: tail.kind,
        bytesSent: tail.offset,
        remotePath: tail.path,
      } satisfies RemoteExecTruncated),
    );
  }
}

function recordExecFinishedActivity(args: {
  readonly jobId: string;
  readonly startedAt: string;
  readonly stdoutPath: string;
  readonly stderrPath: string;
  readonly stdoutTruncated: boolean;
  readonly stderrTruncated: boolean;
  readonly exitCode: number | null;
  readonly terminatedBy: string | null;
  readonly error?: string;
  readonly activityLogPath?: string;
}): void {
  const stdout = args.stdoutTruncated
    ? undefined
    : readBoundedTextPreview(args.stdoutPath);
  const stderr = args.stderrTruncated
    ? undefined
    : readBoundedTextPreview(args.stderrPath);
  appendPipeActivityRecord(
    {
      id: args.jobId,
      kind: "exec",
      status: args.error ? "failed" : "exited",
      exitCode: args.exitCode,
      terminatedBy: args.terminatedBy,
      startedAt: args.startedAt,
      finishedAt: new Date().toISOString(),
      ...(stdout ? { stdout } : {}),
      ...(stderr ? { stderr } : {}),
      remoteStdoutPath: args.stdoutTruncated ? args.stdoutPath : null,
      remoteStderrPath: args.stderrTruncated ? args.stderrPath : null,
      stdoutTruncated: args.stdoutTruncated,
      stderrTruncated: args.stderrTruncated,
      ...(args.error ? { error: args.error } : {}),
    },
    args.activityLogPath,
  );
}

async function finishExecStream(args: {
  readonly jobId: string;
  readonly startedAt: string;
  readonly stream: PipeStream;
  readonly stdoutTail: StreamTailState;
  readonly stderrTail: StreamTailState;
  readonly maxTransferBytes: number;
  readonly spawnError: string | null;
  readonly exitCode: number | null;
  readonly terminatedBy: string | null;
  readonly jobDir: string;
  readonly activityLogPath?: string;
  readonly onActivityFinished: () => void;
}): Promise<void> {
  const { stream, stdoutTail, stderrTail, maxTransferBytes, jobDir } = args;
  await pumpFileTail(stdoutTail, stream, maxTransferBytes);
  await pumpFileTail(stderrTail, stream, maxTransferBytes);

  if (args.spawnError !== null) {
    args.onActivityFinished();
    recordExecFinishedActivity({
      jobId: args.jobId,
      startedAt: args.startedAt,
      stdoutPath: stdoutTail.path,
      stderrPath: stderrTail.path,
      stdoutTruncated: false,
      stderrTruncated: false,
      exitCode: null,
      terminatedBy: null,
      error: args.spawnError,
      activityLogPath: args.activityLogPath,
    });
    await stream.write(
      encodeExecJson(EXEC_MSG.ERROR, {
        message: args.spawnError,
      } satisfies RemoteExecError),
    );
    stream.end();
    rmSync(jobDir, { recursive: true, force: true });
    return;
  }

  const totalStdout = fileSize(stdoutTail.path);
  const totalStderr = fileSize(stderrTail.path);
  await checkOverflowTruncation(
    stdoutTail,
    totalStdout,
    maxTransferBytes,
    stream,
  );
  await checkOverflowTruncation(
    stderrTail,
    totalStderr,
    maxTransferBytes,
    stream,
  );

  args.onActivityFinished();
  recordExecFinishedActivity({
    jobId: args.jobId,
    startedAt: args.startedAt,
    stdoutPath: stdoutTail.path,
    stderrPath: stderrTail.path,
    stdoutTruncated: stdoutTail.truncated,
    stderrTruncated: stderrTail.truncated,
    exitCode: args.exitCode,
    terminatedBy: args.terminatedBy,
    activityLogPath: args.activityLogPath,
  });

  const keepRemoteFiles = stdoutTail.truncated || stderrTail.truncated;
  const summary: RemoteExecExited = {
    exitCode: args.exitCode,
    signal: args.terminatedBy,
    stdoutBytes: totalStdout,
    stderrBytes: totalStderr,
    stdoutTruncated: stdoutTail.truncated,
    stderrTruncated: stderrTail.truncated,
    remoteStdoutPath: stdoutTail.truncated ? stdoutTail.path : null,
    remoteStderrPath: stderrTail.truncated ? stderrTail.path : null,
  };
  await stream.write(encodeExecJson(EXEC_MSG.EXITED, summary));
  stream.end();

  if (!keepRemoteFiles) {
    rmSync(jobDir, { recursive: true, force: true });
  }
}

async function runExecRequest(
  stream: PipeStream,
  request: RemoteExecRequest,
  log: Log,
  activityLogPath?: string,
): Promise<void> {
  cleanupExpiredJobDirs();

  const startedAt = new Date().toISOString();
  const root = remoteJobsRoot();
  mkdirSync(root, { recursive: true, mode: 0o700 });
  const jobDir = join(root, request.jobId);
  mkdirSync(jobDir, { recursive: true, mode: 0o700 });
  const stdoutPath = join(jobDir, "stdout");
  const stderrPath = join(jobDir, "stderr");

  const stdoutWriteFd = openSync(stdoutPath, "w", 0o600);
  const stderrWriteFd = openSync(stderrPath, "w", 0o600);
  const stdoutReadFd = openSync(stdoutPath, "r");
  const stderrReadFd = openSync(stderrPath, "r");

  const env = captureLoginEnv();
  const shell =
    process.platform === "darwin" ? env.SHELL || "/bin/zsh" : "/bin/sh";
  const cwd = request.cwd ?? homedir();

  let child: ReturnType<typeof spawn>;
  try {
    child = spawn(shell, ["-c", request.command], {
      cwd,
      env,
      // Detached in its own session with file-backed stdio: if the sandbox
      // closes and the pipe drops, we stop streaming while keeping the remote
      // process alive without SIGPIPE.
      detached: true,
      stdio: ["ignore", stdoutWriteFd, stderrWriteFd],
    });
  } catch (error) {
    closeSync(stdoutWriteFd);
    closeSync(stderrWriteFd);
    closeSync(stdoutReadFd);
    closeSync(stderrReadFd);
    rmSync(jobDir, { recursive: true, force: true });
    const message = error instanceof Error ? error.message : String(error);
    appendPipeActivityRecord(
      {
        id: request.jobId,
        kind: "exec",
        status: "failed",
        ...(request.reason ? { reason: request.reason } : {}),
        ...(request.threadId ? { threadId: request.threadId } : {}),
        ...(request.threadTitle ? { threadTitle: request.threadTitle } : {}),
        command: request.command,
        cwd,
        startedAt,
        finishedAt: new Date().toISOString(),
        error: message,
      },
      activityLogPath,
    );
    if (!stream.closed) {
      await stream
        .write(
          encodeExecJson(EXEC_MSG.ERROR, { message } satisfies RemoteExecError),
        )
        .catch(() => {});
      stream.end();
    }
    return;
  }

  // Child owns its inherited write descriptors; close our copies so EOF works
  // cleanly once the child exits and nothing leaks on early disconnect.
  closeSync(stdoutWriteFd);
  closeSync(stderrWriteFd);
  child.unref();

  appendPipeActivityRecord(
    {
      id: request.jobId,
      kind: "exec",
      status: "running",
      ...(request.reason ? { reason: request.reason } : {}),
      ...(request.threadId ? { threadId: request.threadId } : {}),
      ...(request.threadTitle ? { threadTitle: request.threadTitle } : {}),
      command: request.command,
      cwd,
      pid: child.pid,
      startedAt,
      remoteStdoutPath: stdoutPath,
      remoteStderrPath: stderrPath,
    },
    activityLogPath,
  );

  const stdoutTail: StreamTailState = {
    kind: "stdout",
    tag: EXEC_MSG.STDOUT,
    path: stdoutPath,
    fd: stdoutReadFd,
    offset: 0,
    truncated: false,
  };
  const stderrTail: StreamTailState = {
    kind: "stderr",
    tag: EXEC_MSG.STDERR,
    path: stderrPath,
    fd: stderrReadFd,
    offset: 0,
    truncated: false,
  };

  let exited = false;
  let exitCode: number | null = null;
  let exitSignal: string | null = null;
  let spawnError: string | null = null;
  let wakeWaiter: (() => void) | null = null;
  let activityFinished = false;
  let detached = false;

  const wake = () => {
    const fn = wakeWaiter;
    wakeWaiter = null;
    fn?.();
  };

  child.once("error", (err) => {
    spawnError = err.message;
    exited = true;
    if (detached && !activityFinished) {
      activityFinished = true;
      recordExecFinishedActivity({
        jobId: request.jobId,
        startedAt,
        stdoutPath,
        stderrPath,
        stdoutTruncated: stdoutTail.truncated,
        stderrTruncated: stderrTail.truncated,
        exitCode: null,
        terminatedBy: null,
        error: err.message,
        activityLogPath,
      });
    }
    wake();
  });

  child.once("exit", (code, signal) => {
    exitCode = code;
    exitSignal = signal;
    exited = true;
    if (detached && !activityFinished) {
      activityFinished = true;
      recordExecFinishedActivity({
        jobId: request.jobId,
        startedAt,
        stdoutPath,
        stderrPath,
        stdoutTruncated: stdoutTail.truncated,
        stderrTruncated: stderrTail.truncated,
        exitCode: code,
        terminatedBy: signal,
        activityLogPath,
      });
    }
    wake();
  });

  const previousHandlers = stream.handlers;
  stream.handlers = {
    onData: (chunk) => {
      previousHandlers?.onData(chunk);
    },
    onEnd: () => {
      previousHandlers?.onEnd();
    },
    onReset: (message) => {
      previousHandlers?.onReset(message);
      wake();
    },
  };

  try {
    if (child.pid !== undefined && !stream.closed) {
      const started: RemoteExecStarted = {
        pid: child.pid,
        remoteStdoutPath: stdoutPath,
        remoteStderrPath: stderrPath,
      };
      log(`stream ${stream.id}: exec job=${request.jobId} pid=${child.pid}`);
      await stream.write(encodeExecJson(EXEC_MSG.STARTED, started));
    }

    while (!stream.closed) {
      await pumpFileTail(stdoutTail, stream, request.maxTransferBytes);
      await pumpFileTail(stderrTail, stream, request.maxTransferBytes);
      if (exited || stream.closed) {
        break;
      }
      await new Promise<void>((resolve) => {
        const timer = setTimeout(() => {
          wakeWaiter = null;
          resolve();
        }, FILE_TAIL_INTERVAL_MS);
        wakeWaiter = () => {
          clearTimeout(timer);
          resolve();
        };
      });
    }

    if (stream.closed) {
      // Sandbox disconnected: stop streaming immediately and keep the detached
      // remote process alive.
      detached = true;
      log(
        `stream ${stream.id}: peer closed, detaching from job=${request.jobId}`,
      );
      return;
    }

    await finishExecStream({
      jobId: request.jobId,
      startedAt,
      stream,
      stdoutTail,
      stderrTail,
      maxTransferBytes: request.maxTransferBytes,
      spawnError,
      exitCode,
      terminatedBy: exitSignal,
      jobDir,
      activityLogPath,
      onActivityFinished: () => {
        activityFinished = true;
      },
    });
  } catch (error) {
    if (!stream.closed) {
      const message = error instanceof Error ? error.message : String(error);
      stream.reset(`exec failed: ${message}`);
    }
  } finally {
    closeSync(stdoutReadFd);
    closeSync(stderrReadFd);
  }
}

export function serveExecStream(
  connection: PipeConnection,
  stream: PipeStream,
  log: Log,
  activityLogPath?: string,
): void {
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  let dispatched = false;

  const dispatch = () => {
    if (dispatched) return;
    dispatched = true;
    const raw = Buffer.concat(chunks).toString("utf8").trim();
    const request = parseRemoteExecRequest(raw);
    if (!request) {
      stream.reset("Invalid remote exec request");
      return;
    }
    runExecRequest(stream, request, log, activityLogPath).catch(
      (error: unknown) => {
        if (!stream.closed) {
          const message =
            error instanceof Error ? error.message : String(error);
          stream.reset(`exec failed: ${message}`);
        }
      },
    );
  };

  stream.handlers = {
    onData: (chunk) => {
      if (dispatched) {
        stream.consumed(chunk.byteLength);
        return;
      }
      totalBytes += chunk.byteLength;
      if (totalBytes > MAX_EXEC_REQUEST_BYTES) {
        stream.reset("Remote exec request too large");
        return;
      }
      chunks.push(chunk);
      stream.consumed(chunk.byteLength);
      if (chunk.includes(0x0a)) {
        dispatch();
      }
    },
    onEnd: () => {
      dispatch();
    },
    onReset: () => {
      dispatched = true;
    },
  };
  connection.accept(stream);
}

function createRsyncActivityTracker(
  args: readonly string[],
  reason?: string,
  threadId?: string,
  threadTitle?: string,
  activityLogPath?: string,
) {
  const id = randomUUID();
  const startedAt = new Date().toISOString();
  const { kind, targetPath } = parseRsyncActivityMeta(args);
  const pathField =
    targetPath === undefined
      ? {}
      : kind === "upload"
        ? { destination: targetPath }
        : { source: targetPath };
  const metaFields = {
    ...(reason ? { reason } : {}),
    ...(threadId ? { threadId } : {}),
    ...(threadTitle ? { threadTitle } : {}),
  };
  let bytesTransferred = 0;
  let done = false;

  appendPipeActivityRecord(
    { id, kind, status: "running", ...metaFields, ...pathField, startedAt },
    activityLogPath,
  );

  return {
    kind,
    addBytes: (n: number) => {
      bytesTransferred += n;
    },
    finish: (ok: boolean, error?: string) => {
      if (done) return;
      done = true;
      appendPipeActivityRecord(
        {
          id,
          kind,
          status: ok ? "succeeded" : "failed",
          ...metaFields,
          ...pathField,
          bytesTransferred,
          startedAt,
          finishedAt: new Date().toISOString(),
          ...(error ? { error } : {}),
        },
        activityLogPath,
      );
    },
  };
}

export function serveRsyncStream(
  connection: PipeConnection,
  stream: PipeStream,
  args: readonly string[] | undefined,
  log: Log,
  activityLogPath?: string,
  reason?: string,
  threadId?: string,
  threadTitle?: string,
): void {
  if (!args || args.length === 0 || args[0] !== "--server") {
    stream.reset("Remote rsync stream requires --server arguments");
    return;
  }
  const tracker = createRsyncActivityTracker(
    args,
    reason,
    threadId,
    threadTitle,
    activityLogPath,
  );
  const env = captureLoginEnv();
  let child: ReturnType<typeof spawn>;
  try {
    child = spawn("rsync", [...args], {
      env,
      shell: false,
      stdio: ["pipe", "pipe", "pipe"],
    });
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    tracker.finish(false, message);
    stream.reset(`Could not start rsync: ${message}`);
    return;
  }

  const stdin = child.stdin;
  const stdout = child.stdout;
  const stderr = child.stderr;
  if (!stdin || !stdout || !stderr) {
    child.kill("SIGTERM");
    tracker.finish(false, "rsync stdio unavailable");
    stream.reset("rsync stdio unavailable");
    return;
  }

  let stderrTail = "";
  stderr.on("data", (chunk: Buffer) => {
    if (stderrTail.length < 4096) {
      stderrTail += chunk.toString("utf8");
    }
  });

  log(`stream ${stream.id}: rsync (${args.length} args)`);
  const writeToStdin = deliverTo(stdin, stream);
  stream.handlers = {
    onData: (chunk) => {
      if (tracker.kind === "upload") {
        tracker.addBytes(chunk.byteLength);
      }
      writeToStdin(chunk);
    },
    onEnd: () => {
      stdin.end();
    },
    onReset: (message) => {
      tracker.finish(false, message);
      child.kill("SIGTERM");
    },
  };

  stdin.on("error", () => {
    // rsync can exit before reading trailing bytes; exit handler reports status.
  });

  child.once("error", (error) => {
    tracker.finish(false, error.message);
    stream.reset(`rsync failed: ${error.message}`);
  });

  child.once("exit", (code, signal) => {
    const ok = code === 0 && signal === null;
    const errText =
      stderrTail.trim() ||
      (signal
        ? `terminated by ${signal}`
        : code !== null && code !== 0
          ? `rsync exited with code ${code}`
          : undefined);
    tracker.finish(ok, ok ? undefined : errText);
  });

  connection.accept(stream);

  void pumpToStream(stdout, stream, {
    end: true,
    onBytes:
      tracker.kind === "download"
        ? (n) => {
            tracker.addBytes(n);
          }
        : undefined,
  })
    .then(() => {
      // Wait briefly for child exit so stderr diagnostics surface if needed.
    })
    .catch((error: unknown) => {
      const message = error instanceof Error ? error.message : String(error);
      const detail = stderrTail.trim()
        ? `rsync failed: ${stderrTail.trim()}`
        : `rsync closed: ${message}`;
      tracker.finish(false, detail);
      stream.reset(detail);
    });
}
