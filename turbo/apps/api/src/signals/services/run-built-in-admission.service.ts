import { builtInGenerationJobs } from "@okouai/db/schema/built-in-generation-job";
import { command } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { enum as zEnum, object } from "zod";

import { resourceUnavailable } from "../../lib/error";
import { writeDb$ } from "../external/db";
import { nowDate, nowDateSql } from "../../lib/time";
import { parseRawRows } from "../../lib/db-raw-rows";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { settle } from "../utils";
import {
  builtInGenerationRequestWithInternal,
  readBuiltInGenerationRequestInternal,
} from "./built-in-generation.service";

const RUN_BUILT_IN_MAX_IN_FLIGHT = 3;
const RUN_BUILT_IN_MAX_STARTED = 50;
const RUN_BUILT_IN_ADMISSION_TTL_MS = 30 * 60 * 1000;

interface RunBuiltInAdmissionErrorBody {
  readonly error: {
    readonly message: string;
    readonly code: string;
  };
}

type RunBuiltInAdmissionError =
  | {
      readonly status: 429;
      readonly body: RunBuiltInAdmissionErrorBody;
    }
  | ReturnType<typeof resourceUnavailable>;

function runConcurrencyLimit(): RunBuiltInAdmissionError {
  return {
    status: 429,
    body: {
      error: {
        message: `This run already has ${String(RUN_BUILT_IN_MAX_IN_FLIGHT)} built-in generations in progress, which is the limit. Keep at most ${String(RUN_BUILT_IN_MAX_IN_FLIGHT)} in flight and start the next one only after an earlier one finishes.`,
        code: "BUILT_IN_RUN_CONCURRENCY_LIMIT",
      },
    },
  };
}

function runUsageLimit(): RunBuiltInAdmissionError {
  return {
    status: 429,
    body: {
      error: {
        message:
          "This run has reached the built-in generation limit. Start a new run to continue.",
        code: "BUILT_IN_RUN_USAGE_LIMIT",
      },
    },
  };
}

const admissionRowSchema = object({
  outcome: zEnum([
    "admitted",
    "run_not_active",
    "concurrency_limit",
    "usage_limit",
  ]),
});

export const admitRunBuiltInImageGeneration$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly generationId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly request: Record<string, unknown>;
    },
    signal: AbortSignal,
  ): Promise<RunBuiltInAdmissionError | null> => {
    signal.throwIfAborted();
    const persistedRequest = builtInGenerationRequestWithInternal(
      args.request,
      {
        ...readBuiltInGenerationRequestInternal(args.request),
        privateArtifacts: true,
      },
    );
    const writeDb = set(writeDb$);
    const query = sql`SELECT public.admit_run_built_in_image_generation(
      ${args.runId}::uuid,
      ${args.generationId}::uuid,
      ${args.orgId}::text,
      ${args.userId}::text,
      ${JSON.stringify(persistedRequest)}::jsonb,
      ${nowDateSql(sql`NULL::timestamp`)},
      ${RUN_BUILT_IN_MAX_IN_FLIGHT},
      ${RUN_BUILT_IN_MAX_STARTED},
      ${RUN_BUILT_IN_ADMISSION_TTL_MS}
    ) AS outcome`;
    let postCommitAbort = false;
    const execution = await settle(
      (async () => {
        return parseRawRows(admissionRowSchema, await writeDb.execute(query));
      })(),
    );
    if (signal.aborted) {
      postCommitAbort = true;
    }
    if (!execution.ok) {
      throw new Error(
        `Run built-in admission SQL execution failed (${safeSqlStateCode(execution.error) ?? "unknown"})`,
      );
    }
    const [row] = execution.value;
    if (!row) {
      throw new Error("Run built-in admission returned no outcome");
    }
    if (postCommitAbort) {
      // The submitted atomic attempt has committed. Transition the newly created
      // job to failed to release its concurrency slot while retaining started count.
      if (row.outcome === "admitted") {
        const now = nowDate();
        await writeDb
          .update(builtInGenerationJobs)
          .set({
            status: "failed",
            error: {
              code: "GENERATION_CANCELLED",
              message: "Image generation request was cancelled before start.",
            },
            completedAt: now,
            updatedAt: now,
          })
          .where(
            and(
              eq(builtInGenerationJobs.id, args.generationId),
              inArray(builtInGenerationJobs.status, ["queued", "running"]),
            ),
          );
      }
      signal.throwIfAborted();
    }
    if (row.outcome === "run_not_active") {
      return resourceUnavailable("This run is no longer active");
    }
    if (row.outcome === "concurrency_limit") {
      return runConcurrencyLimit();
    }
    if (row.outcome === "usage_limit") {
      return runUsageLimit();
    }
    return null;
  },
);
