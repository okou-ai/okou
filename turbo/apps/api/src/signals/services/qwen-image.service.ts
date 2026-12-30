import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import { array, int, literal, object, string, url, enum as zEnum } from "zod";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { settle, settleIncludingAbort } from "../utils";
import {
  claimBackgroundJob$,
  enqueueBackgroundJob$,
  transitionBackgroundJob$,
} from "./background-job-command.service";
import type { ClaimedBackgroundJob } from "./background-job.service";
import {
  builtInGenerationIsPrivate,
  completeBuiltInGenerationJob$,
  failBuiltInGenerationJob$,
  getBuiltInGenerationJob$,
  getBuiltInGenerationWebhookJob$,
  isBuiltInGenerationErrorResponse,
} from "./built-in-generation.service";
import {
  downloadQwenImage,
  getMissingImagePricing,
  imagePricing$,
  parseImageOptions,
  recordGeneratedImage$,
  type ImageOptions,
} from "./image-generation.service";

// https://www.alibabacloud.com/help/en/model-studio/qwen-image-generation-and-editing-api-reference
const pollJob = Object.freeze({ kind: "qwen-image", handlerVersion: 1 });
const taskId = string()
  .min(1)
  .max(128)
  .regex(/^[a-zA-Z0-9_-]+$/u);
const taskSchema = object({
  output: object({
    task_id: taskId,
    task_status: zEnum([
      "PENDING",
      "RUNNING",
      "SUCCEEDED",
      "FAILED",
      "CANCELED",
      "UNKNOWN",
    ]),
  }),
});
const resultSchema = object({
  output: object({
    choices: array(
      object({
        message: object({
          content: array(
            object({
              image: url({
                protocol: /^https$/u,
                hostname: /\.aliyuncs\.com$/u,
              }),
            }),
          ).length(1),
        }),
      }),
    ).length(1),
  }),
  usage: object({
    output_width: int().positive(),
    output_height: int().positive(),
    input_image_count: int().min(0).max(10),
    output_image_count: literal(1),
  }),
});

export function dashScopeConfig() {
  const key = env("DASHSCOPE_API_KEY");
  const workspace = env("DASHSCOPE_WORKSPACE_ID");
  return key && workspace
    ? {
        provider: "dashscope" as const,
        base: `https://${workspace}.ap-southeast-1.maas.aliyuncs.com/api/v1`,
        authorization: `Bearer ${key}`,
      }
    : null;
}

async function requestTask(url: string, init: RequestInit) {
  const response = await accept(
    fetch(url, { ...init, redirect: "manual" }),
    [200],
  );
  const body: unknown = await response.json();
  return { ...taskSchema.parse(body).output, body };
}

export const submitQwenImage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly generationId: string;
      readonly options: ImageOptions;
      readonly sourceImageUrls: readonly string[];
      readonly config: NonNullable<ReturnType<typeof dashScopeConfig>>;
    },
    signal: AbortSignal,
  ) => {
    const { options, config, sourceImageUrls } = args;
    const content = [
      ...sourceImageUrls.map((image) => {
        return { image };
      }),
      { text: options.prompt },
    ];
    const task = await settle(
      requestTask(`${config.base}/services/aigc/image-generation/generation`, {
        method: "POST",
        signal,
        headers: {
          Authorization: config.authorization,
          "Content-Type": "application/json",
          "X-DashScope-Async": "enable",
        },
        body: JSON.stringify({
          model: "qwen-image-3.5",
          input: { messages: [{ role: "user", content }] },
          parameters: {
            n: 1,
            size:
              options.size === "auto"
                ? undefined
                : options.size.replace("x", "*"),
            seed: options.seed,
            force_rgba: options.background === "transparent" || undefined,
            consistent_edit: options.inputFidelity === "high" || undefined,
          },
        }),
      }),
      signal,
    );
    if (!task.ok) {
      return {
        status: 502 as const,
        body: {
          error: {
            code: "DASHSCOPE_IMAGE_REQUEST_FAILED",
            message: "Could not submit image to DashScope.",
          },
        },
      };
    }
    // Both CLI refreshes and unattended jobs advance this same task. Never
    // enqueue the prompt, temporary reference URLs or a second submission.
    await set(
      enqueueBackgroundJob$,
      {
        ...pollJob,
        id: args.generationId,
        orgId: args.orgId,
        userId: args.userId,
        input: { taskId: task.value.task_id },
      },
      signal,
    );
    return null;
  },
);

