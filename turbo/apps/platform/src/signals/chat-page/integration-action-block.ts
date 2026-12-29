import { timeout } from "signal-timers";
import { command, computed, state, type Computed } from "ccstate";
import {
  INTEGRATION_CHANNELS,
  INTEGRATION_SETTINGS_PATHS,
  type IntegrationChannel,
} from "@okouai/core/integration-routes";
import { INTEGRATION_SWITCHES } from "@okouai/core/integration-switches";
import type { AgentPhoneLinkCodeResponse } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { now } from "../../lib/time.ts";
import { resolvePlatformOriginForTarget } from "../api-base.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import {
  agentPhoneLinkStatus$,
  createAgentPhoneLinkCode$,
} from "../okou-page/agentphone.ts";
import { resetSignal } from "../utils.ts";
import { setAblyLoop$ } from "../realtime.ts";
import {
  chatActionCallbackFromUrl,
  withCardReceipt,
  type CardInputReceipts,
  type ChatActionCallbackIds,
} from "./action-callback.ts";
import { cardCallbackIds } from "./card-callback-ids.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type {
  ChatActionContext,
  ChatActionParseResult,
} from "./chat-action-context.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import { createConnectorContinuation } from "./connector-action-block.ts";
import {
  integrationTopics,
  refreshIntegrationStatus$,
} from "./integration-status.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface IntegrationActionDescriptor {
  readonly originalUrl: string;
  readonly eventId: string;
  readonly channel: IntegrationChannel;
  readonly threadId: string;
  readonly callbackPrompt: string;
  readonly callbackIds: ChatActionCallbackIds;
}

export function parseIntegrationAction(
  { value, url }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<IntegrationActionDescriptor> {
  const channel = INTEGRATION_CHANNELS.find((key) => {
    return INTEGRATION_SETTINGS_PATHS[key] === url.pathname;
  });
  if (
    !channel ||
    context?.streaming ||
    !url.searchParams.has("callbackPrompt")
  ) {
    return { status: "unrelated" };
  }
  const callback = context && chatActionCallbackFromUrl(url, context);
  const ids = cardCallbackIds(context, value, "connector");
  if (
    (url.origin !== window.location.origin &&
      url.origin !== resolvePlatformOriginForTarget("app")) ||
    !context?.eventId ||
    !ids ||
    !callback?.threadId ||
    !callback.callbackPrompt ||
    [...callback.callbackPrompt].length > 200 ||
    url.searchParams.size !== 2 ||
    url.username ||
    url.password ||
    url.hash
  ) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      channel,
      originalUrl: value,
      eventId: context.eventId,
      threadId: callback.threadId,
      callbackPrompt: callback.callbackPrompt,
      callbackIds: ids,
    },
  };
}

export type IntegrationPhoneCode = {
  readonly phoneNumber: string;
  readonly code: AgentPhoneLinkCodeResponse;
};

export type IntegrationActionStatus =
  | "connect"
  | "connected"
  | "complete"
  | "unavailable"
  | "expired"
  | IntegrationPhoneCode;

function createPhoneSetup(active$: Computed<boolean>) {
  const current$ = state<{
    code: AgentPhoneLinkCodeResponse;
    owner: AbortSignal;
  } | null>(null);
  const expired$ = state(false);
  const resetExpiry$ = resetSignal();
  const prepare$ = command(
    async (
      { get, set },
      renew: boolean,
      signal: AbortSignal,
    ): Promise<IntegrationActionStatus> => {
      const owner = get(authenticatedSessionKey$);
      const status = await get(agentPhoneLinkStatus$);
      signal.throwIfAborted();
      if (!status.configured || !status.agentPhoneNumber || !get(active$)) {
        return "unavailable";
      }
      const cached = get(current$);
      const code =
        cached && !renew
          ? cached.code
          : await set(createAgentPhoneLinkCode$, signal);
      signal.throwIfAborted();
      if (!get(active$) || get(authenticatedSessionKey$) !== owner) {
        return "unavailable";
      }
      const lifetime = Date.parse(code.expiresAt) - now();
      if (lifetime <= 0) {
        return "expired";
      }
      if (cached?.code === code && !cached.owner.aborted) {
        return { code, phoneNumber: status.agentPhoneNumber };
      }
      const expiry = set(resetExpiry$, signal);
      set(current$, { code, owner: expiry });
      set(expired$, false);
      timeout(
        () => {
          set(expired$, true);
        },
        lifetime,
        { signal: expiry },
      );
      return { code, phoneNumber: status.agentPhoneNumber };
    },
  );
  return {
    prepare$,
    finish$: command(({ get, set }, linkAttemptId: string | undefined) => {
      set(resetExpiry$);
      return (
        !!linkAttemptId && linkAttemptId === get(current$)?.code.linkAttemptId
      );
    }),
    expired$: computed((get) => {
      return get(expired$);
    }),
  };
}

function integrationTurn(
  descriptor: IntegrationActionDescriptor,
  receipts$: CardInputReceipts,
  latest$: Computed<ChatEvent | undefined>,
) {
  return computed((get) => {
    const event = get(latest$);
    return (
      event?.eventType === "output.message" &&
      event.seqId !== undefined &&
      event.id === descriptor.eventId &&
      !get(receipts$).has(descriptor.callbackIds.clientEventId)
    );
  });
}

