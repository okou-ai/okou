import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import type { V2ModelItem } from "@okouai/api-contracts/contracts/models";
import {
  isV2ModelAvailable,
  v2ModelAvailability,
  v2ModelProviderToSubscriptionType,
} from "@okouai/api-contracts/contracts/v2-model-helpers";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { command, computed, state } from "ccstate";
import {
  reloadThirdPartySubscriptions$,
  thirdPartySubscriptions$,
} from "../external/third-party-subscriptions.ts";
import {
  findUserModel,
  userModelAllowedForPlan,
  userModels$,
} from "../external/user-models.ts";

type PersonalModelProviderStatus =
  | {
      status: "connected";
      providerType: PersonalSubscriptionProviderType;
      modelLabel: string;
    }
  | {
      status: "missing";
      providerType: PersonalSubscriptionProviderType;
      modelLabel: string;
    }
  | {
      status: "needs_reconnect";
      providerType: PersonalSubscriptionProviderType;
      modelLabel: string;
      credentialId: string;
    };

type PersonalModelProviderStatusByModel = Readonly<
  Record<string, PersonalModelProviderStatus>
>;

const internalReloadPersonalModelProvider$ = state(0);

export const reloadPersonalModelProvider$ = command(({ set }) => {
  set(reloadThirdPartySubscriptions$);
  set(internalReloadPersonalModelProvider$, (value) => {
    return value + 1;
  });
});

function personalStatusForRunModel(
  runModel: V2ModelItem,
  personalProviders: readonly ModelProviderResponse[],
): PersonalModelProviderStatus | null {
  const providerType = v2ModelProviderToSubscriptionType(runModel.provider);
  const availability = v2ModelAvailability(runModel);
  if (availability === "plan_restricted" || providerType === null) {
    return null;
  }

  const provider = personalProviders.find((candidate) => {
    return candidate.type === providerType && candidate.isActive !== false;
  });
  const providerDetails = {
    providerType,
    modelLabel: runModel.name,
  };
  if (!provider) {
    return { ...providerDetails, status: "missing" };
  }
  if (provider.needsReconnect || availability === "reconnect_required") {
    return {
      ...providerDetails,
      status: "needs_reconnect",
      credentialId: provider.id,
    };
  }
  return { ...providerDetails, status: "connected" };
}

export const personalModelProvider$ = computed(
  async (get): Promise<PersonalModelProviderStatusByModel> => {
    get(internalReloadPersonalModelProvider$);
    const [models, personal] = await Promise.all([
      get(userModels$),
      get(thirdPartySubscriptions$),
    ]);

    const statuses: Record<string, PersonalModelProviderStatus> = {};
    for (const runModel of models.models) {
      if (isAutoSelectedModel(runModel.id)) {
        continue;
      }
      const status = personalStatusForRunModel(
        runModel,
        personal.subscriptions,
      );
      if (status) {
        statuses[runModel.id] = status;
      }
    }
    return statuses;
  },
);

export const selectedModelAvailable$ = command(
  async (
    { get },
    selectedModel: string | null,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const models = await get(userModels$);
    signal.throwIfAborted();
    const runModel = findUserModel(models, selectedModel);
    return (
      runModel !== undefined &&
      isV2ModelAvailable(runModel) &&
      userModelAllowedForPlan(runModel)
    );
  },
);
