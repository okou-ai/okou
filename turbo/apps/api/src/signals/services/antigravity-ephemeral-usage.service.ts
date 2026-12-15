import { command } from "ccstate";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import type { RunnerControlTarget } from "../external/runner-control";
import {
  AntigravityCloudCodeForbiddenError,
  combineAntigravitySubscriptionMetadata,
  createAntigravityUsageStatusError,
  parseAntigravityCloudCodeForbiddenReason,
  parseAntigravityLoadCodeAssistJson,
  parseAntigravityQuotaSummaryJson,
  type AntigravitySubscriptionMetadata,
  type CloudCodeMethod,
} from "./antigravity-usage.service";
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

const CLOUD_CODE_HOST = "daily-cloudcode-pa.googleapis.com";
const GOOGLE_USERINFO_HOST = "www.googleapis.com";
const LOAD_CODE_ASSIST_PATH = "/v1internal:loadCodeAssist";
const QUOTA_SUMMARY_PATH = "/v1internal:retrieveUserQuotaSummary";
const FETCH_AVAILABLE_MODELS_PATH = "/v1internal:fetchAvailableModels";
const FETCH_USER_INFO_PATH = "/v1internal:fetchUserInfo";
const GOOGLE_USERINFO_PATH = "/oauth2/v2/userinfo";

