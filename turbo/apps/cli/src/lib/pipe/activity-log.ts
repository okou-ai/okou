import {
  appendFileSync,
  closeSync,
  mkdirSync,
  openSync,
  readFileSync,
  readSync,
  renameSync,
  statSync,
  writeFileSync,
} from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";

const MAX_ACTIVITY_LOG_BYTES = 1024 * 1024;
const COMPACT_RETAIN_LINES = 200;
export const MAX_INLINE_PREVIEW_BYTES = 64 * 1024;

export interface PipeActivityRecord {
  readonly id: string;
  readonly kind: "exec" | "upload" | "download" | "pipe";
  readonly status: "running" | "exited" | "succeeded" | "failed";
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
  readonly command?: string;
  readonly cwd?: string;
  readonly path?: string;
  readonly source?: string;
  readonly destination?: string;
  readonly bytesTransferred?: number;
  readonly host?: string;
  readonly port?: number;
  readonly pid?: number;
  readonly exitCode?: number | null;
  readonly terminatedBy?: string | null;
  readonly startedAt: string;
  readonly finishedAt?: string;
  readonly stdout?: string;
  readonly stderr?: string;
  readonly remoteStdoutPath?: string | null;
  readonly remoteStderrPath?: string | null;
  readonly stdoutTruncated?: boolean;
  readonly stderrTruncated?: boolean;
  readonly error?: string;
}

export function defaultPipeActivityLogPath(): string {
  return join(homedir(), ".okou", "pipe", "activity.jsonl");
}

function compactActivityLogIfNeeded(logPath: string): void {
  const size = statSync(logPath).size;
  if (size <= MAX_ACTIVITY_LOG_BYTES) {
    return;
  }
  const lines = readFileSync(logPath, "utf8")
    .split("\n")
    .filter((line) => {
      return line.length > 0;
    });
  const kept = `${lines.slice(-COMPACT_RETAIN_LINES).join("\n")}\n`;
  const tmpPath = `${logPath}.${process.pid}.tmp`;
  writeFileSync(tmpPath, kept, { mode: 0o600 });
  renameSync(tmpPath, logPath);
}

/**
 * Best-effort append of a structured activity record for Okou Desktop's
 * native Logs view (`~/.okou/pipe/activity.jsonl`). Never throws.
 */
export function appendPipeActivityRecord(
  record: PipeActivityRecord,
  logPath = defaultPipeActivityLogPath(),
): void {
  try {
    mkdirSync(dirname(logPath), { recursive: true, mode: 0o700 });
    const { terminatedBy, ...rest } = record;
    const payload: Record<string, unknown> = { ...rest };
    if (terminatedBy !== undefined && terminatedBy !== null) {
      payload.signal = terminatedBy;
    }
    appendFileSync(logPath, `${JSON.stringify(payload)}\n`, { mode: 0o600 });
    compactActivityLogIfNeeded(logPath);
  } catch {
    // Logging must never interrupt remote execution or file transfers.
  }
}

export function readBoundedTextPreview(
  filePath: string,
  maxBytes = MAX_INLINE_PREVIEW_BYTES,
): string | undefined {
  let fd: number | null = null;
  try {
    fd = openSync(filePath, "r");
    const buf = Buffer.allocUnsafe(maxBytes);
    const bytesRead = readSync(fd, buf, 0, maxBytes, 0);
    if (bytesRead <= 0) {
      return undefined;
    }
    return buf.subarray(0, bytesRead).toString("utf8");
  } catch {
    return undefined;
  } finally {
    if (fd !== null) {
      try {
        closeSync(fd);
      } catch {
        // Ignore close errors.
      }
    }
  }
}

export function parseRsyncActivityMeta(args: readonly string[]): {
  readonly kind: "upload" | "download";
  readonly targetPath: string | undefined;
} {
  const kind = args.includes("--sender") ? "download" : "upload";
  const dotIndex = args.indexOf(".");
  if (dotIndex !== -1) {
    const candidate = args[dotIndex + 1];
    if (candidate && !candidate.startsWith("-")) {
      return { kind, targetPath: candidate };
    }
  }
  const last = args[args.length - 1];
  if (last && last !== "." && !last.startsWith("-")) {
    return { kind, targetPath: last };
  }
  return { kind, targetPath: undefined };
}
