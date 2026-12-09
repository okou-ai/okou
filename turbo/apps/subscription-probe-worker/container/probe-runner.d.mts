import type {
  ProbeCodexResetCreditConsumeRequest,
  ProbeCodexResetCreditConsumeResponse,
  ProbeUsageRequest,
  ProbeUsageResponse,
  ProbeUsageSnapshot,
} from "../src/protocol";

export interface ProbeRunnerOptions {
  readonly agyBin?: string;
  readonly claudeBin?: string;
  readonly codexBin?: string;
  readonly timeoutMs?: number;
}

export function parseAntigravityUsageOutput(
  stdout: string,
): ProbeUsageSnapshot | null;

export function probeAntigravityUsage(
  args: { readonly accessToken: string },
  options?: ProbeRunnerOptions,
): Promise<ProbeUsageResponse>;

export function parseClaudeUsagePayload(
  initResponse: unknown,
  usageResponse: unknown,
): ProbeUsageSnapshot | null;

export function probeClaudeCodeUsage(
  args: { readonly accessToken: string },
  options?: ProbeRunnerOptions,
): Promise<ProbeUsageResponse>;

export function parseCodexRateLimitsResult(
  result: unknown,
  idToken?: string | null,
): ProbeUsageSnapshot | null;

export function probeCodexUsage(
  args: {
    readonly accessToken: string;
    readonly accountId: string;
    readonly idToken?: string | null;
  },
  options?: ProbeRunnerOptions,
): Promise<ProbeUsageResponse>;

export function consumeCodexResetCredit(
  args: ProbeCodexResetCreditConsumeRequest,
  options?: ProbeRunnerOptions,
): Promise<ProbeCodexResetCreditConsumeResponse>;

export function runProbeUsage(
  request: ProbeUsageRequest,
  options?: ProbeRunnerOptions,
): Promise<ProbeUsageResponse>;
