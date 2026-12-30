import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { resolvePlatformOriginForTarget } from "../api-base.ts";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { command, computed, state } from "ccstate";
import { isChatActionLocation } from "../integration-continuation.ts";
import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";
import {
  chatActionViewSchema,
  type ChatActionView,
  type ChatActionDecision,
} from "@okouai/api-contracts/validators/chat-actions";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import { reverify$ } from "../reverification.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ActionDescriptor {
  readonly actionId: string;
  readonly originalUrl: string;
  readonly threadId?: string;
}

export function actionDescriptor(
  { url, value }: TrustedPlatformLink,
  threadId?: string,
): ActionDescriptor | null {
  const id = url.pathname.slice("/actions/".length);
  if (
    !isChatActionLocation(url) ||
    (value !== url.pathname && value !== url.origin + url.pathname)
  ) {
    return null;
  }
  if (
    value !== url.pathname &&
    url.origin !== location.origin &&
    url.origin !== resolvePlatformOriginForTarget("app")
  ) {
    return null;
  }
  return { actionId: id, originalUrl: value, threadId };
}

function validateAction(
  { actionId, threadId }: ActionDescriptor,
  value: unknown,
) {
  const view = chatActionViewSchema.parse(value);
  if (
    view.actionId !== actionId ||
    (threadId && view.threadId && view.threadId !== threadId)
  ) {
    throw new Error("Mismatched approval");
  }
  return view;
}

function openHandoff(
  view: ChatActionView,
  decision: ChatActionDecision,
  url: string,
) {
  const target = new URL(url);
  if (
    decision.choice === "open" &&
    view.request.actionType === "channel.connect" &&
    target.href ===
      new URL(
        INTEGRATION_SETTINGS_PATHS[view.request.arguments.channel],
        location.origin,
      ).href
  ) {
    location.assign(target.href);
    return;
  }
  if (
    decision.choice !== "open" ||
    target.protocol !== "https:" ||
    target.username ||
    target.password ||
    !(
      target.hostname === "link.com" ||
      target.hostname.endsWith(".link.com") ||
      target.hostname === "hooks.stripe.com"
    )
  ) {
    throw new Error("Invalid wallet destination");
  }
  location.assign(target.href);
}

export function createChatActionSignals(descriptor: ActionDescriptor) {
  const { actionId } = descriptor;
  const params = { actionId };
  const saved$ = state<ChatActionView | null>(null);
  const selected$ = state<ComputerAccessDuration | undefined>(undefined);
  const details$ = state(false);
  const changed$ = state(false);
  const reload$ = state(0);
  const view$ = computed(async (get) => {
    const saved = get(saved$);
    if (saved) {
      return saved;
    }
    get(reload$);
    const response = await accept(
      get(apiClient$)(chatActionsContract).get({ params }),
      [200, 404],
    );
    return response.status === 200
      ? validateAction(descriptor, response.body)
      : null;
  });
  const icon$ = computed(async (get) => {
    const view = await get(view$);
    const target = view?.dialog.connectorTarget;
    if (view?.request.actionType !== "connector.authorize" || !target) {
      return null;
    }
    if (target.kind === "builtin") {
      return target.connectorSlug;
    }
    return (await get(customConnectors$)).find((item) => {
      return item.id === target.customConnectorId;
    });
  });
  const submit$ = command(
    async ({ get, set }, decision: ChatActionDecision, signal: AbortSignal) => {
      const view = await get(view$);
      signal.throwIfAborted();
      if (!view) {
        return;
      }
      if (
        decision.choice === "approve" &&
        ["remote.access", "connector.account", "connector.permission"].includes(
          view.request.actionType,
        )
      ) {
        const verified = await set(reverify$, signal);
        signal.throwIfAborted();
        if (!verified) {
          return;
        }
      }
      const body =
        decision.choice === "approve" &&
        view.request.actionType === "remote.access"
          ? {
              ...decision,
              reviewedPolicy: view.dialog.actions
                .find((item) => {
                  return item.id === "approve";
                })
                ?.durations.join(","),
            }
          : decision;
      const response = await accept(
        get(apiClient$)(chatActionsContract).decide({
          params,
          body,
          fetchOptions: { signal },
        }),
        [200, 202, 409],
      );
      signal.throwIfAborted();
      if (response.status === 202) {
        openHandoff(view, decision, response.body.url);
        return;
      }
      if (response.status === 409) {
        set(saved$, null);
        set(changed$, true);
        set(selected$, undefined);
        set(reload$, (n) => {
          return n + 1;
        });
        set(details$, true);
        return;
      }
      set(saved$, validateAction(descriptor, response.body));
      set(changed$, false);
      set(details$, false);
    },
  );
  return {
    ...descriptor,
    view$,
    icon$,
    // A return to chat only triggers another authenticated read.
    watchReturn$: command(({ set }, signal: AbortSignal) => {
      window.addEventListener(
        "focus",
        () => {
          set(reload$, (n) => {
            return n + 1;
          });
        },
        { once: true, signal },
      );
    }),
    submit$,
    details$: computed((get) => {
      return get(details$);
    }),
    selected$: computed((get) => {
      return get(selected$);
    }),
    changed$: computed((get) => {
      return get(changed$);
    }),
    setDetails$: command(({ set }, open: boolean) => {
      set(details$, open);
    }),
    selectDuration$: command(({ set }, duration: ComputerAccessDuration) => {
      set(selected$, duration);
    }),
  };
}
export type ChatActionSignals = ReturnType<typeof createChatActionSignals>;
export function createChatActionRegistry() {
  return createCardSignalsRegistry((d: ActionDescriptor) => {
    return d.actionId;
  }, createChatActionSignals);
}
