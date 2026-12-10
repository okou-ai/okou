import { randomUUID } from "node:crypto";
import { writeFileSync } from "node:fs";
import { createConnection } from "node:net";
import {
  DEFAULT_DISPLAY_MAX_BYTES,
  DEFAULT_EXEC_WAIT_SECONDS,
  DEFAULT_TRANSFER_MAX_BYTES,
  type RemoteJobStatus,
} from "../pipe/remote-protocol";
import { executeSsh } from "../../commands/ssh/rpc";
import { printSshDiagnostics } from "../ssh-diagnostics";
import {
  ensureRemoteDaemon,
  type DaemonExecEvent,
  type DaemonRequest,
} from "./daemon";
import { ensurePrivateDir, jobFilePaths, writeJobStatus } from "./paths";

export interface RemoteExecOptions {
  readonly connectionId: string;
  readonly command: string;
  readonly cwd?: string;
  readonly reason?: string;
  readonly waitSeconds?: number;
  readonly maxOutputBytes?: number;
  readonly maxTransferBytes?: number;
  readonly outFile?: string;
  readonly socketPath?: string;
}

export interface RemoteExecOutcome {
  readonly exitCode: number;
  readonly detached: boolean;
  readonly jobId: string;
  readonly stdoutPath: string;
  readonly stderrPath: string;
  readonly statusPath: string;
  readonly status?: RemoteJobStatus;
}

function appendBounded(
  chunks: Buffer[],
  currentBytes: number,
  incoming: Buffer,
  limit: number,
): { readonly nextBytes: number; readonly exceeded: boolean } {
  if (incoming.byteLength === 0) {
    return { nextBytes: currentBytes, exceeded: false };
  }
  const remaining = limit - currentBytes;
  if (remaining <= 0) {
    return { nextBytes: currentBytes, exceeded: true };
  }
  if (incoming.byteLength <= remaining) {
    chunks.push(incoming);
    return {
      nextBytes: currentBytes + incoming.byteLength,
      exceeded: false,
    };
  }
  chunks.push(incoming.subarray(0, remaining));
  return { nextBytes: limit, exceeded: true };
}

function formatRemoteTruncationHint(
  remoteStdoutPath: string | null,
  remoteStderrPath: string | null,
  maxTransferBytes: number,
): string | null {
  const paths = [remoteStdoutPath, remoteStderrPath].filter(
    (item): item is string => {
      return Boolean(item);
    },
  );
  if (paths.length === 0) return null;
  return `[okou remote exec: remote output exceeded transfer limit (${maxTransferBytes}B); full remote output at ${paths.join(", ")} — inspect via \`okou remote exec\` (rg/sed/tail) or fetch with \`okou remote download\`]`;
}

function writePreviewBuffers(
  stdoutBuf: Buffer,
  stderrBuf: Buffer,
  ensureTrailingNewline: boolean,
): void {
  if (stdoutBuf.byteLength > 0) {
    process.stdout.write(stdoutBuf);
    if (ensureTrailingNewline && stdoutBuf[stdoutBuf.byteLength - 1] !== 0x0a) {
      process.stdout.write("\n");
    }
  }
  if (stderrBuf.byteLength > 0) {
    process.stderr.write(stderrBuf);
    if (ensureTrailingNewline && stderrBuf[stderrBuf.byteLength - 1] !== 0x0a) {
      process.stderr.write("\n");
    }
  }
}

function normalizeExitCode(code: number | null): number {
  if (code === null) return 1;
  return code <= 255 ? code : 1;
}

