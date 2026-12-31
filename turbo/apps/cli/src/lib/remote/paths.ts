import { mkdirSync, renameSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { RemoteJobStatus } from "./job";

export function remoteRootDir(): string {
  return join(tmpdir(), "okou-remote");
}

export function deviceDir(deviceId: string): string {
  return join(remoteRootDir(), deviceId);
}

export function daemonSocketPath(deviceId: string): string {
  return join(deviceDir(deviceId), "d.sock");
}

export function daemonLogPath(deviceId: string): string {
  return join(deviceDir(deviceId), "daemon.log");
}

export function daemonLockPath(deviceId: string): string {
  return join(deviceDir(deviceId), "daemon.lock");
}

export interface JobFilePaths {
  readonly dir: string;
  readonly stdout: string;
  readonly stderr: string;
  readonly status: string;
}

export function jobFilePaths(deviceId: string, jobId: string): JobFilePaths {
  const dir = join(deviceDir(deviceId), jobId);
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
