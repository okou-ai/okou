import {
  launchFrameworkForProviderType,
  type LaunchFramework,
} from "./launch-framework";

import type { PersonalSubscriptionProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import type { ChatInputModelSelection } from "@okouai/api-contracts/contracts/chat-input-model";
import {
  MODEL_PROVIDER_LABELS,
  getFrameworkForType,
  isPersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  resolveRouteReasoningEffort,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  AUTO_RUN_KEY_VENDOR,
  PROACTIVE_RUN_KEY_VENDOR,
  PROACTIVE_RUN_UPSTREAM_MODEL,
} from "@okouai/core/auto-run-model";
import {
  isSupportedFramework,
  type SupportedFramework,
} from "@okouai/core/frameworks";
import { piCatalogModel } from "@okouai/core/pi-execution";
import { computed, type Computed } from "ccstate";
import {
  badRequestMessage,
  conflict,
  insufficientCredits,
  providerUnavailable,
} from "../../lib/error";

import { safeSync, settle } from "../utils";
import { hasSpendableCredits } from "./execution-credit-balance.service";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import type { ResolvedModelProviderEnvironment } from "./agent-run-contracts";

import {
  builtInModelRuntimeRouteFromSnapshot,
  unpricedBuiltInModelMessage,
} from "./built-in-model-runtime-route.service";
import {
  builtInRoutePricingFromSnapshot,
  type PricedBuiltInRoute,
} from "./built-in-route-pricing";
import {
  catalogRouteDefaultEffort,
  catalogRouteEfforts,
} from "./model-route-capabilities.service";
import type { MemberModelBootstrap } from "./model-bootstrap.service";
import { memberSubscriptionModelRoutesFromCatalog } from "./member-subscription-models.service";
import {
  catalogSubscriptionUpstreamModel,
  modelCatalogWithAutoPreset,
  type ModelCatalog,
} from "./model-catalog.service";
import { GROK_ACCOUNT_SECRET_NAMES } from "./model-provider-account.service";
import {
  prepareManagedModelEnvironment,
  prepareSubscriptionModelEnvironment,
} from "./model-provider.service";
import {
  type ModelFirstPin,
  resolveModelSelectionPin,
  replacementSubscriptionRequired,
} from "./model-selection.service";
import {
  managedSourceFromSnapshot,
  memberAccountSourceFromSnapshot,
} from "./model-source-context.service";
import { PiModelConfigurationError } from "./pi-model-configuration-error";
import {
  materializePreparedPiProvider,
  shouldUsePiExecution,
} from "./pi-sandbox-config";
import {
  checkOrgPlanRunAdmission,
  checkRestrictedPlanModelAccess,
} from "./run-admission.service";

export type ThreadModelError =
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof conflict>
  | ReturnType<typeof insufficientCredits>
  | ReturnType<typeof providerUnavailable>
  | NonNullable<ReturnType<typeof checkOrgPlanRunAdmission>>
  | {
      readonly status: 503;
      readonly body: {
        readonly error: {
          readonly code: "MODEL_PROVIDER_UNAVAILABLE";
          readonly message: string;
        };
      };
    };

type BoundModel =
  | {
      readonly kind: "auto";
      readonly modelProviderType: "built-in";
      readonly selectedModel: string;
      readonly accountId: null;
    }
  | {
      readonly kind: "personal";
      readonly modelProviderType: PersonalSubscriptionProviderType;
      readonly selectedModel: string;
      readonly accountId: string;
    };

type QueuedModelContext =
  | ThreadModelError
  | {
      readonly pin: BoundModel;
      readonly creditSteerThreshold: number | undefined;
      readonly runCodexServiceTier: "fast" | "ultrafast" | undefined;
      readonly reasoningEffort: ReasoningEffort | undefined;
      readonly pricedBuiltInRoute: PricedBuiltInRoute | undefined;
    };

/** The selected model facts shared by prompt preparation and Run persistence. */
export interface ThreadModelSelection {
  readonly creditSteerThreshold: number | undefined;
  readonly pin: BoundModel;
  readonly pricedBuiltInRoute: PricedBuiltInRoute | undefined;
  readonly codexServiceTier: "fast" | "ultrafast" | undefined;
  readonly reasoningEffort: ReasoningEffort | undefined;
  readonly piExecution: boolean;
  /** The CLI runtime the run executes in; Pi when Pi execution applies. */
  readonly cliAgentType: "pi" | LaunchFramework;
}

export interface ThreadModelSignals {
  /** The admitted model with the exact account bound for this claim. */
  readonly modelSelection$: ThreadModelSelectionSignal;
  readonly requestedFramework$: Computed<
    Promise<SupportedFramework | ThreadModelError>
  >;
  readonly modelRoute$: Computed<
    Promise<ResolvedModelProviderEnvironment | ThreadModelError>
  >;
  /** Provider-native framework; preserves provider-specific prompt guidance. */
  readonly providerFramework$: Computed<
    Promise<SupportedFramework | ThreadModelError>
  >;
}

type ThreadModelSelectionSignal = Computed<
  Promise<ThreadModelSelection | ThreadModelError>
>;
type QueuedModelPinSignal = Computed<
  Promise<
    | {
        readonly pin: ModelFirstPin;
        readonly selection: ChatInputModelSelection;
      }
    | ReturnType<typeof badRequestMessage>
  >
>;

/** Resolve one immutable event selection, then share its captured provider route. */
export function createThreadModelSignals(
  bootstrap: AgentRunContextSignals,
  chatThreadId: string,
  effectiveSelection$: Computed<Promise<ChatInputModelSelection | null>>,
  isProactiveRun$: Computed<Promise<boolean>>,
): ThreadModelSignals {
  const queuedModel$ = createQueuedModel(
    bootstrap,
    effectiveSelection$,
    isProactiveRun$,
  );
  const selection$ = createModelSelection(
    bootstrap,
    chatThreadId,
    queuedModel$,
  );
  const providerContext$ = createProviderContext(selection$);
  const requestedFramework$ = computed(
    async (get): Promise<SupportedFramework | ThreadModelError> => {
      const context = await get(providerContext$);
      return "status" in context ? context : context.framework;
    },
  );
  const modelEnvironment$ = createModelEnvironment(bootstrap, providerContext$);
  const modelRoute$ = createModelRoute(providerContext$, modelEnvironment$);
  const providerFramework$ = computed(
    async (get): Promise<SupportedFramework | ThreadModelError> => {
      const model = await get(modelRoute$);
      return "status" in model ? model : getFrameworkForType(model.type);
    },
  );
  return {
    modelSelection$: selection$,
    requestedFramework$,
    modelRoute$,
    providerFramework$,
  };
}

function createQueuedModelPin(
  bootstrap: AgentRunContextSignals,
  effectiveSelection$: Computed<Promise<ChatInputModelSelection | null>>,
): QueuedModelPinSignal {
  return computed(async (get) => {
    const selection = await get(effectiveSelection$);
    if (!selection) {
      return badRequestMessage("Queued input is missing its model selection");
    }
    const catalog = await get(bootstrap.modelCatalog$);
    const pin = resolveModelSelectionPin(
      {
        catalog,
        subscriptions: memberSubscriptionModelRoutesFromCatalog(
          catalog,
          await get(bootstrap.memberRoutes$),
        ),
      },
      selection.selectedModel,
      "queued",
    );
    if ("status" in pin) {
      return pin;
    }
    const required = replacementSubscriptionRequired(
      catalog,
      selection.selectedModel,
      pin,
    );
    // A retained disconnected account keeps the reconnect error.
    if (
      required &&
      !(await get(bootstrap.memberModels$)).providers.some((provider) => {
        return provider.type === required.subscriptionType;
      })
    ) {
      return required.response;
    }
    return { pin, selection };
  });
}

function createQueuedModel(
  bootstrap: AgentRunContextSignals,
  effectiveSelection$: Computed<Promise<ChatInputModelSelection | null>>,
  isProactiveRun$: Computed<Promise<boolean>>,
) {
  const modelPin$ = createQueuedModelPin(bootstrap, effectiveSelection$);
  const managedRoute$ = computed(async (get) => {
    const catalog = await get(bootstrap.modelCatalog$);
    return (await get(isProactiveRun$))
      ? {
          catalog: modelCatalogWithAutoPreset(
            catalog,
            PROACTIVE_RUN_UPSTREAM_MODEL,
          ),
          vendor: PROACTIVE_RUN_KEY_VENDOR,
        }
      : { catalog, vendor: AUTO_RUN_KEY_VENDOR };
  });
  const pricedBuiltInRoute$ = createPricedBuiltInRoute(
    bootstrap,
    modelPin$,
    managedRoute$,
  );
  const creditAdmission$ = createCreditAdmission(bootstrap, isProactiveRun$);
  const queuedModel$ = computed(async (get): Promise<QueuedModelContext> => {
    const [resolved, capabilities, catalog] = await Promise.all([
      get(modelPin$),
      get(bootstrap.plan$),
      get(bootstrap.modelCatalog$),
    ]);
    if ("status" in resolved) {
      return resolved;
    }
    const { pin, selection } = resolved;
    const route = {
      catalog,
      modelProviderType: pin.modelProviderType,
      selectedModel: pin.selectedModel,
    };
    const failure = checkOrgPlanRunAdmission(route, capabilities);
    if (failure) {
      return failure;
    }
    const account =
      pin.kind === "auto"
        ? undefined
        : resolveSubscriptionAccount(
            pin,
            await get(bootstrap.memberModels$),
            bootstrap,
          );
    if (account && "status" in account) {
      return account;
    }
    if (
      capabilities?.restrictedBuiltInModels &&
      (!account || account.needsReconnect)
    ) {
      const restricted = checkRestrictedPlanModelAccess(route);
      if (restricted) {
        return restricted;
      }
    }
    if (pin.kind !== "auto") {
      if (!account) {
        return subscriptionAccountUnavailable();
      }
      return {
        pin: {
          kind: "personal",
          selectedModel: pin.selectedModel,
          modelProviderType: pin.modelProviderType,
          accountId: account.id,
        },
        creditSteerThreshold: undefined,
        runCodexServiceTier: selection.codexServiceTier ?? undefined,
        reasoningEffort: selection.reasoningEffort ?? undefined,
        pricedBuiltInRoute: undefined,
      };
    }
    const [admission, pricedBuiltInRoute] = await Promise.all([
      get(creditAdmission$),
      get(pricedBuiltInRoute$),
    ]);
    if (admission.error) {
      return admission.error;
    }
    if (pricedBuiltInRoute === null) {
      const unpriced = unpricedBuiltInModelRejection(
        {
          catalog: (await get(managedRoute$)).catalog,
          model: pin.selectedModel,
          serviceTier: undefined,
        },
        await get(bootstrap.modelPricing$),
      );
      if (unpriced) {
        return unpriced;
      }
    }
    if (!admission.hasSpendableCredits) {
      return insufficientCredits();
    }
    return {
      pin: { ...pin, accountId: null },
      creditSteerThreshold: admission.creditSteerThreshold,
      runCodexServiceTier: undefined,
      reasoningEffort: undefined,
      pricedBuiltInRoute: pricedBuiltInRoute ?? undefined,
    };
  });
  return queuedModel$;
}

function createPricedBuiltInRoute(
  bootstrap: AgentRunContextSignals,
  modelPin$: QueuedModelPinSignal,
  managedRoute$: Computed<Promise<{ catalog: ModelCatalog; vendor: string }>>,
) {
  const pricedBuiltInRoute$ = computed(async (get) => {
    const resolved = await get(modelPin$);
    if ("status" in resolved || resolved.pin.kind !== "auto") {
      return undefined;
    }
    const [{ catalog, vendor }, modelPricing, keys] = await Promise.all([
      get(managedRoute$),
      get(bootstrap.modelPricing$),
      get(bootstrap.managedModelKeys$),
    ]);
    const pricing = builtInRoutePricingFromSnapshot(
      { serviceTier: undefined },
      modelPricing,
    );
    const runtimeRoute = builtInModelRuntimeRouteFromSnapshot({
      catalog,
      selectedModel: resolved.pin.selectedModel,
      modelKeyId: keys.find((key) => {
        return key.vendor === vendor;
      })?.id,
      routePricing: pricing,
    });
    return runtimeRoute ? { runtimeRoute, catalog, pricing } : null;
  });
  return pricedBuiltInRoute$;
}

function createCreditAdmission(
  bootstrap: AgentRunContextSignals,
  isProactiveRun$: Computed<Promise<boolean>>,
) {
  return computed(async (get) => {
    if (await get(isProactiveRun$)) {
      return {
        error: undefined,
        hasSpendableCredits: true,
        creditSteerThreshold: undefined,
      };
    }
    const balance = await get(bootstrap.credits$);
    // Capture the admission balance once. Later charges must not move the threshold.
    const available = balance
      ? balance.usagePackCredits + Math.max(0, balance.spendableCredits)
      : 0;
    return {
      error: balance ? undefined : insufficientCredits(),
      hasSpendableCredits: hasSpendableCredits(balance),
      creditSteerThreshold:
        available > 1 ? Math.min(500, Math.floor(available / 2)) : undefined,
    };
  });
}

function createModelSelection(
  bootstrap: AgentRunContextSignals,
  chatThreadId: string,
  queuedModel$: ReturnType<typeof createQueuedModel>,
) {
  const selection$ = computed(
    async (get): Promise<ThreadModelSelection | ThreadModelError> => {
      const model = await get(queuedModel$);
      if ("status" in model) {
        return model;
      }
      const modelProviderType = model.pin.modelProviderType;
      const pricedBuiltInRoute = model.pricedBuiltInRoute;
      if (model.pin.kind === "auto" && !pricedBuiltInRoute) {
        return {
          status: 503,
          body: {
            error: {
              code: "MODEL_PROVIDER_UNAVAILABLE",
              message:
                "Every built-in model route for this model is temporarily unavailable",
            },
          },
        };
      }
      const catalog = await get(bootstrap.modelCatalog$);
      const piExecution = shouldUsePiExecution({
        chatThreadId,
        modelProviderType,
        catalogModel: piCatalogModel(catalog, model.pin.selectedModel),
        codexServiceTier: model.runCodexServiceTier,
        builtInModelRuntimeRoute: pricedBuiltInRoute?.runtimeRoute,
      });
      return {
        pin: model.pin,
        creditSteerThreshold: model.creditSteerThreshold,
        pricedBuiltInRoute,
        codexServiceTier: model.runCodexServiceTier,
        reasoningEffort: resolveRouteReasoningEffort({
          model: model.pin.selectedModel,
          effort: model.reasoningEffort,
          efforts: catalogRouteEfforts(
            catalog,
            model.pin.selectedModel,
            modelProviderType,
          ),
          defaultEffort: catalogRouteDefaultEffort(
            catalog,
            model.pin.selectedModel,
            modelProviderType,
          ),
          piExecution,
          runtimeProviderType:
            pricedBuiltInRoute?.runtimeRoute.providerType ?? modelProviderType,
        }),
        piExecution,
        cliAgentType: piExecution
          ? "pi"
          : launchFrameworkForProviderType(modelProviderType),
      };
    },
  );
  return selection$;
}

/** Resolve the exact active account from this claim's connected member snapshot. */
function resolveSubscriptionAccount(
  pin: Exclude<ModelFirstPin, { kind: "auto" }>,
  member: MemberModelBootstrap,
  owner: Pick<AgentRunContextSignals, "orgId" | "userId">,
) {
  const account =
    pin.kind === "personal"
      ? member.accounts.find((candidate) => {
          return (
            candidate.orgId === owner.orgId &&
            candidate.userId === owner.userId &&
            candidate.type === pin.modelProviderType &&
            candidate.modelProviderId === pin.providerId &&
            candidate.isActive
          );
        })
      : undefined;
  if (pin.modelProviderType !== "grok") {
    return account;
  }
  // Only reconnecting the member's Grok account can restore this route.
  if (!account) {
    return subscriptionAccountUnavailable();
  }
  if (
    account.needsReconnect ||
    !account.externalAccountId ||
    !GROK_ACCOUNT_SECRET_NAMES.every((name) => {
      return member.rows.some((row) => {
        return row.account.id === account.id && row.secret?.name === name;
      });
    })
  ) {
    return conflict(
      "Reconnect the selected Grok account before starting a run.",
    );
  }
  return account;
}

function subscriptionAccountUnavailable() {
  return conflict(
    "The selected subscription account is unavailable. Reconnect it before starting another run.",
  );
}

function createProviderContext(selection$: ThreadModelSelectionSignal) {
  const providerContext$ = computed(async (get) => {
    const selection = await get(selection$);
    if ("status" in selection) {
      return selection;
    }
    const framework = getFrameworkForType(selection.pin.modelProviderType);
    if (!isSupportedFramework(framework)) {
      const label = MODEL_PROVIDER_LABELS[selection.pin.modelProviderType];
      return conflict(`${label} execution is not available on this Runner.`);
    }
    return { selection, framework };
  });
  return providerContext$;
}

function createModelEnvironment(
  bootstrap: AgentRunContextSignals,
  providerContext$: ReturnType<typeof createProviderContext>,
) {
  const modelEnvironment$ = computed(
    async (get): Promise<ResolvedModelProviderEnvironment | null> => {
      const context = await get(providerContext$);
      if ("status" in context) {
        return null;
      }
      const { selection, framework } = context;
      const pin = selection.pin;
      if (pin.kind === "auto") {
        const route = selection.pricedBuiltInRoute?.runtimeRoute;
        if (!route) {
          return null;
        }
        const source = managedSourceFromSnapshot(
          (await get(bootstrap.managedModelKeys$)).find((key) => {
            return key.id === route.modelKeyId;
          }),
        );
        return source
          ? prepareManagedModelEnvironment(source, {
              framework,
              selectedModel: pin.selectedModel,
              builtInModelRuntimeRoute: route,
            })
          : null;
      }
      const source = memberAccountSourceFromSnapshot(
        await get(bootstrap.memberModels$),
        pin.accountId,
      );
      if (!source) {
        return null;
      }
      const type = source.configuration.providerType;
      if (
        !pin.selectedModel ||
        !isPersonalSubscriptionProviderType(type) ||
        pin.modelProviderType !== type
      ) {
        return null;
      }
      const upstreamModel = catalogSubscriptionUpstreamModel(
        await get(bootstrap.modelCatalog$),
        pin.selectedModel,
        type,
      );
      if (!upstreamModel) {
        return null;
      }
      return prepareSubscriptionModelEnvironment(
        source,
        pin.selectedModel,
        upstreamModel,
      );
    },
  );
  return modelEnvironment$;
}

function createModelRoute(
  providerContext$: ReturnType<typeof createProviderContext>,
  modelEnvironment$: ReturnType<typeof createModelEnvironment>,
) {
  const modelRoute$ = computed(
    async (
      get,
    ): Promise<ResolvedModelProviderEnvironment | ThreadModelError> => {
      const context = await get(providerContext$);
      if ("status" in context) {
        return context;
      }
      const result = await settle(
        (async () => {
          return (
            (await get(modelEnvironment$)) ??
            providerUnavailable("No model provider is available for this run")
          );
        })(),
      );
      if (!result.ok) {
        return piConfigurationRouteError(result.error);
      }
      const provider = result.value;
      if ("status" in provider) {
        return provider;
      }
      const selection = context.selection;
      const materialized = safeSync(() => {
        return materializePreparedPiProvider(selection.piExecution, provider);
      });
      return "ok" in materialized
        ? materialized.ok
        : piConfigurationRouteError(materialized.error);
    },
  );
  return modelRoute$;
}

function unpricedBuiltInModelRejection(
  args: Parameters<typeof builtInRoutePricingFromSnapshot>[0] & {
    readonly catalog: ModelCatalog;
    readonly model: string;
  },
  pricing: Parameters<typeof builtInRoutePricingFromSnapshot>[1],
): ThreadModelError | undefined {
  const message = unpricedBuiltInModelMessage(
    args.catalog,
    args.model,
    builtInRoutePricingFromSnapshot(args, pricing),
  );
  return message
    ? {
        status: 503,
        body: { error: { code: "MODEL_PROVIDER_UNAVAILABLE", message } },
      }
    : undefined;
}

function piConfigurationRouteError(
  error: unknown,
): ReturnType<typeof badRequestMessage> {
  if (error instanceof PiModelConfigurationError) {
    return badRequestMessage(error.message);
  }
  throw error;
}
