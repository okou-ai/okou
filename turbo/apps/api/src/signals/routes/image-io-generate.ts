import type { badRequestMessage } from "../../lib/error";
import { randomUUID } from "node:crypto";

import { command } from "ccstate";
import { imageIoGenerateContract } from "@okouai/api-contracts/contracts/image-io-generate";
import type { BuiltInGenerationRealtimeSubscription } from "@okouai/api-contracts/contracts/built-in-generation";
import {
  currentImageModelId,
  isQwenImageModel,
  qwenImageModel,
  type ImageModelId,
} from "@okouai/api-contracts/contracts/image-models";
import { isImageModelRestrictedForPlan } from "@okouai/api-contracts/contracts/image-model-price-tiers";
import {
  DEFAULT_IMAGE_MODEL,
  isExpandedImageModel,
} from "@okouai/core/image-model-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { and, eq, isNotNull } from "drizzle-orm";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { logger } from "../../lib/log";
import type { RouteEntry } from "../route-entry";
import { env } from "../../lib/env";
import { db$ } from "../external/db";
import { createBuiltInGenerationRealtimeSubscription$ } from "../external/realtime";
import { checkBillableOperationCredits$ } from "../services/billable-operation-admission.service";
import {
  getMissingImagePricing,
  imagePricing$,
  insufficientCredits,
  parseImageOptions,
  serviceUnavailable,
  submitFalImageQueueGeneration,
  type ImageOptions,
  type ImageProviderReferences,
} from "../services/image-generation.service";
import {
  builtInGenerationRequestWithInternal,
  createImageGenerationJob$,
  failBuiltInGenerationJobWithErrorResponse$,
  isBuiltInGenerationErrorResponse,
  markBuiltInGenerationRunning$,
  mergeBuiltInGenerationJobInternal$,
  type BuiltInGenerationErrorResponse,
} from "../services/built-in-generation.service";
import {
  dashScopeConfig,
  submitQwenImage$,
} from "../services/qwen-image.service";
import { falBuiltInGenerationWebhookUrl } from "../services/built-in-generation-provider-webhooks.service";
import { loadOrgPlanCapabilities$ } from "../services/org-plan-entitlement-read.service";
import { admitRunBuiltInImageGeneration$ } from "../services/run-built-in-admission.service";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { userModelPreference } from "../services/user-data.service";
import { checkFreeImageQuota$ } from "../services/free-image-quota.service";
import { resolveProviderReferenceUrls$ } from "../services/provider-reference-url.service";

const L = logger("ImageGeneration");
const imageBody$ = bodyResultOf(imageIoGenerateContract.post);

function imageProviderConfig(provider: ImageOptions["provider"]) {
  if (provider === "dashscope") {
    return dashScopeConfig();
  }
  const key = env("FAL_KEY");
  return key ? { provider: "fal" as const, key } : null;
}

interface ImageJobArgs {
  readonly generationId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly options: ImageOptions;
  readonly config: NonNullable<ReturnType<typeof imageProviderConfig>>;
}

function imageRequestRecord(options: ImageOptions): Record<string, unknown> {
  return {
    model: options.model,
    provider: options.provider,
    prompt: options.prompt,
    size: options.size,
    quality: options.quality,
    background: options.background,
    outputFormat: options.outputFormat,
    ...(options.outputCompression !== undefined
      ? { outputCompression: options.outputCompression }
      : {}),
    moderation: options.moderation,
    ...(options.seed !== undefined ? { seed: options.seed } : {}),
    safetyTolerance: options.safetyTolerance,
    enhancePrompt: options.enhancePrompt,
    sourceImageUrls: options.sourceImageUrls,
    maskImageUrl: options.maskImageUrl,
    inputFidelity: options.inputFidelity,
    imagePromptStrength: options.imagePromptStrength,
  };
}