function createIntegrationSignals(
  descriptor: IntegrationActionDescriptor,
  receipts$: CardInputReceipts,
  latest$: Computed<ChatEvent | undefined>,
) {
  const { channel } = descriptor;
  const callback = withCardReceipt(descriptor, receipts$);
  const request$ = state<Promise<IntegrationActionStatus> | null>(null);
  const waiting$ = state(false);
  const currentTurn$ = integrationTurn(descriptor, receipts$, latest$);
  const { finishConnection$, continued$ } = createConnectorContinuation(
    callback,
    currentTurn$,
  );
  const active$ = computed((get) => {
    return get(currentTurn$) && !get(continued$);
  });
  const resetListeners$ = resetSignal();
  const phone = createPhoneSetup(active$);
  const enabled$ = computed(async (get) => {
    const key = INTEGRATION_SWITCHES[channel];
    return !key || (await get(featureSwitches$))[key];
  });

  const check$ = command(
    async (
      { get, set },
      reason: "initial" | "change" | "retry" | "continue",
      signal: AbortSignal,
    ): Promise<IntegrationActionStatus> => {
      const owner = get(authenticatedSessionKey$);
      if (!owner || !get(active$) || !(await get(enabled$))) {
        return "unavailable";
      }
      signal.throwIfAborted();
      const { linked, linkAttemptId } = await set(
        refreshIntegrationStatus$,
        channel,
        signal,
      );
      signal.throwIfAborted();
      if (
        !get(active$) ||
        get(authenticatedSessionKey$) !== owner ||
        !(await get(enabled$))
      ) {
        return "unavailable";
      }
      if (linked) {
        const matches =
          channel !== "agentphone" || set(phone.finish$, linkAttemptId);
        if (reason !== "continue" && (!get(waiting$) || !matches)) {
          set(waiting$, false);
          return "connected";
        }
        // Claim the transition before awaiting the receipt. Duplicate signals,
        // focus events and reopening an already connected card cannot replay it.
        set(waiting$, false);
        await set(finishConnection$, signal);
        if (get(continued$)) {
          set(resetListeners$);
        }
        return get(continued$) ? "complete" : "unavailable";
      }
      if (channel !== "agentphone") {
        return "connect";
      }
      const result = await set(phone.prepare$, reason === "retry", signal);
      signal.throwIfAborted();
      set(waiting$, typeof result === "object");
      return result;
    },
  );

  const refresh$ = command(({ get, set }, signal: AbortSignal) => {
    if (get(waiting$) && get(active$) && !get(phone.expired$)) {
      set(request$, set(check$, "change", signal));
    }
    return !get(active$);
  });
  const subscribe$ = command(({ set }, panel: AbortSignal) => {
    const signal = set(resetListeners$, panel);
    set(request$, set(check$, "initial", panel));
    for (const subscription of integrationTopics(channel)) {
      set(setAblyLoop$, { ...subscription, loopCommand$: refresh$ }, signal);
    }
    // Returning from the provider can also close a gap in realtime delivery.
    window.addEventListener(
      "focus",
      () => {
        set(refresh$, signal);
      },
      { signal },
    );
  });

  return {
    descriptor: callback,
    active$,
    resetListeners$,
    status$: computed(async (get) => {
      if (
        get(continued$) ||
        get(receipts$).get(descriptor.callbackIds.clientEventId) === "sent"
      ) {
        return "complete" as const;
      }
      if (!get(active$) || !(await get(enabled$))) {
        return "unavailable" as const;
      }
      const status = await get(request$);
      return status && typeof status === "object" && get(phone.expired$)
        ? ("expired" as const)
        : status;
    }),
    open$: command(({ set }) => {
      set(waiting$, true);
    }),
    retry$: command(({ set }, signal: AbortSignal) => {
      set(request$, set(check$, "retry", signal));
    }),
    continue$: command(({ set }, signal: AbortSignal) => {
      set(request$, set(check$, "continue", signal));
    }),
    subscribe$,
  };
}

export type IntegrationActionSignals = ReturnType<
  typeof createIntegrationSignals
>;

export function createIntegrationCardRegistry(
  receipts$: CardInputReceipts,
  events$: Computed<readonly ChatEvent[]>,
) {
  // Replaying history or a streaming URL must never rotate a phone code or
  // send a follow-up for an older turn.
  const latest$ = computed((get) => {
    const events = get(events$);
    for (let i = events.length - 1; i >= 0; i--) {
      const event = events[i];
      if (
        event &&
        (event.eventType === "output.message" ||
          event.eventType === "input.prompt" ||
          event.eventType === "input.automation")
      ) {
        return event;
      }
    }
    return undefined;
  });
  const cards = createCardSignalsRegistry(
    (descriptor: IntegrationActionDescriptor) => {
      return descriptor.callbackIds.clientEventId;
    },
    (descriptor) => {
      return createIntegrationSignals(descriptor, receipts$, latest$);
    },
  );
  // A transcript retains earlier cards. Only the current turn needs
  // the provider and focus listeners, even when the panel stays mounted.
  const listening$ = state<readonly IntegrationActionSignals[] | null>(null);
  const subscribe$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const subscribed = get(listening$);
    const previous = subscribed ?? [];
    const current = get(cards.values$).filter((card) => {
      return get(card.active$);
    });
    for (const card of previous) {
      if (!current.includes(card)) {
        set(card.resetListeners$);
      }
    }
    for (const card of current) {
      if (!previous.includes(card)) {
        set(card.subscribe$, signal);
      }
    }
    if (!subscribed) {
      signal.addEventListener(
        "abort",
        () => {
          set(listening$, null);
        },
        { once: true },
      );
    }
    set(listening$, current);
  });
  return { ...cards, subscribe$ };
}
