import { HttpStatusError } from "@okouai/connectors/accept";
import { command, computed } from "ccstate";
import { and, asc, eq, inArray, isNull, notInArray, sql } from "drizzle-orm";
import {
  array,
  literal,
  number,
  object,
  strictObject,
  union,
  uuid,
  enum as zEnum,
  unknown as zUnknown,
} from "zod";
import { builtInGenerationJobs } from "@okouai/db/schema/built-in-generation-job";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  builtInGenerationIsPrivate,
  completeBuiltInGenerationJob$,
  failBuiltInGenerationJob$,
  getBuiltInGenerationJob$,
  getBuiltInGenerationWebhookJob$,
  mergeBuiltInGenerationJobInternal$,
  readBuiltInGenerationRequestInternal,
  type BuiltInGenerationWebhookJob,
} from "./built-in-generation.service";
import {
  imagePricing$,
  parseImageOptions,
  settleGeneratedImageUsage$,
  storeGeneratedImage$,
  type ParsedImageGeneration,
} from "./image-generation.service";
import {
  MAINLINE_MODEL,
  OpenAiImageResponseStatusError,
  deleteOpenAiImageResponse,
  parseOpenAiImageResponse,
  retrieveOpenAiImageResponse,
  submitOpenAiImageResponse,
  type OpenAiImageMainModelUsage,
  type OpenAiImageRetrievalError,
} from "./openai-image-response";
import { resolveProviderReferenceUrls$ } from "./provider-reference-url.service";
import { recordProviderUsageBatch$ } from "./provider-usage-publication.service";
import { processUsageEventKeys$ } from "./credit-usage.service";
import {
  builtInGenerationImageUsageKeys,
  builtInGenerationUsageIdempotencyKey,
} from "./built-in-generation-usage-idempotency";

const L = logger("OpenAiImageJobs");
const MAINLINE_CATEGORIES = [
  "tokens.input",
  "tokens.cache_read",
  "tokens.output",
] as const;
const LUNA_CATEGORIES = [
  ...MAINLINE_CATEGORIES,
  "tokens.cache_creation",
] as const;

function mainlineCategories(model: OpenAiImageMainModelUsage["model"]) {
  return model === "gpt-6-luna" ? LUNA_CATEGORIES : MAINLINE_CATEGORIES;
}

function orchestrationQuantities(usage: OpenAiImageMainModelUsage) {
  const writes = usage.model === "gpt-6-luna" ? usage.cacheWriteTokens : 0;
  if (usage.inputTokens < usage.cachedInputTokens + writes) {
    throw new Error("Invalid OpenAI cached token usage");
  }
  return {
    "tokens.input": usage.inputTokens - usage.cachedInputTokens - writes,
    "tokens.cache_read": usage.cachedInputTokens,
    "tokens.cache_creation": writes,
    "tokens.output": usage.outputTokens,
  };
}

const OPENAI_IMAGE_RECOVERY_MAX_AGE_MS = 24 * 60 * 60 * 1000;
const OPENAI_IMAGE_RECOVERY_EXPIRED_ERROR = Object.freeze({
  code: "OPENAI_IMAGE_RECOVERY_EXPIRED",
  message:
    "Image generation timed out and could not be recovered. Please try again.",
});

type OpenAiImageRecoveryCaller = "cron" | "owned";
type OpenAiImageRecoveryPhase =
  | "submit"
  | "missing_provider_job_id"
  | "load_result"
  | "settle_stored_result"
  | "parse_request"
  | "config"
  | "retrieve_response"
  | "verify_response"
  | "parse_response"
  | "load_pricing"
  | "store_image"
  | "persist_result";

class OpenAiImageRecoveryCodedError extends Error {
  readonly code: string;

  constructor(code: string, message: string) {
    super(message);
    this.name = "OpenAiImageRecoveryCodedError";
    this.code = code;
  }
}

interface OpenAiImageRecoveryTracker {
  phase: OpenAiImageRecoveryPhase;
  hasStoredResult: boolean;
  validation?: OpenAiImageRetrievalError["validation"];
}

type AdvanceOpenAiImageJobOutcome =
  | { readonly kind: "advanced" }
  | {
      readonly kind: "in_progress";
      readonly phase: "missing_provider_job_id" | "retrieve_response";
      readonly providerStatus?: "queued" | "in_progress";
    };

