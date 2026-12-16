import { command } from "ccstate";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import type { RunnerControlTarget } from "../external/runner-control";
import { extractCodexAccountEmailFromIdToken } from "./codex-auth-json-parser";
import {
  parseCodexResetCreditDetailsJson,
  type prepareCodexEphemeralResetCreditExpiry,
} from "./codex-reset-credit-expiry.service";
import {
  createCodexUsageRequestError,
  parseCodexUsageResponseJson,
  type CodexUsageMetadata,
} from "./codex-usage.service";
import {
  BEARER_HEADER_PREFIX,
  dispatchEphemeralUsageTaskAttempt,
  GUEST_AGENT_BINARY,
  isValidEphemeralAccessToken,
  parseAndValidateEphemeralTaskResponse,
  selectOfficialEphemeralRunnerTargets$,
  shuffleRunnerTargets,
  type EphemeralEgressObservation,
  type EphemeralEgressRule,
  type EphemeralTaskRequest,
  type EphemeralTaskResponse,
  type EphemeralUsageMetrics,
} from "./ephemeral-subscription-usage-runner";

export { selectOfficialEphemeralRunnerTargets$ };

const CHATGPT_HOST = "chatgpt.com";
const CHATGPT_USAGE_PATH = "/backend-api/wham/usage";
const CHATGPT_RESET_CREDITS_PATH = "/backend-api/wham/rate-limit-reset-credits";
const MAX_ACCOUNT_ID_BYTES = 256;

type CodexEphemeralExpiry = ReturnType<
  typeof prepareCodexEphemeralResetCreditExpiry
>;

export type CodexEphemeralUsageMetrics = EphemeralUsageMetrics;

function isValidAccountId(value: string): boolean {
  if (
    value.length === 0 ||
    Buffer.byteLength(value, "utf8") > MAX_ACCOUNT_ID_BYTES
  ) {
    return false;
  }
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (code < 0x21 || code > 0x7e) {
      return false;
    }
  }
  return true;
}

function lastObservationForPath(
  requests: readonly EphemeralEgressObservation[],
  path: string,
): EphemeralEgressObservation | null {
  for (let i = requests.length - 1; i >= 0; i -= 1) {
    const entry = requests[i];
    if (
      entry &&
      entry.host === CHATGPT_HOST &&
      entry.method === "GET" &&
      entry.path === path
    ) {
      return entry;
    }
  }
  return null;
}

function buildEphemeralTaskRequest(args: {
  readonly taskId: string;
  readonly accountId: string;
  readonly accessToken: string;
  readonly excludeDetails: boolean;
  readonly taskTimeoutMs: number;
  readonly guestTimeoutMs: number;
}): EphemeralTaskRequest {
  const injectHeaders = {
    authorization: `${BEARER_HEADER_PREFIX}${args.accessToken}`,
    "chatgpt-account-id": args.accountId,
  };
  const baseRule = (exactPath: string): EphemeralEgressRule => {
    return {
      scheme: "https",
      host: CHATGPT_HOST,
      methods: ["GET"],
      exactPaths: [exactPath],
      injectHeaders,
      stripHeaders: ["cookie"],
      captureResponseBody: true,
    };
  };
  const rules: EphemeralEgressRule[] = [baseRule(CHATGPT_USAGE_PATH)];
  if (!args.excludeDetails) {
    rules.push(baseRule(CHATGPT_RESET_CREDITS_PATH));
  }
  const argv = [
    GUEST_AGENT_BINARY,
    "subscription-usage",
    "codex",
    "--account-id",
    args.accountId,
    ...(args.excludeDetails ? ["--exclude-reset-credit-details"] : []),
    "--timeout-ms",
    String(args.guestTimeoutMs),
  ];
  return {
    taskId: args.taskId,
    limits: {
      timeoutMs: args.taskTimeoutMs,
    },
    workload: {
      argv,
    },
    egress: {
      rules,
    },
    capture: {
      stdoutMaxBytes: 0,
      stderrMaxBytes: 0,
    },
  };
}

function recordFailedDetailsObservation(
  expiry: CodexEphemeralExpiry,
  excludeDetails: boolean,
  detailsObservation: EphemeralEgressObservation | null,
): void {
  if (!excludeDetails && detailsObservation) {
    expiry.afterDispatch({
      excludeDetails: false,
      egressObservation: detailsObservation,
    });
  }
}

// Trust only the Runner host proxy observation for upstream HTTP status so
// untrusted guest output never affects auth backoff or cache state.
function resolveErrorUpstreamStatus(
  usageObservation: EphemeralEgressObservation | null,
): number | null {
  if (
    usageObservation?.status !== null &&
    usageObservation?.status !== undefined &&
    usageObservation.status >= 400
  ) {
    return usageObservation.status;
  }
  return null;
}