function acceptedImageResponse(
  generationId: string,
  realtime: BuiltInGenerationRealtimeSubscription,
  provider: ImageOptions["provider"],
) {
  return {
    status: 202 as const,
    body: {
      generationId,
      type: "image" as const,
      status: "queued" as const,
      realtime,
      ...(provider === "dashscope"
        ? { clientReconciliation: true as const }
        : {}),
    },
  };
}

const resolveImageProviderReferences$ = command(
  async (
    { set },
    args: Pick<ImageJobArgs, "orgId" | "userId" | "options">,
    signal: AbortSignal,
  ): Promise<
    ImageProviderReferences | ReturnType<typeof badRequestMessage>
  > => {
    const sourceCount = args.options.sourceImageUrls.length;
    const urls = [
      ...args.options.sourceImageUrls,
      ...(args.options.maskImageUrl ? [args.options.maskImageUrl] : []),
    ];
    const resolved = await set(
      resolveProviderReferenceUrls$,
      { orgId: args.orgId, userId: args.userId, urls },
      signal,
    );
    if ("status" in resolved) {
      return resolved;
    }
    return {
      sourceImageUrls: resolved.slice(0, sourceCount),
      maskImageUrl: args.options.maskImageUrl
        ? resolved[sourceCount]
        : undefined,
    };
  },
);

const submitImageProviderJob$ = command(
  async (
    { set },
    args: ImageJobArgs,
    signal: AbortSignal,
  ): Promise<BuiltInGenerationErrorResponse | null> => {
    await set(markBuiltInGenerationRunning$, args.generationId, signal);

    const references = await set(resolveImageProviderReferences$, args, signal);
    if ("status" in references) {
      return await set(
        failBuiltInGenerationJobWithErrorResponse$,
        { generationId: args.generationId, errorResponse: references },
        signal,
      );
    }
    if (args.config.provider === "dashscope") {
      const errorResponse = await set(
        submitQwenImage$,
        {
          ...args,
          config: args.config,
          sourceImageUrls: references.sourceImageUrls,
        },
        signal,
      );
      if (!errorResponse) {
        return null;
      }
      return await set(
        failBuiltInGenerationJobWithErrorResponse$,
        {
          generationId: args.generationId,
          errorResponse,
        },
        signal,
      );
    }
    const handle = await submitFalImageQueueGeneration(
      args.options,
      references,
      args.config.key,
      falBuiltInGenerationWebhookUrl({ generationId: args.generationId }),
      signal,
    );
    signal.throwIfAborted();
    if (isBuiltInGenerationErrorResponse(handle)) {
      return await set(
        failBuiltInGenerationJobWithErrorResponse$,
        { generationId: args.generationId, errorResponse: handle },
        signal,
      );
    }
    await set(
      mergeBuiltInGenerationJobInternal$,
      {
        generationId: args.generationId,
        internal: {
          provider: "fal",
          providerJobId: handle.requestId,
          providerStatusUrl: handle.statusUrl,
          providerResponseUrl: handle.responseUrl,
          providerTask: "image",
        },
      },
      signal,
    );
    return null;
  },
);