export async function runDesktopRemoteExec(
  options: RemoteExecOptions,
): Promise<RemoteExecOutcome> {
  const waitSeconds = options.waitSeconds ?? DEFAULT_EXEC_WAIT_SECONDS;
  const maxOutputBytes = options.maxOutputBytes ?? DEFAULT_DISPLAY_MAX_BYTES;
  const maxTransferBytes =
    options.maxTransferBytes ?? DEFAULT_TRANSFER_MAX_BYTES;
  const sockPath =
    options.socketPath ?? (await ensureRemoteDaemon(options.connectionId));

  const stdoutPreview: Buffer[] = [];
  const stderrPreview: Buffer[] = [];
  let previewBytes = 0;
  let displayTruncated = false;

  let jobId = "";
  let stdoutPath = "";
  let stderrPath = "";
  let statusPath = "";
  let remotePid: number | null = null;
  let remoteStdoutTruncatedPath: string | null = null;
  let remoteStderrTruncatedPath: string | null = null;
  let finalStatus: RemoteJobStatus | undefined;

  return new Promise<RemoteExecOutcome>((resolve, reject) => {
    const socket = createConnection({ path: sockPath });
    let lineBuf = "";
    let settled = false;

    let waitTimer: ReturnType<typeof setTimeout> | null = null;

    const finish = (outcome: RemoteExecOutcome) => {
      if (settled) return;
      settled = true;
      if (waitTimer) clearTimeout(waitTimer);
      socket.destroy();
      resolve(outcome);
    };

    const fail = (error: Error) => {
      if (settled) return;
      settled = true;
      if (waitTimer) clearTimeout(waitTimer);
      socket.destroy();
      reject(error);
    };

    const detachNow = (reason: "wait_elapsed" | "output_limit") => {
      writePreviewBuffers(
        Buffer.concat(stdoutPreview),
        Buffer.concat(stderrPreview),
        true,
      );
      const pidLabel = remotePid !== null ? `pid=${remotePid}, ` : "";
      const summaryReason =
        reason === "output_limit"
          ? `output exceeded ${maxOutputBytes}B`
          : `still running after ${waitSeconds}s`;
      console.error(
        `[okou remote exec: ${summaryReason} (${pidLabel}job=${jobId}); live output continues to ${stdoutPath}, ${stderrPath} and status at ${statusPath}]`,
      );
      const remoteHint = formatRemoteTruncationHint(
        remoteStdoutTruncatedPath,
        remoteStderrTruncatedPath,
        maxTransferBytes,
      );
      if (remoteHint) console.error(remoteHint);
      finish({
        exitCode: 0,
        detached: true,
        jobId,
        stdoutPath,
        stderrPath,
        statusPath,
      });
    };

    const handleExited = (status: RemoteJobStatus) => {
      finalStatus = status;
      writePreviewBuffers(
        Buffer.concat(stdoutPreview),
        Buffer.concat(stderrPreview),
        false,
      );
      if (displayTruncated) {
        console.error(
          `[okou remote exec: exited (code=${status.exitCode ?? "null"}, stdout=${status.stdoutBytes}B, stderr=${status.stderrBytes}B); full output at ${stdoutPath}, ${stderrPath} and status at ${statusPath}]`,
        );
      }
      const remoteHint = formatRemoteTruncationHint(
        status.remoteStdoutPath,
        status.remoteStderrPath,
        maxTransferBytes,
      );
      if (remoteHint) console.error(remoteHint);
      finish({
        exitCode: normalizeExitCode(status.exitCode),
        detached: false,
        jobId,
        stdoutPath,
        stderrPath,
        statusPath,
        status: finalStatus,
      });
    };

    const handleEvent = (event: DaemonExecEvent) => {
      switch (event.type) {
        case "created":
          jobId = event.jobId;
          stdoutPath = event.stdoutPath;
          stderrPath = event.stderrPath;
          statusPath = event.statusPath;
          startWaitTimer();
          return;
        case "started":
          remotePid = event.pid;
          return;
        case "data": {
          const bytes = Buffer.from(event.base64, "base64");
          const target =
            event.stream === "stdout" ? stdoutPreview : stderrPreview;
          const added = appendBounded(
            target,
            previewBytes,
            bytes,
            maxOutputBytes,
          );
          previewBytes = added.nextBytes;
          if (added.exceeded) {
            displayTruncated = true;
            detachNow("output_limit");
          }
          return;
        }
        case "truncated":
          if (event.stream === "stdout") {
            remoteStdoutTruncatedPath = event.remotePath;
          } else {
            remoteStderrTruncatedPath = event.remotePath;
          }
          return;
        case "exited":
          handleExited(event.status);
          return;
        case "error":
          fail(new Error(event.message));
          return;
      }
    };

    const startWaitTimer = () => {
      if (waitTimer || settled) return;
      waitTimer = setTimeout(
        () => {
          if (jobId) {
            detachNow("wait_elapsed");
          }
        },
        Math.max(0, waitSeconds) * 1000,
      );
    };

    socket.once("connect", () => {
      const req: DaemonRequest = {
        type: "exec",
        command: options.command,
        ...(options.cwd !== undefined ? { cwd: options.cwd } : {}),
        ...(options.reason !== undefined ? { reason: options.reason } : {}),
        maxTransferBytes,
        ...(options.outFile !== undefined ? { outFile: options.outFile } : {}),
      };
      socket.write(`${JSON.stringify(req)}\n`);
    });

    socket.on("data", (chunk) => {
      if (settled) return;
      lineBuf += chunk.toString("utf8");
      let idx = lineBuf.indexOf("\n");
      while (idx !== -1 && !settled) {
        const line = lineBuf.slice(0, idx).trim();
        lineBuf = lineBuf.slice(idx + 1);
        idx = lineBuf.indexOf("\n");
        if (!line) continue;
        handleEvent(JSON.parse(line) as DaemonExecEvent);
      }
    });

    socket.once("error", (error) => {
      fail(error);
    });

    socket.once("close", () => {
      if (!settled) {
        fail(
          new Error("Remote daemon connection closed before exec completed"),
        );
      }
    });
  });
}

