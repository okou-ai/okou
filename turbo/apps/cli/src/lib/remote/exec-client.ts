import { createConnection } from "node:net";
import {
  DEFAULT_DISPLAY_MAX_BYTES,
  DEFAULT_EXEC_WAIT_SECONDS,
  DEFAULT_TRANSFER_MAX_BYTES,
  type RemoteJobStatus,
} from "./job";
import {
  ensureRemoteDaemon,
  type DaemonExecEvent,
  type DaemonRequest,
} from "./daemon";

export type RemoteExecOptions = (
  | {
      readonly deviceId: string;
      readonly service?: "control" | "shared-control";
    }
  | { readonly threadId: string }
) & {
  readonly command: string;
  readonly cwd?: string;
  readonly reason?: string;
  readonly waitSeconds?: number;
  readonly maxOutputBytes?: number;
  readonly maxTransferBytes?: number;
  readonly outFile?: string;
  readonly socketPath?: string;
};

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
): string | null {
  const paths = [remoteStdoutPath, remoteStderrPath].filter(Boolean);
  if (paths.length === 0) return null;
  return `[okou remote exec: partial output. Full output on device: ${paths.join(", ")} — inspect via \`okou remote exec\` (grep/sed/tail) or fetch with \`okou remote download\`]`;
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
  // A raw file export and an explicit transfer cap keep streaming original bytes.
  // Older nodes ignore previewBytes and still honor the per-stream limit.
  const previewBytes =
    options.outFile === undefined && options.maxTransferBytes === undefined
      ? DEFAULT_DISPLAY_MAX_BYTES
      : undefined;
  const maxTransferBytes =
    options.maxTransferBytes ?? previewBytes ?? DEFAULT_TRANSFER_MAX_BYTES;
  const sockPath =
    options.socketPath ??
    (await ("threadId" in options
      ? ensureRemoteDaemon(options.threadId, "thread-exec")
      : ensureRemoteDaemon(options.deviceId, options.service ?? "control")));

  const stdoutPreview: Buffer[] = [];
  const stderrPreview: Buffer[] = [];
  let displayedBytes = 0;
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

    const detachNow = () => {
      writePreviewBuffers(
        Buffer.concat(stdoutPreview),
        Buffer.concat(stderrPreview),
        true,
      );
      const pidLabel = remotePid !== null ? `pid=${remotePid}, ` : "";
      console.error(
        `[okou remote exec: still running after ${waitSeconds}s (${pidLabel}job=${jobId}). Check ${statusPath} for exit and remote paths. Output on completion: ${stdoutPath}, ${stderrPath}]`,
      );
      const remoteHint = formatRemoteTruncationHint(
        remoteStdoutTruncatedPath,
        remoteStderrTruncatedPath,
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
      const remoteHint = formatRemoteTruncationHint(
        status.remoteStdoutPath,
        status.remoteStderrPath,
      );
      if (displayTruncated || remoteHint) {
        const local = displayTruncated
          ? ` Received output: ${stdoutPath}, ${stderrPath}.`
          : "";
        console.error(
          `[okou remote exec: exited (code=${status.exitCode ?? "null"}, stdout=${status.stdoutBytes}B, stderr=${status.stderrBytes}B).${local}]`,
        );
      }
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
            displayedBytes,
            bytes,
            maxOutputBytes,
          );
          displayedBytes = added.nextBytes;
          if (added.exceeded) {
            displayTruncated = true;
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
          fail(
            new Error(
              remotePid === null
                ? event.message
                : `${event.message}. Command outcome unknown (pid=${remotePid}). Check the device before retrying.`,
            ),
          );
          return;
      }
    };

    const startWaitTimer = () => {
      if (waitTimer || settled) return;
      waitTimer = setTimeout(
        () => {
          if (jobId) {
            detachNow();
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
        ...(previewBytes === undefined ? {} : { previewBytes }),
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
          new Error(
            `Remote daemon disconnected. Command outcome unknown. Check ${statusPath || "the device"} before retrying.`,
          ),
        );
      }
    });
  });
}
