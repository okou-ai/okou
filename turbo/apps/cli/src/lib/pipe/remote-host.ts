import { spawn, spawnSync } from "node:child_process";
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

async function finishExecStream(args: {
  readonly stream: PipeStream;
  readonly stdoutTail: StreamTailState;
  readonly stderrTail: StreamTailState;
  readonly maxTransferBytes: number;
  readonly spawnError: string | null;
  readonly exitCode: number | null;
  readonly terminatedBy: string | null;
  readonly jobDir: string;
}): Promise<void> {
  const { stream, stdoutTail, stderrTail, maxTransferBytes, jobDir } = args;
  await pumpFileTail(stdoutTail, stream, maxTransferBytes);
  await pumpFileTail(stderrTail, stream, maxTransferBytes);

  if (args.spawnError !== null) {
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
): Promise<void> {
  cleanupExpiredJobDirs();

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

  const wake = () => {
    const fn = wakeWaiter;
    wakeWaiter = null;
    fn?.();
  };

  child.once("error", (err) => {
    spawnError = err.message;
    exited = true;
    wake();
  });

  child.once("exit", (code, signal) => {
    exitCode = code;
    exitSignal = signal;
    exited = true;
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
      log(
        `stream ${stream.id}: peer closed, detaching from job=${request.jobId}`,
      );
      return;
    }

    await finishExecStream({
      stream,
      stdoutTail,
      stderrTail,
      maxTransferBytes: request.maxTransferBytes,
      spawnError,
      exitCode,
      terminatedBy: exitSignal,
      jobDir,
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
    runExecRequest(stream, request, log).catch((error: unknown) => {
      if (!stream.closed) {
        const message = error instanceof Error ? error.message : String(error);
        stream.reset(`exec failed: ${message}`);
      }
    });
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

export function serveRsyncStream(
  connection: PipeConnection,
  stream: PipeStream,
  args: readonly string[] | undefined,
  log: Log,
): void {
  if (!args || args.length === 0 || args[0] !== "--server") {
    stream.reset("Remote rsync stream requires --server arguments");
    return;
  }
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
    stream.reset(`Could not start rsync: ${message}`);
    return;
  }

  const stdin = child.stdin;
  const stdout = child.stdout;
  const stderr = child.stderr;
  if (!stdin || !stdout || !stderr) {
    child.kill("SIGTERM");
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
  stream.handlers = {
    onData: deliverTo(stdin, stream),
    onEnd: () => {
      stdin.end();
    },
    onReset: () => {
      child.kill("SIGTERM");
    },
  };

  stdin.on("error", () => {
    // rsync can exit before reading trailing bytes; exit handler reports status.
  });

  child.once("error", (error) => {
    stream.reset(`rsync failed: ${error.message}`);
  });

  connection.accept(stream);

  void pumpToStream(stdout, stream)
    .then(() => {
      // Wait briefly for child exit so stderr diagnostics surface if needed.
    })
    .catch((error: unknown) => {
      const message = error instanceof Error ? error.message : String(error);
      stream.reset(
        stderrTail.trim()
          ? `rsync failed: ${stderrTail.trim()}`
          : `rsync closed: ${message}`,
      );
    });
}