function posixSingleQuote(value: string): string {
  return `'${value.replaceAll("'", "'\\''")}'`;
}

/** Runs a one-shot command on an SSH connection with matching raw output & file truncation UX. */
export async function runSshRemoteExec(
  options: RemoteExecOptions,
): Promise<RemoteExecOutcome> {
  const maxOutputBytes = options.maxOutputBytes ?? DEFAULT_DISPLAY_MAX_BYTES;
  const effectiveCommand = options.cwd
    ? `cd ${posixSingleQuote(options.cwd)} && ${options.command}`
    : options.command;
  const jobId = randomUUID();
  const paths = jobFilePaths(options.connectionId, jobId);
  ensurePrivateDir(paths.dir);

  const startedAt = new Date().toISOString();
  const result = await executeSsh(options.connectionId, effectiveCommand, true);

  if (result.type !== "finished") {
    printSshDiagnostics(result);
    const errorMessage =
      result.type === "failed"
        ? `SSH failed: ${result.failure_reason}; effects=${result.effects}`
        : `SSH helper failed: ${result.code}; delivery=${result.delivery}`;
    writeJobStatus(paths.status, {
      jobId,
      connectionId: options.connectionId,
      pid: null,
      state: "failed",
      exitCode: null,
      signal: null,
      stdoutBytes: 0,
      stderrBytes: 0,
      stdoutTruncatedRemote: false,
      stderrTruncatedRemote: false,
      remoteStdoutPath: null,
      remoteStderrPath: null,
      startedAt,
      finishedAt: new Date().toISOString(),
      error: errorMessage,
    });
    console.error(errorMessage);
    return {
      exitCode: 1,
      detached: false,
      jobId,
      stdoutPath: paths.stdout,
      stderrPath: paths.stderr,
      statusPath: paths.status,
    };
  }

  const stdoutBuf = Buffer.from(result.stdout_base64 ?? "", "base64");
  const stderrBuf = Buffer.from(result.stderr_base64 ?? "", "base64");
  writeFileSync(paths.stdout, stdoutBuf, { mode: 0o600 });
  writeFileSync(paths.stderr, stderrBuf, { mode: 0o600 });
  if (options.outFile) {
    writeFileSync(options.outFile, stdoutBuf, { mode: 0o600 });
  }

  const exitCode =
    result.exit.type === "status" ? normalizeExitCode(result.exit.code) : 1;
  const status: RemoteJobStatus = {
    jobId,
    connectionId: options.connectionId,
    pid: null,
    state: "exited",
    exitCode: result.exit.type === "status" ? result.exit.code : null,
    signal: result.exit.type === "signal" ? result.exit.signal : null,
    stdoutBytes: stdoutBuf.byteLength,
    stderrBytes: stderrBuf.byteLength,
    stdoutTruncatedRemote: result.stdout_truncated,
    stderrTruncatedRemote: result.stderr_truncated,
    remoteStdoutPath: null,
    remoteStderrPath: null,
    startedAt,
    finishedAt: new Date().toISOString(),
    error: null,
  };
  writeJobStatus(paths.status, status);

  const totalBytes = stdoutBuf.byteLength + stderrBuf.byteLength;
  if (totalBytes <= maxOutputBytes) {
    writePreviewBuffers(stdoutBuf, stderrBuf, false);
  } else {
    const stdoutHead = stdoutBuf.subarray(0, maxOutputBytes);
    const remaining = Math.max(0, maxOutputBytes - stdoutHead.byteLength);
    const stderrHead = stderrBuf.subarray(0, remaining);
    writePreviewBuffers(stdoutHead, stderrHead, true);
    console.error(
      `[okou remote exec: output exceeded ${maxOutputBytes}B (code=${status.exitCode ?? "null"}, stdout=${stdoutBuf.byteLength}B, stderr=${stderrBuf.byteLength}B); full output saved to ${paths.stdout}, ${paths.stderr} and status at ${paths.status}]`,
    );
  }

  if (result.stdout_truncated || result.stderr_truncated) {
    console.error(
      "[okou remote exec: SSH stream reached helper per-stream limit; inspect remotely or fetch via `okou remote download`]",
    );
  }

  return {
    exitCode,
    detached: false,
    jobId,
    stdoutPath: paths.stdout,
    stderrPath: paths.stderr,
    statusPath: paths.status,
    status,
  };
}
