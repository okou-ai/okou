import { command } from "ccstate";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import type { RunnerControlTarget } from "../external/runner-control";
import {
  createClaudeCodeUsageRequestError,
  parseClaudeCodeUsageResponseJson,
  type ParsedClaudeCodeUsageResponse,
} from "./claude-code-usage.service";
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

const ANTHROPIC_HOST = "api.anthropic.com";
const CLAUDE_USAGE_PATH = "/api/oauth/usage";

export type ClaudeCodeEphemeralUsageResult = ParsedClaudeCodeUsageResponse & {
  readonly usageResolved: true;
};

function buildClaudeCodeEphemeralTaskRequest(args: {
  readonly taskId: string;
  readonly accessToken: string;
  readonly taskTimeoutMs: number;
  readonly guestTimeoutMs: number;
}): EphemeralTaskRequest {
  const rules: EphemeralEgressRule[] = [
    {
      scheme: "https",
      host: ANTHROPIC_HOST,
      methods: ["GET"],
      exactPaths: [CLAUDE_USAGE_PATH],
      injectHeaders: {
        authorization: `${BEARER_HEADER_PREFIX}${args.accessToken}`,
      },
      stripHeaders: ["cookie"],
      captureResponseBody: true,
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
        "claude",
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
 * Prefer the latest non-truncated observation matching the latest observed
 * status so a truncated repeat cannot discard an earlier full body for the same
 * status.
 */
function selectBestClaudeUsageObservation(
  requests: readonly EphemeralEgressObservation[],
): EphemeralEgressObservation | null {
  const matching = requests.filter((entry) => {
    return (
      entry.host === ANTHROPIC_HOST &&
      entry.method === "GET" &&
      entry.path === CLAUDE_USAGE_PATH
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
// untrusted guest output never affects auth backoff or cache state.
function decodeObservedClaudeCodeUsageResponse(args: {
  readonly task: EphemeralTaskResponse;
  readonly usageObservation: EphemeralEgressObservation | null;
}): ClaudeCodeEphemeralUsageResult {
  const { task, usageObservation } = args;
  if (task.status !== "completed") {
    throw new Error(
      `Claude Code ephemeral usage task did not complete cleanly (status=${task.status}, exitCode=${String(task.exitCode)})`,
    );
  }

  if (
    usageObservation?.status !== null &&
    usageObservation?.status !== undefined &&
    usageObservation.status >= 400
  ) {
    throw createClaudeCodeUsageRequestError(usageObservation.status);
  }

  if (task.exitCode !== 0) {
    throw new Error(
      `Claude Code ephemeral usage task exited with code ${String(task.exitCode)}`,
    );
  }

  if (usageObservation?.status !== 200) {
    throw new Error(
      "Claude Code ephemeral usage task completed without host-observed usage 200",
    );
  }

  if (
    usageObservation.responseBodyTruncated ||
    usageObservation.responseBody === undefined
  ) {
    throw new Error(
      "Claude Code ephemeral usage response body was unavailable or truncated",
    );
  }

  const parsed = parseClaudeCodeUsageResponseJson(
    usageObservation.responseBody,
    now(),
  );
  if (!parsed) {
    throw new Error(
      "Claude Code ephemeral usage response body shape unrecognized",
    );
  }
  return {
    ...parsed,
    usageResolved: true,
  };
}

export const readClaudeCodeEphemeralUsage$ = command(
  async (
    { set },
    args: {
      readonly accessToken: string;
      readonly runnerTargets?: readonly RunnerControlTarget[];
      readonly metrics?: EphemeralUsageMetrics;
      readonly overallDeadlineMs?: number;
    },
    signal: AbortSignal,
  ): Promise<ClaudeCodeEphemeralUsageResult> => {
    signal.throwIfAborted();
    if (!isValidEphemeralAccessToken(args.accessToken)) {
      throw new Error(
        "Claude Code accessToken is invalid for ephemeral usage task",
      );
    }

    const candidateTargets =
      args.runnerTargets ??
      (await set(selectOfficialEphemeralRunnerTargets$, signal));
    if (candidateTargets.length === 0) {
      throw new Error(
        "No healthy official runner available for ephemeral Claude Code usage task",
      );
    }
    const targets = shuffleRunnerTargets(candidateTargets);

    const secret = env("OFFICIAL_RUNNER_SECRET");
    const settledResponse = await dispatchEphemeralUsageTaskAttempt(
      {
        providerLabel: "Claude Code",
        targets,
        secret,
        ...(args.overallDeadlineMs !== undefined
          ? { overallDeadlineMs: args.overallDeadlineMs }
          : {}),
        buildRequest: ({ taskId, taskTimeoutMs, guestTimeoutMs }) => {
          return buildClaudeCodeEphemeralTaskRequest({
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
    const usageObservation = selectBestClaudeUsageObservation(
      task.egress.requests,
    );
    return decodeObservedClaudeCodeUsageResponse({
      task,
      usageObservation,
    });
  },
);