function buildAntigravityEphemeralTaskRequest(args: {
  readonly taskId: string;
  readonly accessToken: string;
  readonly taskTimeoutMs: number;
  readonly guestTimeoutMs: number;
}): EphemeralTaskRequest {
  const injectHeaders = {
    authorization: `${BEARER_HEADER_PREFIX}${args.accessToken}`,
  };
  const cloudCodeRule = (
    exactPath: string,
    captureResponseBody: boolean,
  ): EphemeralEgressRule => {
    return {
      scheme: "https",
      host: CLOUD_CODE_HOST,
      methods: ["POST"],
      exactPaths: [exactPath],
      injectHeaders,
      stripHeaders: ["cookie"],
      ...(captureResponseBody ? { captureResponseBody: true } : {}),
    };
  };
  const rules: EphemeralEgressRule[] = [
    cloudCodeRule(LOAD_CODE_ASSIST_PATH, true),
    cloudCodeRule(QUOTA_SUMMARY_PATH, true),
    cloudCodeRule(FETCH_AVAILABLE_MODELS_PATH, false),
    cloudCodeRule(FETCH_USER_INFO_PATH, false),
    {
      scheme: "https",
      host: GOOGLE_USERINFO_HOST,
      methods: ["GET"],
      exactPaths: [GOOGLE_USERINFO_PATH],
      injectHeaders,
      stripHeaders: ["cookie"],
    },
  ];
  return {
    taskId: args.taskId,
    limits: {
      timeoutMs: args.taskTimeoutMs,
    },
    workload: {
      argv: [
        GUEST_AGENT_BINARY,
        "subscription-usage",
        "antigravity",
        "--timeout-ms",
        String(args.guestTimeoutMs),
      ],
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

/**
 * `agy usage --json` issues repeated loadCodeAssist and retrieveUserQuotaSummary
 * calls. Under the host MITM's total captured body cap, prefer the latest
 * non-truncated observation matching the latest observed status so a truncated
 * later repeat does not discard an earlier full body for the same status.
 */
function selectBestCloudCodeObservation(
  requests: readonly EphemeralEgressObservation[],
  path: string,
): EphemeralEgressObservation | null {
  const matching = requests.filter((entry) => {
    return (
      entry.host === CLOUD_CODE_HOST &&
      entry.method === "POST" &&
      entry.path === path
    );
  });
  const latest = matching.at(-1);
  if (!latest) {
    return null;
  }
  if (
    latest.status !== null &&
    (latest.status >= 400 || latest.status === 200)
  ) {
    for (let i = matching.length - 1; i >= 0; i -= 1) {
      const candidate = matching[i];
      if (
        candidate &&
        candidate.status === latest.status &&
        !candidate.responseBodyTruncated &&
        candidate.responseBody !== undefined
      ) {
        return candidate;
      }
    }
  }
  return latest;
}

// Trust only the Runner host proxy observation for upstream HTTP status so
// untrusted guest output never affects auth backoff, token refresh, or cache.
function throwIfCloudCodeError(
  method: CloudCodeMethod,
  observation: EphemeralEgressObservation | null,
): void {
  if (
    observation?.status === null ||
    observation?.status === undefined ||
    observation.status < 400
  ) {
    return;
  }
  if (observation.status === 403) {
    throw new AntigravityCloudCodeForbiddenError(
      method,
      parseAntigravityCloudCodeForbiddenReason(observation.responseBody),
    );
  }
  throw createAntigravityUsageStatusError(observation.status);
}

function isAllowlistedAuthObservation(
  entry: EphemeralEgressObservation,
): boolean {
  if (entry.host === CLOUD_CODE_HOST && entry.method === "POST") {
    return (
      entry.path === LOAD_CODE_ASSIST_PATH ||
      entry.path === QUOTA_SUMMARY_PATH ||
      entry.path === FETCH_AVAILABLE_MODELS_PATH ||
      entry.path === FETCH_USER_INFO_PATH
    );
  }
  return (
    entry.host === GOOGLE_USERINFO_HOST &&
    entry.method === "GET" &&
    entry.path === GOOGLE_USERINFO_PATH
  );
}

function decodeObservedAntigravityUsageResponse(args: {
  readonly task: EphemeralTaskResponse;
  readonly requests: readonly EphemeralEgressObservation[];
  readonly loadObservation: EphemeralEgressObservation | null;
  readonly quotaObservation: EphemeralEgressObservation | null;
}): AntigravitySubscriptionMetadata | undefined {
  const { task, requests, loadObservation, quotaObservation } = args;
  if (task.status !== "completed") {
    throw new Error(
      `Antigravity ephemeral usage task did not complete cleanly (status=${task.status}, exitCode=${String(task.exitCode)})`,
    );
  }

  throwIfCloudCodeError("loadCodeAssist", loadObservation);
  throwIfCloudCodeError("retrieveUserQuotaSummary", quotaObservation);

  if (task.exitCode !== 0) {
    if (
      requests.some((entry) => {
        return isAllowlistedAuthObservation(entry) && entry.status === 401;
      })
    ) {
      throw createAntigravityUsageStatusError(401);
    }
    throw new Error(
      `Antigravity ephemeral usage task exited with code ${String(task.exitCode)}`,
    );
  }

  if (loadObservation?.status !== 200) {
    throw new Error(
      "Antigravity ephemeral usage task completed without host-observed loadCodeAssist 200",
    );
  }
  if (
    loadObservation.responseBodyTruncated ||
    loadObservation.responseBody === undefined
  ) {
    throw new Error(
      "Antigravity ephemeral loadCodeAssist response body was unavailable or truncated",
    );
  }
  if (quotaObservation?.status !== 200) {
    throw new Error(
      "Antigravity ephemeral usage task completed without host-observed retrieveUserQuotaSummary 200",
    );
  }
  if (
    quotaObservation.responseBodyTruncated ||
    quotaObservation.responseBody === undefined
  ) {
    throw new Error(
      "Antigravity ephemeral retrieveUserQuotaSummary response body was unavailable or truncated",
    );
  }

  const parsedLoad = parseAntigravityLoadCodeAssistJson(
    loadObservation.responseBody,
  );
  if (!parsedLoad.ok) {
    throw new Error("Google AI loadCodeAssist response shape unrecognized");
  }
  const parsedQuota = parseAntigravityQuotaSummaryJson(
    quotaObservation.responseBody,
    now(),
  );
  if (!parsedQuota.ok) {
    throw new Error(
      "Google AI retrieveUserQuotaSummary response shape unrecognized",
    );
  }
  return combineAntigravitySubscriptionMetadata({
    planType: parsedLoad.planType,
    subscriptionUsage: parsedQuota.subscriptionUsage,
  });
}

export const readAntigravityEphemeralUsage$ = command(
  async (
    { set },
    args: {
      readonly accessToken: string;
      readonly runnerTargets?: readonly RunnerControlTarget[];
      readonly metrics?: EphemeralUsageMetrics;
      readonly overallDeadlineMs?: number;
    },
    signal: AbortSignal,
  ): Promise<AntigravitySubscriptionMetadata | undefined> => {
    signal.throwIfAborted();
    if (!isValidEphemeralAccessToken(args.accessToken)) {
      throw new Error(
        "Antigravity accessToken is invalid for ephemeral usage task",
      );
    }

    const candidateTargets =
      args.runnerTargets ??
      (await set(selectOfficialEphemeralRunnerTargets$, signal));
    if (candidateTargets.length === 0) {
      throw new Error(
        "No healthy official runner available for ephemeral Antigravity usage task",
      );
    }
    const targets = shuffleRunnerTargets(candidateTargets);

    const secret = env("OFFICIAL_RUNNER_SECRET");
    const settledResponse = await dispatchEphemeralUsageTaskAttempt(
      {
        providerLabel: "Antigravity",
        targets,
        secret,
        ...(args.overallDeadlineMs !== undefined
          ? { overallDeadlineMs: args.overallDeadlineMs }
          : {}),
        buildRequest: ({ taskId, taskTimeoutMs, guestTimeoutMs }) => {
          return buildAntigravityEphemeralTaskRequest({
            taskId,
            accessToken: args.accessToken,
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
    const loadObservation = selectBestCloudCodeObservation(
      task.egress.requests,
      LOAD_CODE_ASSIST_PATH,
    );
    const quotaObservation = selectBestCloudCodeObservation(
      task.egress.requests,
      QUOTA_SUMMARY_PATH,
    );
    return decodeObservedAntigravityUsageResponse({
      task,
      requests: task.egress.requests,
      loadObservation,
      quotaObservation,
    });
  },
);