const prepareImage$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const db = get(db$);
  const bodyResult = await get(imageBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const runId =
    auth.tokenType === "agent" || auth.tokenType === "sandbox"
      ? auth.runId
      : undefined;
  const orgId = auth.orgId;
  const userId = auth.userId;
  let model: ImageModelId | null = null;
  if (runId) {
    const [run] = await db
      .select({ selectedImageModel: activeAgentRuns.selectedImageModel })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.orgId, orgId),
          eq(activeAgentRuns.userId, userId),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    model = currentImageModelId(run?.selectedImageModel);
  }
  if (model === null) {
    const preference = await get(userModelPreference({ orgId, userId }));
    signal.throwIfAborted();
    model =
      preference.selectedExpandedImageModel ??
      preference.selectedImageModel ??
      DEFAULT_IMAGE_MODEL;
    if (isQwenImageModel(model)) {
      const features = await get(userFeatureSwitchContext(orgId, userId));
      signal.throwIfAborted();
      model = qwenImageModel(
        isFeatureEnabled(FeatureSwitchKey.QwenImage35, features),
      );
    }
  }
  let cachedPlanKey: string | null | undefined;
  const resolvePlanKey = async () => {
    if (cachedPlanKey === undefined) {
      const plan = await set(loadOrgPlanCapabilities$, orgId, signal);
      cachedPlanKey = plan?.planKey ?? null;
    }
    return cachedPlanKey;
  };
  if (
    isImageModelRestrictedForPlan(model, null) &&
    isImageModelRestrictedForPlan(model, await resolvePlanKey())
  ) {
    model = DEFAULT_IMAGE_MODEL;
  }
  const options = parseImageOptions(bodyResult.data, { model });
  if ("status" in options) {
    return options;
  }

  if (
    isExpandedImageModel(options.model) &&
    isImageModelRestrictedForPlan(options.model, null) &&
    isImageModelRestrictedForPlan(options.model, await resolvePlanKey())
  ) {
    return {
      status: 403 as const,
      body: {
        error: {
          code: "FORBIDDEN",
          message: "This image model requires a paid plan.",
        },
      },
    };
  }
  return { auth, runId, options };
});

const postImageInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const prepared = await set(prepareImage$, signal);
  if ("status" in prepared) {
    return prepared;
  }
  const { auth, runId, options } = prepared;

  const hasCredits = await set(
    checkBillableOperationCredits$,
    { orgId: auth.orgId, userId: auth.userId },
    signal,
  );
  if (!hasCredits) {
    return insufficientCredits();
  }
  const freeImageLimit = await set(
    checkFreeImageQuota$,
    { orgId: auth.orgId, userId: auth.userId, runId },
    signal,
  );
  if (freeImageLimit) {
    return freeImageLimit;
  }

  const pricing = await get(imagePricing$);
  signal.throwIfAborted();
  const missingPricing = getMissingImagePricing(pricing, options.model);
  if (missingPricing.length > 0) {
    L.error("Image generation pricing is not configured", {
      model: options.model,
      missingPricing,
    });
    return serviceUnavailable(
      "Image generation pricing is not configured",
      "NOT_CONFIGURED",
    );
  }

  const config = imageProviderConfig(options.provider);
  if (!config) {
    return serviceUnavailable(
      options.provider === "dashscope"
        ? "DashScope image generation is not configured"
        : "Fal image generation is not configured",
      "NOT_CONFIGURED",
    );
  }

  const generationId = randomUUID();
  const realtime = await set(
    createBuiltInGenerationRealtimeSubscription$,
    auth,
    generationId,
  );
  signal.throwIfAborted();
  const generationRequest = builtInGenerationRequestWithInternal(
    imageRequestRecord(options),
    {
      provider: options.provider,
      providerTask: "image",
    },
  );
  if (runId) {
    const admissionError = await set(
      admitRunBuiltInImageGeneration$,
      {
        runId,
        generationId,
        orgId: auth.orgId,
        userId: auth.userId,
        request: generationRequest,
      },
      signal,
    );
    if (admissionError) {
      return admissionError;
    }
  } else {
    await set(
      createImageGenerationJob$,
      {
        generationId,
        orgId: auth.orgId,
        userId: auth.userId,
        runId,
        request: generationRequest,
      },
      signal,
    );
  }

  const submitError = await set(
    submitImageProviderJob$,
    {
      generationId,
      orgId: auth.orgId,
      userId: auth.userId,
      options,
      config,
    },
    signal,
  );
  signal.throwIfAborted();
  if (submitError) {
    return submitError;
  }

  return acceptedImageResponse(generationId, realtime, options.provider);
});

const imageWriteAuth = {
  requireOrganization: true,
  agentAccess: true,
} as const;

export const imageIoGenerateRoutes: readonly RouteEntry[] = [
  {
    route: imageIoGenerateContract.postPrivate,
    handler: authRoute(imageWriteAuth, postImageInner$),
  },
  {
    route: imageIoGenerateContract.post,
    handler: authRoute(imageWriteAuth, postImageInner$),
  },
];
