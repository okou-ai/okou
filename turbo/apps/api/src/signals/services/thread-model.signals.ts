import {
  launchFrameworkForProviderType,
  type LaunchFramework,
} from "./launch-framework";
import { performance } from "node:perf_hooks";
import type { ChatInputModelSelection } from "@okouai/api-contracts/contracts/chat-input-model";
import {
  getFrameworkForType,
  isBuiltInModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  resolveRouteReasoningEffort,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  AUTO_RUN_KEY_VENDOR,
  PROACTIVE_RUN_KEY_VENDOR,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import type { SupportedFramework } from "@okouai/core/frameworks";
import { piCatalogModel } from "@okouai/core/pi-execution";
import { computed, type Computed } from "ccstate";
import {
  badRequestMessage,
  conflict,
  insufficientCredits,
  providerUnavailable,
} from "../../lib/error";
import { now } from "../../lib/time";
import { safeSync, settle } from "../utils";
import { hasSpendableCredits } from "./execution-credit-balance.service";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import type { ResolvedModelProviderEnvironment } from "./agent-run-contracts";
import type { ApiDispatchTimingCollector } from "./api-dispatch-timing.service";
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
import { isMemberSubscriptionRoute } from "./effective-model-route.service";
import { memberSubscriptionModelRoutesFromCatalog } from "./member-subscription-models.service";
import {
  catalogSubscriptionUpstreamModel,
  type ModelCatalog,
} from "./model-catalog.service";
import {
  isPersonalSubscriptionProviderType,
  type MemberModelAccountSnapshot,
} from "./model-provider-account.service";
import {
  prepareManagedModelEnvironment,
  prepareSubscriptionModelEnvironment,
} from "./model-provider.service";
import {
  type ModelFirstPin,
  resolveQueuedModelSelectionPinFromSnapshot,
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
import { checkOrgPlanRunAdmission } from "./run-admission.service";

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

type QueuedModelContext =
  | ThreadModelError
  | {
      readonly pin: ModelFirstPin;
      readonly creditSteerThreshold: number | undefined;
      readonly admissionError: ThreadModelError | undefined;
      readonly runCodexServiceTier: "fast" | "ultrafast" | undefined;
      readonly reasoningEffort: ReasoningEffort | undefined;
      readonly pricedBuiltInRoute: PricedBuiltInRoute | null | undefined;
    };

/** The selected model facts shared by prompt preparation and Run persistence. */
export interface ThreadModelSelection {
  readonly creditSteerThreshold: number | undefined;
  readonly owner: { readonly userId: string; readonly orgId: string };
  readonly pin: ModelFirstPin;
  readonly pricedBuiltInRoute: PricedBuiltInRoute | undefined;
  readonly codexServiceTier: "fast" | "ultrafast" | undefined;
  readonly reasoningEffort: ReasoningEffort | undefined;
  readonly piExecution: boolean;
  /** The CLI runtime the run executes in; Pi when Pi execution applies. */
  readonly cliAgentType: "pi" | LaunchFramework;
}

export interface ThreadModelSignals {
  /** The admitted model selection before any personal subscription account. */
  readonly modelSelection$: ThreadModelSelectionSignal;
  readonly subscriptionSelection$: Computed<
    Promise<ThreadModelSelection | ThreadModelError>
  >;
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
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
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
  const subscriptionSelection$ = createSubscriptionSelection(
    bootstrap,
    selection$,
    dispatchTiming$,
  );
  const providerContext$ = createProviderContext(
    bootstrap,
    subscriptionSelection$,
    dispatchTiming$,
  );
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
    subscriptionSelection$,
    requestedFramework$,
    modelRoute$,
    providerFramework$,
  };
}

function createQueuedModel(
  bootstrap: AgentRunContextSignals,
  effectiveSelection$: Computed<Promise<ChatInputModelSelection | null>>,
  isProactiveRun$: Computed<Promise<boolean>>,
) {
  const subscriptionModels$ = computed(async (get) => {
    return memberSubscriptionModelRoutesFromCatalog(
      await get(bootstrap.modelCatalog$),
      await get(bootstrap.memberRoutes$),
    );
  });
  const modelPin$: QueuedModelPinSignal = computed(async (get) => {
    const selection = await get(effectiveSelection$);
    if (!selection) {
      return badRequestMessage("Queued input is missing its model selection");
    }
    const pin = resolveQueuedModelSelectionPinFromSnapshot({
      catalog: await get(bootstrap.modelCatalog$),
      selectedModel: selection.selectedModel,
      subscriptionModels: await get(subscriptionModels$),
      memberProviderTypes: new Set(
        (await get(bootstrap.memberModels$)).providers.map((provider) => {
          return provider.type;
        }),
      ),
    });
    return "status" in pin ? pin : { pin, selection };
  });
  const pricedBuiltInRoute$ = createPricedBuiltInRoute(
    bootstrap,
    modelPin$,
    isProactiveRun$,
  );
  const providerAdmission$ = createProviderAdmission(
    bootstrap,
    modelPin$,
    isProactiveRun$,
  );
  const queuedModel$ = computed(async (get): Promise<QueuedModelContext> => {
    const [resolved] = await Promise.all([
      get(modelPin$),
      get(bootstrap.plan$),
    ]);
    if ("status" in resolved) {
      return resolved;
    }
    const { pin, selection } = resolved;
    const [admission, pricedBuiltInRoute] = await Promise.all([
      get(providerAdmission$),
      get(pricedBuiltInRoute$),
    ]);
    const unpriced =
      pricedBuiltInRoute === null && pin.selectedModel
        ? unpricedBuiltInModelRejection(
            {
              catalog: await get(bootstrap.modelCatalog$),
              model: pin.selectedModel,
              serviceTier: undefined,
            },
            await get(bootstrap.modelPricing$),
          )
        : undefined;
    return {
      pin,
      creditSteerThreshold: admission.creditSteerThreshold,
      admissionError:
        admission.error ??
        unpriced ??
        (admission.hasSpendableCredits ? undefined : insufficientCredits()),
      runCodexServiceTier: isAutoSelectedModel(pin.selectedModel)
        ? undefined
        : (selection.codexServiceTier ?? undefined),
      reasoningEffort: isAutoSelectedModel(pin.selectedModel)
        ? undefined
        : (selection.reasoningEffort ?? undefined),
      pricedBuiltInRoute,
    };
  });
  return queuedModel$;
}

function createPricedBuiltInRoute(
  bootstrap: AgentRunContextSignals,
  modelPin$: QueuedModelPinSignal,
  isProactiveRun$: Computed<Promise<boolean>>,
) {
  const pricedBuiltInRoute$ = computed(async (get) => {
    const resolved = await get(modelPin$);
    if (
      "status" in resolved ||
      !isBuiltInModelProviderType(resolved.pin.modelProviderType) ||
      !resolved.pin.selectedModel
    ) {
      return undefined;
    }
    const [catalog, modelPricing, keys, isProactiveRun] = await Promise.all([
      get(bootstrap.modelCatalog$),
      get(bootstrap.modelPricing$),
      get(bootstrap.managedModelKeys$),
      get(isProactiveRun$),
    ]);
    // Proactive Runs spend from their own managed key and are priced at 0 via @preset/okou-proactive.
    const vendor = isProactiveRun
      ? PROACTIVE_RUN_KEY_VENDOR
      : AUTO_RUN_KEY_VENDOR;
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

function createProviderAdmission(
  bootstrap: AgentRunContextSignals,
  modelPin$: QueuedModelPinSignal,
  isProactiveRun$: Computed<Promise<boolean>>,
) {
  const providerAdmission$ = computed(async (get) => {
    const resolved = await get(modelPin$);
    if ("status" in resolved) {
      throw new Error("Provider admission requires a valid queued model pin");
    }
    const { pin } = resolved;
    const [catalog, member, capabilities] = await Promise.all([
      get(bootstrap.modelCatalog$),
      get(bootstrap.memberRoutes$),
      get(bootstrap.plan$),
    ]);
    const effectiveModelProvider = pin.modelProviderType;
    const error = checkOrgPlanRunAdmission({
      catalog,
      capabilities,
      modelProviderType: effectiveModelProvider,
      selectedModel: pin.selectedModel,
      personalSubscription: isMemberSubscriptionRoute({
        catalog,
        member,
        model: pin.selectedModel,
        providerType: pin.modelProviderType,
      }),
    });
    if (
      error ||
      !isBuiltInModelProviderType(effectiveModelProvider) ||
      (await get(isProactiveRun$))
    ) {
      return {
        error,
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
  return providerAdmission$;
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
      if (model.admissionError) {
        return model.admissionError;
      }
      const modelProviderType = model.pin.modelProviderType;
      const pricedBuiltInRoute = model.pricedBuiltInRoute ?? undefined;
      if (
        isBuiltInModelProviderType(modelProviderType) &&
        !pricedBuiltInRoute
      ) {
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
        owner: { userId: bootstrap.userId, orgId: bootstrap.orgId },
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

function createSubscriptionSelection(
  bootstrap: AgentRunContextSignals,
  selection$: ThreadModelSelectionSignal,
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
) {
  const subscriptionSelection$ = computed(
    async (get): Promise<ThreadModelSelection | ThreadModelError> => {
      const selection = await get(selection$);
      if ("status" in selection) {
        return selection;
      }
      const pin = selection.pin;
      if (!isPersonalSubscriptionProviderType(pin.modelProviderType)) {
        return selection;
      }
      const providerType = pin.modelProviderType;
      const collector = get(dispatchTiming$);
      const startedAt = performance.now();
      return await (async () => {
        const candidates = personalSubscriptionAccountCandidates({
          providerType,
          modelProviderId: pin.modelProviderId,
          snapshot: await get(bootstrap.memberModels$),
        });
        const account =
          candidates.find((candidate) => {
            return candidate.id === pin.modelProviderId;
          }) ?? candidates[0];
        if (!account || account.type !== providerType) {
          return conflict(
            "The selected subscription account is unavailable. Reconnect it before starting another run.",
          );
        }
        return {
          ...selection,
          pin: { ...pin, modelProviderId: account.id },
        };
      })().finally(() => {
        collector.recordDuration(
          "api_dispatch_pre_create_agent_capture_subscription_account",
          "nested",
          performance.now() - startedAt,
          now(),
        );
      });
    },
  );
  return subscriptionSelection$;
}

function createProviderContext(
  bootstrap: AgentRunContextSignals,
  subscriptionSelection$: ThreadModelSignals["subscriptionSelection$"],
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
) {
  const providerContext$ = computed(async (get) => {
    const selection = await get(subscriptionSelection$);
    if ("status" in selection) {
      return selection;
    }
    const timing = get(dispatchTiming$);
    const framework = getFrameworkForType(selection.pin.modelProviderType);
    return { selection, timing, framework };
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
      if (isBuiltInModelProviderType(pin.modelProviderType)) {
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
      if (!pin.modelProviderId) {
        return null;
      }
      const source = memberAccountSourceFromSnapshot(
        await get(bootstrap.memberModels$),
        pin.modelProviderId,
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
      return prepareSubscriptionModelEnvironment(source, pin.selectedModel, {
        upstreamModel,
        userId: selection.owner.userId,
        sourceId: pin.modelProviderId,
      });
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
      const collector = context.timing;
      const startedAt = performance.now();
      const result = await settle(
        (async () => {
          return (
            (await get(modelEnvironment$)) ??
            providerUnavailable("No model provider is available for this run")
          );
        })().finally(() => {
          collector.recordDuration(
            "api_dispatch_prepare_context_resolve_model_provider",
            "nested",
            performance.now() - startedAt,
            now(),
          );
        }),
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

function personalSubscriptionAccountCandidates(args: {
  readonly providerType: string;
  readonly modelProviderId: string | null;
  readonly snapshot: MemberModelAccountSnapshot;
}) {
  const snapshot = args.snapshot;
  if (!isPersonalSubscriptionProviderType(args.providerType)) {
    throw new Error(
      "Subscription account snapshot requires a subscription provider",
    );
  }
  return snapshot.accounts.filter((account) => {
    if (
      account.orgId !== snapshot.orgId ||
      account.userId !== snapshot.userId
    ) {
      return false;
    }
    const activeType = account.type === args.providerType && account.isActive;
    return args.modelProviderId === null
      ? activeType
      : account.id === args.modelProviderId ||
          (account.modelProviderId === args.modelProviderId && activeType);
  });
}

function piConfigurationRouteError(
  error: unknown,
): ReturnType<typeof badRequestMessage> {
  if (error instanceof PiModelConfigurationError) {
    return badRequestMessage(error.message);
  }
  throw error;
}
