import { isChatEventContentTextType } from "@okouai/api-contracts/contracts/chat-events";
import {
  getCodexChatGptAccountUnsupportedModel,
  isAgentExecutionTimeoutRunError,
} from "@okouai/api-contracts/contracts/errors";
import type { ModelProviderFramework } from "@okouai/api-contracts/contracts/model-provider-types";
import type {
  ModelProviderResponse,
  PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import { v2ModelProviderToSubscriptionType } from "@okouai/api-contracts/contracts/v2-model-helpers";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { personalSubscriptionsContract } from "@okouai/api-contracts/client/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/client/third-party-subscriptions";
import {
  normalizeRunFailureReason,
  type KnownRunFailureReason,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, type Computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { personalModelProviderAccountRevision$ } from "../external/third-party-subscriptions.ts";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import { resetPersonalCodexAccountSubscriptionUsage$ } from "../okou-page/settings/personal-model-providers.ts";
import { textToMessageDocument } from "../okou-page/user-message-document-codec.ts";
import type { ChatEventSignals } from "./chat-event-signals.ts";
import type { ChatEventGroup } from "./chat-event.ts";
import { threadMeta } from "./chat-thread-event-sourcing.ts";
import { runOptionsFromModelProviderSelection } from "./model-selection-request.ts";

type AssistantErrorRecoveryKind =
  | "subscription-error"
  | "usage-limit"
  | "model-capacity"
  | "model-unavailable"
  | "provider-retryable"
  | "provider-settings"
  | "new-chat-required"
  | "input-too-large"
  | "output-token-limit"
  | "terms-acceptance-required"
  | "safety-policy-refusal"
  | "execution-timeout"
  | "autonomy-budget-exhausted";
type AssistantErrorRecoveryWindow =
  "five-hour" | "weekly" | "model" | "unknown";
type SubscriptionResetWindow = Exclude<
  AssistantErrorRecoveryWindow,
  "model" | "unknown"
>;

type AssistantErrorRecoveryFramework = ModelProviderFramework | "antigravity";

/**
 * The personal subscription the thread's current model routes through. The
 * card reads the route the next run will take rather than the failed run's
 * captured account: retrying always goes through the current route.
 */
interface CurrentPersonalSubscription {
  readonly providerType: PersonalSubscriptionProviderType;
  readonly framework: AssistantErrorRecoveryFramework;
}

interface RecoveryDetails {
  readonly framework: AssistantErrorRecoveryFramework | null;
  readonly limitWindow: AssistantErrorRecoveryWindow | null;
  readonly retryLabel: string | null;
}
type LegacyClassification = RecoveryDetails & {
  readonly kind:
    | "usage-limit"
    | "model-capacity"
    | "model-unavailable"
    | "execution-timeout"
    | "autonomy-budget-exhausted"
    | "subscription-error";
};
type ClassifiedAssistantError = {
  readonly sourceEventId: string;
  readonly providerMessage: string;
} & (
  | (LegacyClassification & { readonly failureReason: null })
  | (RecoveryDetails & {
      readonly failureReason: KnownRunFailureReason;
      readonly kind: AssistantErrorRecoveryKind;
    })
);

export type AssistantErrorRecovery = ClassifiedAssistantError & {
  /** Present when the current route is a personal subscription. */
  readonly personalSubscription: "connected" | "disconnected" | null;
  readonly accountLabel: string | null;
  readonly resetWindows: readonly {
    readonly limitWindow: SubscriptionResetWindow;
    readonly resetAt: string | null;
  }[];
  readonly actions: {
    readonly tryAgain: boolean;
    readonly resetAndTryAgain: {
      readonly resetsRemaining: number;
      readonly accountId: string;
    } | null;
  };
};

interface SubscriptionReset {
  readonly resetAt: string | null;
  readonly limitWindow: SubscriptionResetWindow;
}

const CONTINUE_PROMPT = "continue";

function normalizedProviderMessage(error: string): string {
  return error.replace(/\s+/gu, " ").trim();
}

function resetLabelFromProviderMessage(error: string): string | null {
  const match = error.match(/\b(?:resets?|try again at)\s+(.+)$/iu);
  return match?.[1]?.trim().replace(/[.!]+$/u, "") ?? null;
}

function claudeLimitWindow(error: string): AssistantErrorRecoveryWindow | null {
  if (/\bweekly\b/iu.test(error)) {
    return "weekly";
  }
  if (/\b(?:session|5[- ]hour)\b/iu.test(error)) {
    return "five-hour";
  }
  if (/\b(?:opus|sonnet|haiku)\b/iu.test(error)) {
    return "model";
  }
  return null;
}

function isClaudeUsageLimit(error: string): boolean {
  return (
    /you(?:'|’)ve hit your (?:session|weekly|5[- ]hour|opus(?:\s+[\w.-]+)?|sonnet(?:\s+[\w.-]+)?|haiku(?:\s+[\w.-]+)?) limit\b/iu.test(
      error,
    ) || /\bclaude(?: code)? (?:rate|usage) limit reached\b/iu.test(error)
  );
}

function isCodexUsageLimit(error: string): boolean {
  return /you(?:'|’)ve hit your usage limit\b/iu.test(error);
}

export function isLegacyUsageLimitError(error: string): boolean {
  return isCodexUsageLimit(error) || isClaudeUsageLimit(error);
}

function isCodexModelCapacity(error: string): boolean {
  return /selected model is at capacity\.? please try a different model/iu.test(
    error,
  );
}

function isClaudeModelCapacity(error: string): boolean {
  return (
    /\bclaude\b.*\b(?:is overloaded|overloaded|at capacity)\b/iu.test(error) ||
    /\b529\b.*\boverload/iu.test(error) ||
    /\boverloaded_error\b/iu.test(error)
  );
}

function classifyAssistantErrorFromText(
  error: string,
): LegacyClassification | null {
  const normalized = normalizedProviderMessage(error);
  const plain = { framework: null, limitWindow: null, retryLabel: null };
  if (isAgentExecutionTimeoutRunError(normalized)) {
    return { ...plain, kind: "execution-timeout" };
  }
  if (normalized.toUpperCase() === "AUTONOMY_BUDGET_EXHAUSTED") {
    return { ...plain, kind: "autonomy-budget-exhausted" };
  }
  if (getCodexChatGptAccountUnsupportedModel(error) !== undefined) {
    return { ...plain, kind: "model-unavailable", framework: "codex" };
  }
  if (isCodexModelCapacity(normalized)) {
    return { ...plain, kind: "model-capacity", framework: "codex" };
  }
  if (isClaudeModelCapacity(normalized)) {
    return { ...plain, kind: "model-capacity", framework: "claude-code" };
  }
  if (isCodexUsageLimit(normalized)) {
    return {
      kind: "usage-limit",
      framework: "codex",
      limitWindow: /\busage limit for\b/iu.test(normalized)
        ? "model"
        : "unknown",
      retryLabel: resetLabelFromProviderMessage(normalized),
    };
  }
  if (isClaudeUsageLimit(normalized)) {
    return {
      kind: "usage-limit",
      framework: "claude-code",
      limitWindow: claudeLimitWindow(normalized) ?? "unknown",
      retryLabel: resetLabelFromProviderMessage(normalized),
    };
  }
  return null;
}

const STRUCTURED_RECOVERY_KIND = Object.freeze({
  unknown: null,
  finalization_failed: null,
  heartbeat_failed: null,
  session_history_limit: "new-chat-required",
  guest_root_filesystem_full: "provider-retryable",
  guest_home_filesystem_full: "provider-retryable",
  guest_memory_oom_killed: "provider-retryable",
  sandbox_dns_readiness_failed: "provider-retryable",
  execution_timeout: "execution-timeout",
  insufficient_credits: null,
  provider_insufficient_credits: "provider-settings",
  invalid_api_key: "provider-settings",
  invalid_credentials: "provider-settings",
  terms_acceptance_required: "terms-acceptance-required",
  account_verification_required: null,
  google_account_verification_required: null,
  context_window_exceeded: "new-chat-required",
  input_too_large: "input-too-large",
  provider_image_too_large: "input-too-large",
  output_token_limit: "output-token-limit",
  provider_rate_limited: "provider-retryable",
  provider_overloaded: "model-capacity",
  provider_stream_error: null,
  provider_stream_timeout: "provider-retryable",
  provider_request_timeout: "provider-retryable",
  provider_queue_timeout: "provider-retryable",
  codex_access_program_unavailable: "provider-retryable",
  provider_server_error: "provider-retryable",
  firewall_auth_failed: null,
  provider_bad_request: "provider-retryable",
  response_connection_lost: "provider-retryable",
  safety_policy_refusal: "safety-policy-refusal",
  reconnect_required: "provider-settings",
  unsupported_model: "model-unavailable",
  provider_model_restricted: "model-unavailable",
  usage_limit: "usage-limit",
} satisfies Record<KnownRunFailureReason, AssistantErrorRecoveryKind | null>);

export function structuredFailureHasActions(
  reason: KnownRunFailureReason,
): boolean {
  const kind = STRUCTURED_RECOVERY_KIND[reason];
  return kind !== null && kind !== "input-too-large";
}

function latestAssistantErrorCandidate(groups: readonly ChatEventGroup[]) {
  const group = groups.at(-1);
  if (group?.role !== "assistant") {
    return null;
  }
  for (let index = group.events.length - 1; index >= 0; index--) {
    const event = group.events[index]!;
    if (event.eventType === "run.failed") {
      return event;
    }
    if (event.eventType === "output.error") {
      return event.error ? event : null;
    }
    if (
      event.eventType === "run.cancelled" ||
      event.eventType === "input.rejected" ||
      (isChatEventContentTextType(event.eventType) && event.content)
    ) {
      return null;
    }
  }
  return null;
}

function isUsageWindowExhausted(
  value:
    | NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
    | null
    | undefined,
): boolean {
  return (
    value !== null &&
    value !== undefined &&
    (value.remainingPercent === 0 ||
      (value.usedPercent !== null && value.usedPercent >= 100))
  );
}

function exhaustedUsageWindows(
  provider: ModelProviderResponse,
): readonly SubscriptionReset[] {
  const usage = provider.subscriptionUsage;
  if (!usage) {
    return [];
  }
  const windows = [
    { limitWindow: "five-hour" as const, value: usage.fiveHour },
    { limitWindow: "weekly" as const, value: usage.weekly },
  ];
  return windows.flatMap(({ limitWindow, value }) => {
    return isUsageWindowExhausted(value)
      ? [{ limitWindow, resetAt: value?.resetAt ?? null }]
      : [];
  });
}

function needsTargetedUsageLimitRefresh(
  provider: ModelProviderResponse,
  limitWindow: AssistantErrorRecoveryWindow | null,
): boolean {
  if (limitWindow === "five-hour") {
    return !isUsageWindowExhausted(provider.subscriptionUsage?.fiveHour);
  }
  if (limitWindow === "weekly") {
    return !isUsageWindowExhausted(provider.subscriptionUsage?.weekly);
  }
  if (limitWindow === "unknown") {
    return exhaustedUsageWindows(provider).length === 0;
  }
  return false;
}

function providerSubscriptionResets(
  provider: ModelProviderResponse | undefined,
  limitWindow: AssistantErrorRecoveryWindow | null,
): readonly SubscriptionReset[] {
  if (!provider) {
    return [];
  }
  if (limitWindow === "five-hour" || limitWindow === "weekly") {
    const usage = provider.subscriptionUsage;
    const window = limitWindow === "weekly" ? usage?.weekly : usage?.fiveHour;
    return [{ limitWindow, resetAt: window?.resetAt ?? null }];
  }
  return limitWindow === "unknown" ? exhaustedUsageWindows(provider) : [];
}

function recoveryFrameworkForProviderType(
  providerType: PersonalSubscriptionProviderType,
): AssistantErrorRecoveryFramework {
  switch (providerType) {
    case "claude-code-oauth-token": {
      return "claude-code";
    }
    case "codex-oauth-token": {
      return "codex";
    }
    case "antigravity": {
      return "antigravity";
    }
  }
}

function createCurrentPersonalSubscriptionComputed(
  selectedModel$: Computed<string | null>,
): Computed<Promise<CurrentPersonalSubscription | null>> {
  return computed(async (get): Promise<CurrentPersonalSubscription | null> => {
    const selectedModel = get(selectedModel$);
    if (selectedModel === null) {
      return null;
    }
    const models = await get(userModels$);
    const runModel = findUserModel(models, selectedModel);
    if (!runModel) {
      return null;
    }
    const providerType = v2ModelProviderToSubscriptionType(runModel.provider);
    if (providerType === null) {
      return null;
    }
    return {
      providerType,
      framework: recoveryFrameworkForProviderType(providerType),
    };
  });
}

/** Output errors retain their separate subscription recovery contract. */
export function isBillingRecoveryError(error: string): boolean {
  const normalized = error.trim().toLowerCase();
  return normalized === "insufficient_credits" || normalized === "pro_required";
}

type ErrorCandidate = ReturnType<typeof latestAssistantErrorCandidate>;

/** Structured failures never consult legacy provider text. */
function createClassifiedAssistantErrorComputed(
  candidate$: Computed<Promise<ErrorCandidate>>,
  currentPersonalSubscription$: Computed<
    Promise<CurrentPersonalSubscription | null>
  >,
): Computed<Promise<ClassifiedAssistantError | null>> {
  return computed(async (get): Promise<ClassifiedAssistantError | null> => {
    const event = await get(candidate$);
    if (!event) {
      return null;
    }
    if (event.eventType === "run.failed") {
      const failureReason = normalizeRunFailureReason(event.failureReason);
      const kind = STRUCTURED_RECOVERY_KIND[failureReason];
      if (!kind) {
        return null;
      }
      const limit = kind === "usage-limit";
      return {
        sourceEventId: event.id,
        failureReason,
        providerMessage: "",
        kind,
        framework: limit
          ? ((await get(currentPersonalSubscription$))?.framework ?? null)
          : null,
        limitWindow: limit ? "unknown" : null,
        retryLabel: null,
      };
    }
    const source = {
      sourceEventId: event.id,
      failureReason: null,
      providerMessage: event.error,
    };
    const classification = classifyAssistantErrorFromText(event.error);
    if (classification) {
      return { ...source, ...classification };
    }
    if (isBillingRecoveryError(event.error)) {
      return null;
    }
    const subscription = await get(currentPersonalSubscription$);
    return subscription
      ? {
          ...source,
          kind: "subscription-error",
          framework: subscription.framework,
          limitWindow: null,
          retryLabel: null,
        }
      : null;
  });
}

interface PersonalSubscriptionRecovery {
  readonly personalSubscription: AssistantErrorRecovery["personalSubscription"];
  readonly provider: ModelProviderResponse | undefined;
}

/**
 * The newest failure in the thread. A usage limit is reported after the page
 * may already have read the subscription usage, so each new failure keys a
 * fresh read of the accounts rather than reusing the session's cached list.
 */
function createLatestFailureEventIdComputed(
  chatEvents$: ChatEventSignals["chatEvents$"],
): Computed<string | null> {
  return computed((get): string | null => {
    const events = get(chatEvents$);
    for (let index = events.length - 1; index >= 0; index -= 1) {
      const event = events[index];
      if (
        event.eventType === "run.failed" ||
        event.eventType === "output.error"
      ) {
        return event.id;
      }
    }
    return null;
  });
}

function createFailureAccountsComputed(
  latestFailureEventId$: Computed<string | null>,
): Computed<Promise<readonly ModelProviderResponse[]>> {
  return computed(async (get) => {
    get(latestFailureEventId$);
    get(personalModelProviderAccountRevision$);
    const result = await accept(
      get(apiClient$)(thirdPartySubscriptionsMainContract).list(),
      [200],
    );
    return result.body.subscriptions;
  });
}

function providerRefreshFingerprint(provider: ModelProviderResponse): string {
  const fiveHour = provider.subscriptionUsage?.fiveHour;
  const weekly = provider.subscriptionUsage?.weekly;
  return JSON.stringify([
    provider.updatedAt,
    provider.needsReconnect,
    provider.subscriptionResetCredits ?? null,
    fiveHour?.usedPercent ?? null,
    fiveHour?.remainingPercent ?? null,
    fiveHour?.resetAt ?? null,
    weekly?.usedPercent ?? null,
    weekly?.remainingPercent ?? null,
    weekly?.resetAt ?? null,
  ]);
}

/**
 * The account the next run would spend: the active account of the current
 * route's subscription type. A limit on another framework says nothing about
 * that account, so it is only read when the frameworks agree.
 */
function createPersonalSubscriptionRecoveryComputed(
  classifiedAssistantError$: Computed<Promise<ClassifiedAssistantError | null>>,
  currentPersonalSubscription$: Computed<
    Promise<CurrentPersonalSubscription | null>
  >,
  failureAccounts$: Computed<Promise<readonly ModelProviderResponse[]>>,
): Computed<Promise<PersonalSubscriptionRecovery>> {
  // Deduplicate in-flight and settled targeted detail refreshes per active
  // (failure event, account) inside this thread's recovery closure so revision
  // bumps that return the same cached account snapshot never issue duplicate or
  // looping GET /subscriptions/:id calls, while real account mutations
  // (reconnects or quota resets) and transient failures remain refreshable.
  let cachedRefresh: {
    readonly key: string;
    readonly sourceFingerprint: string;
    readonly refreshedFingerprint: string | null;
    readonly value: PersonalSubscriptionRecovery;
  } | null = null;
  let inFlightRefresh: {
    readonly key: string;
    readonly token: object;
    readonly promise: Promise<PersonalSubscriptionRecovery>;
  } | null = null;

  return computed(async (get): Promise<PersonalSubscriptionRecovery> => {
    const none = { personalSubscription: null, provider: undefined } as const;
    const classified = await get(classifiedAssistantError$);
    if (classified?.kind !== "usage-limit") {
      cachedRefresh = null;
      inFlightRefresh = null;
      return none;
    }
    const subscription = await get(currentPersonalSubscription$);
    if (
      subscription === null ||
      subscription.framework !== classified.framework
    ) {
      cachedRefresh = null;
      inFlightRefresh = null;
      return none;
    }
    const accounts = await get(failureAccounts$);
    const provider = accounts.find((candidate) => {
      return (
        candidate.type === subscription.providerType &&
        candidate.isActive !== false
      );
    });
    if (!provider || provider.needsReconnect) {
      cachedRefresh = null;
      inFlightRefresh = null;
      return { personalSubscription: "disconnected", provider: undefined };
    }
    if (!needsTargetedUsageLimitRefresh(provider, classified.limitWindow)) {
      cachedRefresh = null;
      inFlightRefresh = null;
      return { personalSubscription: "connected", provider };
    }

    const refreshKey = `${classified.sourceEventId}:${provider.id}`;
    const currentFingerprint = providerRefreshFingerprint(provider);
    if (
      cachedRefresh?.key === refreshKey &&
      (cachedRefresh.sourceFingerprint === currentFingerprint ||
        (cachedRefresh.refreshedFingerprint !== null &&
          cachedRefresh.refreshedFingerprint === currentFingerprint))
    ) {
      return cachedRefresh.value;
    }
    const inFlightKey = `${refreshKey}:${currentFingerprint}`;
    if (inFlightRefresh?.key === inFlightKey) {
      return await inFlightRefresh.promise;
    }

    const client = get(apiClient$)(personalSubscriptionsContract);
    const token = {};
    const request = (async (): Promise<PersonalSubscriptionRecovery> => {
      const response = await accept(
        client.get({ params: { id: provider.id } }),
        [200, 404, 500],
        undefined,
        { showErrorToast: false },
      );
      if (response.status === 500) {
        return { personalSubscription: "connected", provider };
      }
      const refreshed: PersonalSubscriptionRecovery =
        response.status === 404 || response.body.needsReconnect
          ? { personalSubscription: "disconnected", provider: undefined }
          : { personalSubscription: "connected", provider: response.body };
      if (inFlightRefresh?.token === token) {
        cachedRefresh = {
          key: refreshKey,
          sourceFingerprint: currentFingerprint,
          refreshedFingerprint:
            response.status === 200
              ? providerRefreshFingerprint(response.body)
              : null,
          value: refreshed,
        };
      }
      return refreshed;
    })();
    inFlightRefresh = { key: inFlightKey, token, promise: request };
    const [settled] = await Promise.allSettled([request]);
    if (inFlightRefresh?.token === token) {
      inFlightRefresh = null;
    }
    if (settled.status === "rejected") {
      throw settled.reason;
    }
    return settled.value;
  });
}

/** Only usage-limit failures can resolve an account. A model limit cannot spend its reset. */
function recoveryForAccount(
  classified: ClassifiedAssistantError,
  { personalSubscription, provider }: PersonalSubscriptionRecovery,
): AssistantErrorRecovery {
  const resetsRemaining = provider?.subscriptionResetCredits ?? 0;
  const { kind } = classified;
  return {
    ...classified,
    personalSubscription,
    accountLabel: provider?.accountEmail ?? provider?.workspaceName ?? null,
    resetWindows: providerSubscriptionResets(provider, classified.limitWindow),
    actions: {
      tryAgain:
        kind !== "provider-settings" &&
        kind !== "new-chat-required" &&
        kind !== "input-too-large" &&
        kind !== "terms-acceptance-required",
      resetAndTryAgain:
        classified.framework === "codex" &&
        classified.limitWindow !== "model" &&
        provider &&
        resetsRemaining > 0
          ? { resetsRemaining, accountId: provider.id }
          : null,
    },
  };
}

function createAssistantErrorRecoveryComputed(
  candidate$: Computed<Promise<ErrorCandidate>>,
  chatEvents$: ChatEventSignals["chatEvents$"],
  selectedModel$: Computed<string | null>,
) {
  const currentPersonalSubscription$ =
    createCurrentPersonalSubscriptionComputed(selectedModel$);
  const classifiedAssistantError$ = createClassifiedAssistantErrorComputed(
    candidate$,
    currentPersonalSubscription$,
  );
  const personalSubscriptionRecovery$ =
    createPersonalSubscriptionRecoveryComputed(
      classifiedAssistantError$,
      currentPersonalSubscription$,
      createFailureAccountsComputed(
        createLatestFailureEventIdComputed(chatEvents$),
      ),
    );
  return computed(async (get): Promise<AssistantErrorRecovery | null> => {
    const classified = await get(classifiedAssistantError$);
    if (classified === null) {
      return null;
    }
    return recoveryForAccount(
      classified,
      await get(personalSubscriptionRecovery$),
    );
  });
}

export function createAssistantErrorRecoverySignals(deps: {
  readonly threadId: string;
  readonly chatEvents: ChatEventSignals;
  readonly visibleRenderedChatGroups$: Computed<Promise<ChatEventGroup[]>>;
}) {
  const threadMeta$ = threadMeta(deps.threadId);
  /**
   * The recovery reads the selection rather than the thread record it sits on.
   * Every chat-thread event replays that record into a fresh object, so taking
   * the record itself would re-run this asynchronous classification whenever
   * any thread in the workspace changes.
   */
  const selectedModel$ = computed((get): string | null => {
    return get(threadMeta$)?.selectedModel ?? null;
  });
  const candidate$ = computed(async (get) => {
    return latestAssistantErrorCandidate(
      await get(deps.visibleRenderedChatGroups$),
    );
  });
  const assistantErrorRecovery$ = createAssistantErrorRecoveryComputed(
    candidate$,
    deps.chatEvents.chatEvents$,
    selectedModel$,
  );
  /**
   * Which event the recovery will attach to follows from the transcript alone,
   * while the recovery itself may wait on the current route and its personal
   * account. Publishing the identity separately lets the one card that is waiting
   * say so, instead of every error card in the thread reacting to the same
   * pending read.
   */
  const assistantErrorRecoveryEventId$ = computed(
    async (get): Promise<string | null> => {
      return (await get(candidate$))?.id ?? null;
    },
  );
  const sendContinueMessage$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
      const meta = get(threadMeta$);
      if (!meta) {
        return false;
      }
      const userMessage = textToMessageDocument(CONTINUE_PROMPT);
      if (!userMessage) {
        throw new Error("Failed to serialize continue message");
      }
      const resolvedModel =
        meta.selectedModel === null || isAutoSelectedModel(meta.selectedModel)
          ? null
          : meta.selectedModel;
      const modelSelection = resolvedModel
        ? {
            selectedModel: resolvedModel,
            codexServiceTier:
              meta.serviceTier === "priority"
                ? ("fast" as const)
                : (meta.serviceTier ?? undefined),
          }
        : null;
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      const runOptions = runOptionsFromModelProviderSelection(modelSelection);
      await set(
        deps.chatEvents.sendEvent$,
        {
          kind: "input",
          delivery: "run",
          prompt: CONTINUE_PROMPT,
          hasTextContent: true,
          userMessage,
          // The recovery card's model picker writes the thread selection, so
          // the continue run already uses it. Sending it here is what lets the
          // optimistic event carry the run-model annotation the transcript's
          // model-change divider reads, instead of waiting for the server copy.
          selectedModel: meta.selectedModel,
          ...(runOptions ? { runOptions } : {}),
          ...(features[FeatureSwitchKey.RealAgentInPreview]
            ? { realAgentInPreview: true }
            : {}),
        },
        signal,
      );
      return true;
    },
  );
  const retryAssistantError$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
      const recovery = await get(assistantErrorRecovery$);
      signal.throwIfAborted();
      if (!recovery?.actions.tryAgain) {
        return false;
      }
      return await set(sendContinueMessage$, signal);
    },
  );
  const resetCodexSubscriptionAndRetry$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
      const recovery = await get(assistantErrorRecovery$);
      signal.throwIfAborted();
      if (!recovery?.actions.resetAndTryAgain) {
        return false;
      }
      const result = await set(
        resetPersonalCodexAccountSubscriptionUsage$,
        recovery.actions.resetAndTryAgain.accountId,
        signal,
      );
      signal.throwIfAborted();
      if (result.outcome === "noCredit") {
        return false;
      }
      return await set(sendContinueMessage$, signal);
    },
  );

  return {
    assistantErrorRecovery$,
    assistantErrorRecoveryEventId$,
    retryAssistantError$,
    resetCodexSubscriptionAndRetry$,
  };
}