function jobAgeMs(
  job: Pick<BuiltInGenerationWebhookJob, "createdAt" | "startedAt">,
  referenceTime: Date,
): number {
  const anchor = job.startedAt ?? job.createdAt;
  return Math.max(0, referenceTime.getTime() - anchor.getTime());
}

function recoveryFailureDiagnostics(
  generationId: string,
  caller: OpenAiImageRecoveryCaller,
  tracker: OpenAiImageRecoveryTracker,
  error: unknown,
) {
  let errorCode: string | undefined;
  let httpStatus: number | undefined;
  if (error instanceof OpenAiImageRecoveryCodedError) {
    errorCode = error.code;
  } else if (error instanceof OpenAiImageResponseStatusError) {
    errorCode = error.code;
    httpStatus = error.httpStatus;
  } else if (error instanceof HttpStatusError) {
    errorCode = `HTTP_${error.status}`;
    httpStatus = error.status;
  }
  return {
    generationId,
    caller,
    phase: tracker.phase,
    ...tracker.validation,
    errorName: error instanceof Error ? error.name : "NonError",
    ...(errorCode ? { errorCode } : {}),
    ...(httpStatus === undefined ? {} : { httpStatus }),
  };
}

export const openAiImageOrchestrationPricing$ = computed(async (get) => {
  const rows = await get(db$)
    .select({
      provider: usagePricing.provider,
      category: usagePricing.category,
      unitPrice: usagePricing.unitPrice,
      unitSize: usagePricing.unitSize,
    })
    .from(usagePricing)
    .where(
      and(
        eq(usagePricing.kind, "model"),
        inArray(usagePricing.provider, ["openai/gpt-4.1", "openai/gpt-6-luna"]),
        inArray(usagePricing.category, [
          ...LUNA_CATEGORIES,
          ...LUNA_CATEGORIES.map((category) => {
            return `${category}.long_context`;
          }),
        ]),
      ),
    );
  if (
    mainlineCategories(MAINLINE_MODEL).some((category) => {
      return !rows.some((row) => {
        return (
          row.provider === `openai/${MAINLINE_MODEL}` &&
          row.category === category &&
          row.unitSize > 0
        );
      });
    })
  ) {
    throw new Error("OpenAI image orchestration pricing is not configured");
  }
  return rows;
});

const billingSchema = array(
  object({
    category: zEnum([
      "tokens.input.text",
      "tokens.input.image",
      "tokens.output.image",
    ]),
    quantity: number().nonnegative(),
  }),
);
const tokenUsageSchema = strictObject({
  inputTokens: number().int().nonnegative(),
  cachedInputTokens: number().int().nonnegative(),
  outputTokens: number().int().nonnegative(),
});
// GPT-4.1 writes its original six-key ledger. Luna has a distinct, tagged
// seven-key ledger because cache creation is an independent financial event.
const settlementSchema = union([
  strictObject({
    usageKeys: array(uuid()).length(6),
    billing: billingSchema,
    mainModelUsage: tokenUsageSchema,
  }),
  strictObject({
    usageKeys: array(uuid()).length(7),
    billing: billingSchema,
    orchestration: tokenUsageSchema.extend({
      model: literal("gpt-6-luna"),
      cacheWriteTokens: number().int().nonnegative(),
    }),
  }),
]);
const storedImageSchema = object({ creditsCharged: number() }).catchall(
  zUnknown(),
);

const failJob$ = command(
  async (
    { set },
    args: {
      job: BuiltInGenerationWebhookJob;
      error: { message: string; code: string };
    },
    signal: AbortSignal,
  ) => {
    await set(
      failBuiltInGenerationJob$,
      { generationId: args.job.id, error: args.error },
      signal,
    );
  },
);

