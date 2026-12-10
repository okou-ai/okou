import { mkdirSync, renameSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { RemoteJobStatus } from "../pipe/remote-protocol";

export function remoteRootDir(): string {
  return join(tmpdir(), "okou-remote");
}

export function connectionDir(connectionId: string): string {
  return join(remoteRootDir(), connectionId);
}

export function daemonSocketPath(connectionId: string): string {
  return join(connectionDir(connectionId), "d.sock");
}

export function daemonLogPath(connectionId: string): string {
  return join(connectionDir(connectionId), "daemon.log");
}

export function daemonLockPath(connectionId: string): string {
  return join(connectionDir(connectionId), "daemon.lock");
}

export interface JobFilePaths {
  readonly dir: string;
  readonly stdout: string;
  readonly stderr: string;
  readonly status: string;
}

export function jobFilePaths(
  connectionId: string,
  jobId: string,
): JobFilePaths {
  const dir = join(connectionDir(connectionId), jobId);
  return {
    dir,
    stdout: join(dir, "stdout"),
    stderr: join(dir, "stderr"),
    status: join(dir, "status.json"),
  };
}

export function ensurePrivateDir(path: string): void {
  mkdirSync(path, { recursive: true, mode: 0o700 });
}

let statusWriteSeq = 0;

/** Atomically replaces status.json so concurrent readers never observe partial JSON. */
export function writeJobStatus(
  statusPath: string,
  status: RemoteJobStatus,
): void {
  statusWriteSeq += 1;
  const tmpPath = `${statusPath}.tmp.${process.pid}.${statusWriteSeq}`;
  writeFileSync(tmpPath, `${JSON.stringify(status, null, 2)}\n`, {
    mode: 0o600,
  });
  renameSync(tmpPath, statusPath);
}
