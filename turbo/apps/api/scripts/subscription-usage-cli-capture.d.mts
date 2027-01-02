export interface CapturedWireRequest {
  readonly method: string;
  readonly url: string;
  readonly pathname: string;
  readonly host: string;
  readonly headers: Readonly<Record<string, string>>;
  readonly rawBody: string;
}

interface NormalizedWireRequest {
  readonly method: string;
  readonly url: string;
  readonly headers: Readonly<Record<string, string>>;
  readonly body: unknown;
}

export const DUMMY_CODEX_ACCESS_TOKEN: string;
export const DUMMY_CODEX_ACCOUNT_ID: string;
export const DUMMY_CODEX_IDEMPOTENCY_KEY: string;
export const DUMMY_CLAUDE_ACCESS_TOKEN: string;
export const DUMMY_AGY_ACCESS_TOKEN: string;

export const PARITY_STATIC_RESPONSES: ReadonlyMap<
  string,
  Record<string, unknown>
>;

export function syntheticCodexIdToken(): string;

export function createCodexUsageBody(
  nowSeconds?: number,
): Record<string, unknown>;

export function readBuildTemplateCliVersions(): Promise<{
  readonly claudeCodeVersion: string;
  readonly codexCliVersion: string;
  readonly agyVersion: string;
  readonly grokVersion: string;
}>;

export function readCliVersions(): Promise<{
  readonly pinned: Awaited<ReturnType<typeof readBuildTemplateCliVersions>>;
  readonly installed: {
    readonly codex: string;
    readonly claude: string;
    readonly agy: string;
    readonly grok: string;
  };
}>;

export function captureShippedCliUsageRequests(signal: AbortSignal): Promise<{
  readonly pinned: Awaited<ReturnType<typeof readCliVersions>>["pinned"];
  readonly codexCliRaw: readonly CapturedWireRequest[];
  readonly codexGuestRaw: readonly CapturedWireRequest[];
  readonly claudeCliRaw: readonly CapturedWireRequest[];
  readonly agyCliRaw: readonly CapturedWireRequest[];
  readonly grokCliRaw: readonly CapturedWireRequest[];
}>;

export function normalizeWireRequest(
  record: CapturedWireRequest,
): NormalizedWireRequest;