const pollQwenImage$ = command(
  async (
    { get, set },
    job: ClaimedBackgroundJob,
    config: NonNullable<ReturnType<typeof dashScopeConfig>>,
    signal: AbortSignal,
  ) => {
    const generationId = job.id;
    const id = taskId.parse(job.input.taskId);
    const task = await requestTask(`${config.base}/tasks/${id}`, {
      headers: { Authorization: config.authorization },
      signal,
    });
    signal.throwIfAborted();
    if (task.task_id !== id) {
      throw new Error("Mismatched DashScope task");
    }
    if (task.task_status === "PENDING" || task.task_status === "RUNNING") {
      return "pending";
    }
    if (task.task_status !== "SUCCEEDED") {
      await set(
        failBuiltInGenerationJob$,
        {
          generationId,
          error: {
            code: "GENERATION_FAILED",
            message: "Qwen image generation failed.",
          },
        },
        signal,
      );
      return "done";
    }
    const active = await set(
      getBuiltInGenerationWebhookJob$,
      generationId,
      signal,
    );
    if (!active) {
      return "done";
    }
    const options = parseImageOptions(active.request);
    if (
      isBuiltInGenerationErrorResponse(options) ||
      options.provider !== "dashscope"
    ) {
      throw new Error("Invalid Qwen image request");
    }
    const { output, usage } = resultSchema.parse(task.body);
    const imageUrl = output.choices[0]?.message.content[0]?.image;
    if (
      !imageUrl ||
      usage.input_image_count !== options.sourceImageUrls.length
    ) {
      throw new Error("Invalid DashScope image result");
    }
    const pricing = await get(imagePricing$);
    signal.throwIfAborted();
    if (getMissingImagePricing(pricing, options.model).length) {
      throw new Error("Missing DashScope pricing");
    }
    const generation = await downloadQwenImage(
      { url: imageUrl, width: usage.output_width, height: usage.output_height },
      options,
      usage.input_image_count,
      signal,
    );
    signal.throwIfAborted();
    if (isBuiltInGenerationErrorResponse(generation)) {
      throw new Error(generation.body.error.code);
    }
    const result = await set(
      recordGeneratedImage$,
      {
        orgId: active.orgId,
        userId: active.userId,
        runId: active.runId ?? undefined,
        generationId,
        privateArtifacts: builtInGenerationIsPrivate(active.request),
        pricing,
        generation,
      },
      signal,
    );
    signal.throwIfAborted();
    await set(completeBuiltInGenerationJob$, { generationId, result }, signal);
    return "done";
  },
);

export const advanceQwenImages$ = command(
  async ({ set }, generationId: string | undefined, signal: AbortSignal) => {
    const config = dashScopeConfig();
    if (!config) {
      return 0;
    }
    // A request advances only its owned job. Cron picks up abandoned work
    // within the shared background budget, including expired worker leases.
    const budget = AbortSignal.any([
      signal,
      AbortSignal.timeout(generationId ? 30_000 : 10_000),
    ]);
    let processed = 0;
    while (!budget.aborted && processed < (generationId ? 1 : 10)) {
      const job = await set(
        claimBackgroundJob$,
        { ...pollJob, jobId: generationId },
        signal,
      );
      if (!job) {
        break;
      }
      // Owner refresh checked the generation (including its timeout) before
      // claiming it. Cron must apply that same check before contacting Alibaba.
      if (!generationId) {
        const current = await set(
          getBuiltInGenerationJob$,
          {
            generationId: job.id,
            userId: job.userId,
            orgId: job.orgId,
          },
          signal,
        );
        if (current?.status !== "running") {
          await set(
            transitionBackgroundJob$,
            job,
            { kind: "complete", checkpoint: {} },
            signal,
          );
          processed++;
          continue;
        }
      }
      const result = await settleIncludingAbort(
        set(pollQwenImage$, job, config, budget),
      );
      signal.throwIfAborted();
      const transition = !result.ok
        ? {
            kind: "retry" as const,
            error:
              result.error instanceof HttpStatusError
                ? `DashScope HTTP ${result.error.status}`
                : "Qwen image retrieval failed",
            availableAt: new Date(now() + 5000),
          }
        : result.value === "pending"
          ? { kind: "defer" as const, availableAt: new Date(now() + 1500) }
          : { kind: "complete" as const, checkpoint: {} };
      await set(transitionBackgroundJob$, job, transition, signal);
      signal.throwIfAborted();
      // Running jobs still have the same response on the owner route.
      if (generationId && transition.kind !== "complete") {
        return 0;
      }
      processed++;
    }
    return processed;
  },
);
