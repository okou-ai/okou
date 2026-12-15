export const DEFAULT_DISPLAY_MAX_BYTES = 16 * 1024;
export const DEFAULT_TRANSFER_MAX_BYTES = 2 * 1024 * 1024;
export const DEFAULT_EXEC_WAIT_SECONDS = 120;
export type RemoteJobState = "running" | "exited" | "failed";

export interface RemoteJobStatus {
  readonly jobId: string;
  readonly connectionId: string;
  readonly pid: number | null;
  readonly state: RemoteJobState;
  readonly exitCode: number | null;
  readonly signal: string | null;
  readonly stdoutBytes: number;
  readonly stderrBytes: number;
  readonly stdoutTruncatedRemote: boolean;
  readonly stderrTruncatedRemote: boolean;
  readonly remoteStdoutPath: string | null;
  readonly remoteStderrPath: string | null;
  readonly startedAt: string;
  readonly finishedAt: string | null;
  readonly error: string | null;
}
