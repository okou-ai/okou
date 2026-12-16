import { command, computed, type Computed } from "ccstate";
import {
  formatRunFailureForExternalSurface,
  formatPersonalSubscriptionUsageLimitForExternalSurface,
} from "@okouai/api-contracts/contracts/errors";
import {
  modelProviderTypeSchema,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import { normalizeRunModelId } from "../../lib/model-provider-config";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";

import { env } from "../../lib/env";
import { db$ } from "../external/db";
import {
  launchFrameworkForProviderType,
  type LaunchFramework,
} from "./launch-framework";
import {
  catalogDisplayName,
  modelCatalog$,
  type ModelCatalog,
} from "./model-catalog.service";

interface RunErrorProviderContext {
  readonly status: string;
  readonly modelProviderType: ModelProviderType | null;
  readonly failureReason: RunFailureReasonToken | null;
  readonly framework: LaunchFramework | null;
  readonly selectedModel: string | null;
}

interface FormatRunErrorLikeWebMessageParams {
  readonly failureReason?: RunFailureReasonToken;
  readonly framework: LaunchFramework | null;
  readonly modelProviderType: ModelProviderType | null;
  readonly selectedModel: string | null;
}

function buildModelProvidersUrl(): string {
  const appUrl = env("APP_URL");
  return `${appUrl}/?settings=model`;
}

function formatLatestSessionProviderType(
  value: string | null,
): ModelProviderType | null {
  if (value === null) {
    return null;
  }
  const parsed = modelProviderTypeSchema.safeParse(value);
  return parsed.success ? parsed.data : null;
}

export interface RunErrorRunSnapshot {
  readonly status: string;
  readonly modelProvider: string | null;
  readonly modelRuntimeProvider: string | null;
  readonly failureReason: RunFailureReasonToken | null;
  readonly selectedModel: string | null;
}

function buildRunErrorProviderContext(
  run: RunErrorRunSnapshot,
): RunErrorProviderContext {
  const modelProviderType = formatLatestSessionProviderType(run.modelProvider);
  const modelRuntimeProviderType = formatLatestSessionProviderType(
    run.modelRuntimeProvider,
  );
  const frameworkProviderType = modelRuntimeProviderType ?? modelProviderType;

  return {
    status: run.status,
    modelProviderType,
    failureReason: run.failureReason,
    framework:
      frameworkProviderType === null
        ? null
        : launchFrameworkForProviderType(frameworkProviderType),
    selectedModel: run.selectedModel,
  };
}

/**
 * User-facing name of a run's model: the catalog display name of the model
 * the run actually used. Retired catalog rows keep their own display name, so
 * history never shows a replacement's name. Models outside the catalog are
 * shown verbatim.
 */
async function resolveRunModelDisplayName(
  catalogSnapshot: ModelCatalog,
  selectedModel: string,
): Promise<string> {
  const catalog = await catalogSnapshot;
  return catalogDisplayName(catalog, normalizeRunModelId(selectedModel.trim()));
}

function formatRunErrorLikeWebMessage(
  params: FormatRunErrorLikeWebMessageParams,
): Computed<Promise<string>> {
  return computed(async (get): Promise<string> => {
    const { modelProviderType, selectedModel } = params;
    let selectedModelLabel: string | null = null;
    if (selectedModel?.trim()) {
      const catalog = await get(modelCatalog$);
      // Preserve the original eager receiver read before model formatting.
      get(db$);
      selectedModelLabel = await resolveRunModelDisplayName(
        catalog,
        selectedModel,
      );
    }
    return formatRunFailureForExternalSurface({
      failureReason: params.failureReason,
      framework: params.framework,
      selectedModelLabel,
      modelProviderType,
      claudeCodeCredentialRecovery: {
        modelProviderType,
        modelProvidersUrl: buildModelProvidersUrl(),
      },
    });
  });
}

export const RUN_CANCELLED_MESSAGE = "Run cancelled";

export const formatRunErrorForRunOwner$ = command(
  async (
    { get },
    params: {
      readonly externalSurface: boolean;
      readonly runSnapshot: RunErrorRunSnapshot;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const providerContext = buildRunErrorProviderContext(params.runSnapshot);
    if (providerContext.status === "cancelled") {
      return RUN_CANCELLED_MESSAGE;
    }
    if (providerContext.status === "timeout") {
      return "Run timed out";
    }

    const message = await get(
      formatRunErrorLikeWebMessage({
        failureReason: providerContext.failureReason ?? undefined,
        framework: providerContext.framework,
        modelProviderType: providerContext.modelProviderType,
        selectedModel: providerContext.selectedModel,
      }),
    );
    signal.throwIfAborted();
    if (!params.externalSurface) {
      return message;
    }
    return (
      formatPersonalSubscriptionUsageLimitForExternalSurface({
        failureReason: providerContext.failureReason,
        modelProviderType: providerContext.modelProviderType,
        modelProvidersUrl: buildModelProvidersUrl(),
      }) ?? message
    );
  },
);
