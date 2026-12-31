import { withMockNowForTest } from "../../../../lib/time";
import { createRouteMocks } from "./route-test";
import { createFixtureOperationOwner } from "./fixture-operation-owner";
import { onTestFinished } from "vitest";
import type { TestContext } from "../../../../__tests__/test-context";
import {
  env,
  mockEnv,
  mockOptionalEnv,
  optionalEnv,
} from "../../../../lib/env";
import { settleIncludingAbort } from "../../../utils";
import type { ApiTestUser } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";

/** Own the actual Runs of one unique public-flow actor, including failed setup. */
export function publicRunOwner(
  context: TestContext,
  actor: ApiTestUser,
  options: {
    readonly continueAcceptedOperations?: boolean;
    readonly restoreEnvironment?: () => void;
    readonly clockTime?: number | (() => number);
    readonly beforeRuns?: () => Promise<void>;
    readonly afterRuns?: () => Promise<void>;
  } = {},
) {
  let acceptedClockTime: number | undefined;
  function scoped<T>(operation: () => Promise<T>, cleanup = false): Promise<T> {
    const clockTime = cleanup
      ? acceptedClockTime
      : typeof options.clockTime === "function"
        ? options.clockTime()
        : options.clockTime;
    if (!cleanup) {
      acceptedClockTime = clockTime;
    }
    return clockTime === undefined
      ? operation()
      : withMockNowForTest(clockTime, operation);
  }
  const tokens = new Map<string, string>();
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const kmsKey = env("SECRETS_KMS_KEY_ID");
  const runnerGroup = optionalEnv("RUNNER_DEFAULT_GROUP");
  let cleaned = false;
  function restoreEnvironment() {
    mockEnv("R2_USER_STORAGES_BUCKET_NAME", bucket);
    mockEnv("SECRETS_KMS_KEY_ID", kmsKey);
    if (runnerGroup) {
      mockOptionalEnv("RUNNER_DEFAULT_GROUP", runnerGroup);
    }
    options.restoreEnvironment?.();
  }
  async function cleanup() {
    if (cleaned) {
      return;
    }
    restoreEnvironment();
    await cleanupPublicRuns(context, actor, tokens, options);
    cleaned = true;
  }
  let previousCleanupRunnerGroup: string | undefined;
  const operations = createFixtureOperationOwner(
    async () => {
      const result = await settleIncludingAbort(() => {
        return scoped(cleanup, true);
      });
      mockOptionalEnv("RUNNER_DEFAULT_GROUP", previousCleanupRunnerGroup);
      if (!result.ok) {
        throw result.error;
      }
    },
    { continueAcceptedOperations: options.continueAcceptedOperations },
  );
  // Finished callbacks run in reverse order, after testContext clears env in
  // afterEach. Restore the accepted requests' environment before draining them.
  onTestFinished(() => {
    previousCleanupRunnerGroup = optionalEnv("RUNNER_DEFAULT_GROUP");
    restoreEnvironment();
  });
  return {
    run<T>(operation: () => Promise<T>) {
      return operations.run(() => {
        return scoped(operation);
      });
    },
    cleanup,
    async executionInput(runId: string) {
      const execution = await createRunsApi(context).executionInput(runId);
      tokens.set(runId, execution.sandboxToken);
      return execution;
    },
    rememberExecution(runId: string, sandboxToken: string) {
      tokens.set(runId, sandboxToken);
    },
  };
}

interface RunCleanupOptions {
  readonly beforeRuns?: () => Promise<void>;
  readonly afterRuns?: () => Promise<void>;
}

function throwRunCleanupErrors(errors: readonly unknown[]) {
  if (errors.length === 1) {
    throw errors[0];
  }
  if (errors.length > 1) {
    throw new AggregateError(errors, "Run cleanup failed");
  }
}

async function cleanupPublicRuns(
  context: TestContext,
  actor: ApiTestUser,
  tokens: ReadonlyMap<string, string>,
  options: RunCleanupOptions,
) {
  context.mocks.ably.publish.mockResolvedValue(undefined);
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const beforeRuns = await settleIncludingAbort(() => {
    return options.beforeRuns?.() ?? Promise.resolve();
  });
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const settledRuns = await settleIncludingAbort(async () => {
    const runs = createRunsApi(context);
    // Runs this fixture observed at the Runner boundary, plus the actor's
    // running Runs reported by the public queue.
    const runIds = new Set(tokens.keys());
    const queue = await runs.readRunQueue(actor);
    for (const task of queue.body.runningTasks) {
      if (task.isOwner && task.runId) {
        runIds.add(task.runId);
      }
    }
    for (const runId of runIds) {
      const cancel = await runs.requestCancelRun(actor, runId, [200, 400, 404]);
      if (cancel.status === 404) {
        continue;
      }
      const token = tokens.get(runId);
      if (token && cancel.status === 200) {
        await createWebhookCallbackApi(context).requestAgentComplete(
          { runId, exitCode: 1, error: "Run cancelled" },
          { authorization: `Bearer ${token}` },
          [200],
        );
      }
    }
  });
  const afterRuns = await settleIncludingAbort(() => {
    return options.afterRuns?.() ?? Promise.resolve();
  });
  const errors = [beforeRuns, settledRuns, afterRuns].flatMap((result) => {
    return result.ok ? [] : [result.error];
  });
  throwRunCleanupErrors(errors);
}