function decodeObservedUsageResponse(args: {
  readonly task: EphemeralTaskResponse;
  readonly usageObservation: EphemeralEgressObservation | null;
  readonly detailsObservation: EphemeralEgressObservation | null;
  readonly excludeDetails: boolean;
  readonly expiry: CodexEphemeralExpiry;
  readonly idToken?: string | null;
}): CodexUsageMetadata {
  const {
    task,
    usageObservation,
    detailsObservation,
    excludeDetails,
    expiry,
    idToken,
  } = args;
  const recordDetailsFailure = () => {
    recordFailedDetailsObservation(expiry, excludeDetails, detailsObservation);
  };

  if (task.status !== "completed") {
    recordDetailsFailure();
    throw new Error(
      `Codex ephemeral usage task did not complete cleanly (status=${task.status}, exitCode=${String(task.exitCode)})`,
    );
  }

  const upstreamErrorStatus = resolveErrorUpstreamStatus(usageObservation);
  if (upstreamErrorStatus !== null) {
    recordDetailsFailure();
    throw createCodexUsageRequestError(upstreamErrorStatus);
  }

  if (task.exitCode !== 0) {
    recordDetailsFailure();
    throw new Error(
      `Codex ephemeral usage task exited with code ${String(task.exitCode)}`,
    );
  }

  if (usageObservation?.status !== 200) {
    recordDetailsFailure();
    throw new Error(
      "Codex ephemeral usage task completed without host-observed usage 200",
    );
  }

  if (
    usageObservation.responseBodyTruncated ||
    usageObservation.responseBody === undefined
  ) {
    recordDetailsFailure();
    throw new Error(
      "Codex ephemeral usage response body was unavailable or truncated",
    );
  }

  const observedAtMs = now();
  const parsedUsage = parseCodexUsageResponseJson(
    usageObservation.responseBody,
    observedAtMs,
    observedAtMs,
  );
  if (!parsedUsage) {
    recordDetailsFailure();
    throw new Error("Codex ephemeral usage response body shape unrecognized");
  }

  let detailsObserved = false;
  let parsedExpiresAt: Date | null = null;
  if (
    !excludeDetails &&
    detailsObservation?.status === 200 &&
    !detailsObservation.responseBodyTruncated &&
    detailsObservation.responseBody !== undefined
  ) {
    const parsedDetails = parseCodexResetCreditDetailsJson(
      detailsObservation.responseBody,
      observedAtMs,
    );
    if (parsedDetails.ok) {
      detailsObserved = true;
      parsedExpiresAt = parsedDetails.expiresAt;
    }
  }

  const nextExpiresAt = expiry.afterDispatch({
    excludeDetails,
    availableCount: parsedUsage.subscriptionResetCredits,
    egressObservation: detailsObservation,
    detailsObserved,
    parsedExpiresAt,
  });

  return {
    accountEmail: extractCodexAccountEmailFromIdToken(idToken),
    ...parsedUsage,
    subscriptionResetCreditsNextExpiresAt: nextExpiresAt,
  };
}

export const readCodexEphemeralUsage$ = command(
  async (
    { set },
    args: {
      readonly accessToken: string;
      readonly accountId: string;
      readonly idToken?: string | null;
      readonly expiry: CodexEphemeralExpiry;
      readonly runnerTargets?: readonly RunnerControlTarget[];
      readonly metrics?: CodexEphemeralUsageMetrics;
    },
    signal: AbortSignal,
  ): Promise<CodexUsageMetadata> => {
    signal.throwIfAborted();
    if (!isValidAccountId(args.accountId)) {
      throw new Error("Codex accountId is invalid for ephemeral usage task");
    }
    if (!isValidEphemeralAccessToken(args.accessToken)) {
      throw new Error("Codex accessToken is invalid for ephemeral usage task");
    }

    const candidateTargets =
      args.runnerTargets ??
      (await set(selectOfficialEphemeralRunnerTargets$, signal));
    if (candidateTargets.length === 0) {
      throw new Error(
        "No healthy official runner available for ephemeral Codex usage task",
      );
    }
    const targets = shuffleRunnerTargets(candidateTargets);

    const secret = env("OFFICIAL_RUNNER_SECRET");
    const { excludeDetails } = args.expiry.beforeDispatch({
      accountId: args.accountId,
      accessToken: args.accessToken,
    });

    const settledResponse = await dispatchEphemeralUsageTaskAttempt(
      {
        providerLabel: "Codex",
        targets,
        secret,
        buildRequest: ({ taskId, taskTimeoutMs, guestTimeoutMs }) => {
          return buildEphemeralTaskRequest({
            taskId,
            accountId: args.accountId,
            accessToken: args.accessToken,
            excludeDetails,
            taskTimeoutMs,
            guestTimeoutMs,
          });
        },
      },
      signal,
    );
    if (args.metrics) {
      args.metrics.isolatedLaunches += 1;
    }

    const task = await parseAndValidateEphemeralTaskResponse(
      {
        taskId: settledResponse.taskId,
        response: settledResponse.response,
        metrics: args.metrics,
      },
      signal,
    );
    const usageObservation = lastObservationForPath(
      task.egress.requests,
      CHATGPT_USAGE_PATH,
    );
    const detailsObservation = lastObservationForPath(
      task.egress.requests,
      CHATGPT_RESET_CREDITS_PATH,
    );
    if (excludeDetails && detailsObservation !== null) {
      throw new Error(
        "Codex ephemeral usage task contacted excluded reset-credit details endpoint",
      );
    }

    return decodeObservedUsageResponse({
      task,
      usageObservation,
      detailsObservation,
      excludeDetails,
      expiry: args.expiry,
      idToken: args.idToken,
    });
  },
);