// The queued -> running transition authorizes exactly one submission attempt.
export const submitOpenAiImageJob$ = command(
  async (
    { set },
    generationId: string,
    signal: AbortSignal,
  ): Promise<null | {
    readonly status: number;
    readonly body: {
      readonly error: { readonly message: string; readonly code: string };
    };
  }> => {
    const job = await set(
      getBuiltInGenerationWebhookJob$,
      generationId,
      signal,
    );
    if (!job || job.status !== "queued") {
      return null;
    }
    const options = parseImageOptions(job.request);
    if ("status" in options) {
      await set(failJob$, { job, error: options.body.error }, signal);
      return options;
    }
    const apiKey = env("OPENAI_API_KEY");
    if (!apiKey) {
      throw new Error("OpenAI image generation is not configured");
    }
    const urls = [
      ...options.sourceImageUrls,
      ...(options.maskImageUrl ? [options.maskImageUrl] : []),
    ];
    const references = await set(
      resolveProviderReferenceUrls$,
      { orgId: job.orgId, userId: job.userId, urls },
      signal,
    );
    if ("status" in references) {
      await set(failJob$, { job, error: references.body.error }, signal);
      return references;
    }
    // Resolve authorized references before the irreversible submission boundary.
    // Preparation failures leave a queued job that the cron can safely resume.
    const writeDb = set(writeDb$);
    const started = await writeDb
      .update(builtInGenerationJobs)
      .set({ status: "running", startedAt: nowDate(), updatedAt: nowDate() })
      .where(
        and(
          eq(builtInGenerationJobs.id, generationId),
          eq(builtInGenerationJobs.status, "queued"),
        ),
      );
    signal.throwIfAborted();
    if (!started.rowCount) {
      return null;
    }
    const submitted = await settle(
      submitOpenAiImageResponse(
        options,
        {
          sourceImageUrls: references.slice(0, options.sourceImageUrls.length),
          maskImageUrl: options.maskImageUrl
            ? references[options.sourceImageUrls.length]
            : undefined,
        },
        apiKey,
        generationId,
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!submitted.ok) {
      const error = {
        code: "OPENAI_IMAGE_SUBMISSION_UNKNOWN",
        message: "OpenAI image submission outcome is unknown",
      };
      await set(failJob$, { job, error }, signal);
      return { status: 503, body: { error } };
    }
    if ("status" in submitted.value) {
      await set(failJob$, { job, error: submitted.value.body.error }, signal);
      return submitted.value;
    }
    await set(
      mergeBuiltInGenerationJobInternal$,
      { generationId, internal: { providerJobId: submitted.value.id } },
      signal,
    );
    return null;
  },
);

const settleStoredOpenAiImageJob$ = command(
  async (
    { get, set },
    args: { job: BuiltInGenerationWebhookJob; result: unknown },
    signal: AbortSignal,
  ) => {
    const { job } = args;
    const options = parseImageOptions(job.request);
    if ("status" in options) {
      throw new Error("Invalid persisted image request");
    }
    const result = storedImageSchema.parse(args.result);
    const settlement = settlementSchema.parse(
      job.request.__openAiImageSettlement,
    );
    const usage =
      "orchestration" in settlement
        ? settlement.orchestration
        : { ...settlement.mainModelUsage, model: "gpt-4.1" as const };
    const expectedKeys = builtInGenerationImageUsageKeys(job.id, usage.model);
    if (
      !settlement.usageKeys.every((key, index) => {
        return key === expectedKeys[index];
      })
    ) {
      throw new Error("Invalid persisted OpenAI image usage identities");
    }
    const quantities = orchestrationQuantities(usage);
    const categories = mainlineCategories(usage.model);
    const provider = `openai/${usage.model}`;
    const categorySuffix =
      usage.model === "gpt-6-luna" && usage.inputTokens > 272_000
        ? ".long_context"
        : "";
    const prices = await get(openAiImageOrchestrationPricing$);
    signal.throwIfAborted();
    const pricing = prices.filter((row) => {
      return row.provider === provider;
    });
    if (
      categories.some((category) => {
        return !pricing.some((row) => {
          return (
            row.category === `${category}${categorySuffix}` && row.unitSize > 0
          );
        });
      })
    ) {
      throw new Error("OpenAI image orchestration pricing is not configured");
    }
    const events = categories
      .filter((category) => {
        return quantities[category] > 0;
      })
      .map((category) => {
        return {
          idempotencyKey: builtInGenerationUsageIdempotencyKey({
            generationId: job.id,
            category: `orchestration:${category}`,
          }),
          orgId: job.orgId,
          userId: job.userId,
          kind: "model",
          provider,
          category: `${category}${categorySuffix}`,
          quantity: quantities[category],
        };
      });
    await set(
      settleGeneratedImageUsage$,
      {
        generationId: job.id,
        orgId: job.orgId,
        userId: job.userId,
        runId: job.runId ?? undefined,
        generation: { model: options.model, billing: settlement.billing },
      },
      signal,
    );
    await set(
      recordProviderUsageBatch$,
      {
        orgId: job.orgId,
        userId: job.userId,
        runId: job.runId ?? undefined,
        events,
      },
      signal,
    );
    await set(
      processUsageEventKeys$,
      {
        orgId: job.orgId,
        idempotencyKeys: events.map((event) => {
          return event.idempotencyKey;
        }),
      },
      signal,
    );
    const orchestrationCredits = events.reduce((total, event) => {
      const price = pricing.find((entry) => {
        return entry.category === event.category;
      });
      if (!price) {
        throw new Error("Missing OpenAI orchestration pricing");
      }
      return (
        total + Math.ceil((event.quantity * price.unitPrice) / price.unitSize)
      );
    }, 0);
    await set(
      completeBuiltInGenerationJob$,
      {
        generationId: job.id,
        result: {
          ...result,
          creditsCharged: result.creditsCharged + orchestrationCredits,
        },
      },
      signal,
    );
  },
);

const storeAndPersistOpenAiImageResult$ = command(
  async (
    { get, set },
    args: {
      readonly job: BuiltInGenerationWebhookJob;
      readonly generation: ParsedImageGeneration;
      readonly mainModelUsage: OpenAiImageMainModelUsage;
      readonly tracker: OpenAiImageRecoveryTracker;
    },
    signal: AbortSignal,
  ) => {
    const { job, generation, mainModelUsage, tracker } = args;
    tracker.phase = "load_pricing";
    const pricing = await get(imagePricing$);
    signal.throwIfAborted();
    tracker.phase = "store_image";
    const result = await set(
      storeGeneratedImage$,
      {
        orgId: job.orgId,
        userId: job.userId,
        runId: job.runId ?? undefined,
        privateArtifacts: builtInGenerationIsPrivate(job.request),
        pricing,
        generation,
        generationId: job.id,
      },
      signal,
    );
    // Publish every possible usage identity with the image, BEFORE any charge.
    // Compaction retains these exact keys while recoverable and through terminal
    // grace, including categories whose quantity is zero in this response.
    const { model, ...tokens } = mainModelUsage;
    const settlement = {
      usageKeys: builtInGenerationImageUsageKeys(job.id, model),
      billing: generation.billing,
      ...(model === "gpt-4.1"
        ? { mainModelUsage: tokens }
        : { orchestration: mainModelUsage }),
    };
    tracker.phase = "persist_result";
    const writeDb = set(writeDb$);
    await writeDb
      .update(builtInGenerationJobs)
      .set({
        result,
        request: sql`${builtInGenerationJobs.request} || ${JSON.stringify({ __openAiImageSettlement: settlement })}::jsonb`,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(builtInGenerationJobs.id, job.id),
          inArray(builtInGenerationJobs.status, ["queued", "running"]),
          isNull(builtInGenerationJobs.result),
        ),
      );
    signal.throwIfAborted();
  },
);

const advanceOpenAiImageJob$ = command(
  async (
    { set },
    args: {
      readonly job: BuiltInGenerationWebhookJob;
      readonly tracker: OpenAiImageRecoveryTracker;
    },
    signal: AbortSignal,
  ): Promise<AdvanceOpenAiImageJobOutcome> => {
    const { job, tracker } = args;
    const internal = readBuiltInGenerationRequestInternal(job.request);
    if (job.status === "queued") {
      tracker.phase = "submit";
      await set(submitOpenAiImageJob$, job.id, signal);
      return { kind: "advanced" };
    }
    if (!internal.providerJobId) {
      return { kind: "in_progress", phase: "missing_provider_job_id" };
    }
    tracker.phase = "load_result";
    const writeDb = set(writeDb$);
    const [row] = await writeDb
      .select({ result: builtInGenerationJobs.result })
      .from(builtInGenerationJobs)
      .where(eq(builtInGenerationJobs.id, job.id))
      .limit(1);
    signal.throwIfAborted();
    if (row?.result) {
      tracker.hasStoredResult = true;
      tracker.phase = "settle_stored_result";
      await set(
        settleStoredOpenAiImageJob$,
        { job, result: row.result },
        signal,
      );
      return { kind: "advanced" };
    }
    tracker.phase = "parse_request";
    const options = parseImageOptions(job.request);
    if ("status" in options) {
      throw new OpenAiImageRecoveryCodedError(
        "INVALID_PERSISTED_IMAGE_REQUEST",
        "Invalid persisted image request",
      );
    }
    tracker.phase = "config";
    const apiKey = env("OPENAI_API_KEY");
    if (!apiKey) {
      throw new OpenAiImageRecoveryCodedError(
        "OPENAI_IMAGE_NOT_CONFIGURED",
        "OpenAI image generation is not configured",
      );
    }
    tracker.phase = "retrieve_response";
    const response = await retrieveOpenAiImageResponse(
      internal.providerJobId,
      apiKey,
      signal,
    );
    signal.throwIfAborted();
    if ("body" in response) {
      // Retain the provider identity on an unavailable/expired result. Never POST again.
      tracker.validation = response.validation;
      throw new OpenAiImageRecoveryCodedError(
        response.body.error.code,
        response.body.error.code,
      );
    }
    tracker.phase = "verify_response";
    if (
      response.id !== internal.providerJobId ||
      response.metadata.generation_id !== job.id
    ) {
      throw new OpenAiImageRecoveryCodedError(
        "OPENAI_IMAGE_RESPONSE_IDENTITY_MISMATCH",
        "OpenAI image response identity mismatch",
      );
    }
    if (response.status === "queued" || response.status === "in_progress") {
      return {
        kind: "in_progress",
        phase: "retrieve_response",
        providerStatus: response.status,
      };
    }
    tracker.phase = "parse_response";
    const generation = parseOpenAiImageResponse(response, options);
    if ("status" in generation) {
      if (generation.body.error.code === "OPENAI_IMAGE_USAGE_UNAVAILABLE") {
        // Preserve the same stored provider response for accounting repair. A
        // missing tool-usage contract must not discard a successfully paid image.
        throw new OpenAiImageRecoveryCodedError(
          "OPENAI_IMAGE_USAGE_UNAVAILABLE",
          "OpenAI image-tool accounting is not available",
        );
      }
      await set(failJob$, { job, error: generation.body.error }, signal);
      return { kind: "advanced" };
    }
    await set(
      storeAndPersistOpenAiImageResult$,
      {
        job,
        generation,
        mainModelUsage: generation.mainModelUsage,
        tracker,
      },
      signal,
    );
    return { kind: "advanced" };
  },
);

const reconcileOpenAiImageJob$ = command(
  async (
    { set },
    args: {
      readonly job: BuiltInGenerationWebhookJob;
      readonly caller: OpenAiImageRecoveryCaller;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const { job, caller } = args;
    const tracker: OpenAiImageRecoveryTracker = {
      phase: "load_result",
      hasStoredResult: false,
    };
    const advanced = await settle(
      set(advanceOpenAiImageJob$, { job, tracker }, signal),
      signal,
    );
    signal.throwIfAborted();
    const ageMs = jobAgeMs(job, nowDate());
    if (advanced.ok) {
      if (
        advanced.value.kind === "in_progress" &&
        ageMs >= OPENAI_IMAGE_RECOVERY_MAX_AGE_MS
      ) {
        await set(
          failJob$,
          { job, error: OPENAI_IMAGE_RECOVERY_EXPIRED_ERROR },
          signal,
        );
        L.warn("OpenAI image recovery expired", {
          generationId: job.id,
          caller,
          phase: advanced.value.phase,
          ...(advanced.value.providerStatus
            ? { providerStatus: advanced.value.providerStatus }
            : {}),
          ageMs,
        });
      }
      return;
    }

    const diagnostics = recoveryFailureDiagnostics(
      job.id,
      caller,
      tracker,
      advanced.error,
    );
    if (!tracker.hasStoredResult && ageMs >= OPENAI_IMAGE_RECOVERY_MAX_AGE_MS) {
      await set(
        failJob$,
        { job, error: OPENAI_IMAGE_RECOVERY_EXPIRED_ERROR },
        signal,
      );
      L.warn("OpenAI image recovery expired", { ...diagnostics, ageMs });
      return;
    }
    L.warn("OpenAI image recovery deferred", diagnostics);
  },
);

// The authenticated caller can drive the same short task in previews and while
// explicitly waiting. Ownership is checked before any provider or storage I/O.
export const reconcileOwnedOpenAiImageJob$ = command(
  async (
    { set },
    args: { generationId: string; orgId: string; userId: string },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const owned = await set(getBuiltInGenerationJob$, args, signal);
    if (!owned) {
      return false;
    }
    const job = await set(
      getBuiltInGenerationWebhookJob$,
      args.generationId,
      signal,
    );
    if (!job) {
      return true;
    }
    if (job.orgId !== args.orgId || job.userId !== args.userId) {
      return false;
    }
    const internal = readBuiltInGenerationRequestInternal(job.request);
    if (
      internal.providerTask === "image-response" &&
      (job.status === "queued" || job.status === "running")
    ) {
      await set(reconcileOpenAiImageJob$, { job, caller: "owned" }, signal);
    }
    return true;
  },
);

// Fixed small batches; each job makes at most one provider request per invocation.
// No polling loop, sleep, or provider resubmission.
export const reconcileOpenAiImageJobs$ = command(
  async ({ set }, signal: AbortSignal) => {
    const writeDb = set(writeDb$);
    const jobs = await writeDb
      .select({ id: builtInGenerationJobs.id })
      .from(builtInGenerationJobs)
      .where(
        and(
          inArray(builtInGenerationJobs.status, ["queued", "running"]),
          eq(builtInGenerationJobs.type, "image"),
          sql`${builtInGenerationJobs.request}->'__builtInGeneration'->>'providerTask' = 'image-response'`,
        ),
      )
      .orderBy(asc(builtInGenerationJobs.updatedAt))
      .limit(2);
    signal.throwIfAborted();
    for (const { id } of jobs) {
      const job = await set(getBuiltInGenerationWebhookJob$, id, signal);
      if (!job) {
        continue;
      }
      await set(reconcileOpenAiImageJob$, { job, caller: "cron" }, signal);
      // Rotate active candidates even while the provider is still running or
      // temporarily unavailable, so one slow job cannot starve the fixed batch.
      await writeDb
        .update(builtInGenerationJobs)
        .set({ updatedAt: nowDate() })
        .where(
          and(
            eq(builtInGenerationJobs.id, id),
            inArray(builtInGenerationJobs.status, ["queued", "running"]),
          ),
        );
      signal.throwIfAborted();
    }
    const [terminal] = await writeDb
      .select({
        id: builtInGenerationJobs.id,
        request: builtInGenerationJobs.request,
      })
      .from(builtInGenerationJobs)
      .where(
        and(
          inArray(builtInGenerationJobs.status, ["completed", "failed"]),
          jobs.length > 0
            ? notInArray(
                builtInGenerationJobs.id,
                jobs.map((job) => {
                  return job.id;
                }),
              )
            : undefined,
          sql`${builtInGenerationJobs.request}->'__builtInGeneration'->>'providerTask' = 'image-response'`,
        ),
      )
      .orderBy(asc(builtInGenerationJobs.updatedAt))
      .limit(1);
    signal.throwIfAborted();
    if (terminal) {
      const cleanup = await settle(
        set(cleanupOpenAiImageResponse$, terminal, signal),
        signal,
      );
      signal.throwIfAborted();
      if (!cleanup.ok) {
        L.warn("OpenAI image response cleanup deferred", {
          generationId: terminal.id,
          errorName:
            cleanup.error instanceof Error ? cleanup.error.name : "NonError",
          ...(cleanup.error instanceof HttpStatusError
            ? { httpStatus: cleanup.error.status }
            : {}),
        });
        await writeDb
          .update(builtInGenerationJobs)
          .set({ updatedAt: nowDate() })
          .where(eq(builtInGenerationJobs.id, terminal.id));
        signal.throwIfAborted();
      }
    }
    return { processed: jobs.length };
  },
);

const cleanupOpenAiImageResponse$ = command(
  async (
    { set },
    job: { id: string; request: unknown },
    signal: AbortSignal,
  ) => {
    const internal = readBuiltInGenerationRequestInternal(job.request);
    const apiKey = env("OPENAI_API_KEY");
    if (internal.providerJobId) {
      if (!apiKey) {
        throw new Error("OpenAI image generation is not configured");
      }
      await deleteOpenAiImageResponse(internal.providerJobId, apiKey, signal);
    }
    await set(
      mergeBuiltInGenerationJobInternal$,
      {
        generationId: job.id,
        internal: { providerTask: "image-response-cleaned" },
      },
      signal,
    );
  },
);
