export interface GithubConnectParams {
  installationId: string;
  githubUserId: string;
  githubUsername?: string;
  timestamp: number;
  signature: string;
}

type GithubConnectParamErrorCode =
  | "incomplete"
  | "invalid_installation"
  | "invalid_signature"
  | "invalid_timestamp"
  | "invalid_user"
  | "invalid_username";

type ParsedGithubConnectParams =
  | { ok: true; params: GithubConnectParams }
  | { ok: false; error: { code: GithubConnectParamErrorCode } };

function normalizeGithubUsernameParam(
  value: string | null,
): string | undefined {
  const username = value?.trim().replace(/^@+/, "");
  return username || undefined;
}

function githubConnectParamError(
  code: GithubConnectParamErrorCode,
): ParsedGithubConnectParams {
  return { ok: false, error: { code } };
}

export function parseGithubConnectParams(
  searchParams: URLSearchParams,
): ParsedGithubConnectParams {
  const installationId = searchParams.get("installation")?.trim();
  const githubUserId = searchParams.get("ghUser")?.trim();
  const githubUsername = normalizeGithubUsernameParam(
    searchParams.get("ghLogin"),
  );
  const tsRaw = searchParams.get("ts")?.trim();
  const signature = searchParams.get("sig")?.trim();

  if (!installationId || !githubUserId || !tsRaw || !signature) {
    return githubConnectParamError("incomplete");
  }

  if (!/^\d+$/.test(installationId)) {
    return githubConnectParamError("invalid_installation");
  }

  if (!/^\d+$/.test(githubUserId)) {
    return githubConnectParamError("invalid_user");
  }

  if (!/^\d+$/.test(tsRaw)) {
    return githubConnectParamError("invalid_timestamp");
  }

  const timestamp = Number(tsRaw);
  if (!Number.isSafeInteger(timestamp) || timestamp <= 0) {
    return githubConnectParamError("invalid_timestamp");
  }

  if (!/^[0-9a-f]{64}$/i.test(signature)) {
    return githubConnectParamError("invalid_signature");
  }

  if (githubUsername && githubUsername.length > 255) {
    return githubConnectParamError("invalid_username");
  }

  const params = {
    installationId,
    githubUserId,
    ...(githubUsername ? { githubUsername } : {}),
    timestamp,
    signature,
  };

  return {
    ok: true,
    params,
  };
}
