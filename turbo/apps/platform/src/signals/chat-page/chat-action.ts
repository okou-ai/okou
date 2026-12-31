import { detach, Reason } from "../utils.ts";
import { nextDriveUpload$ } from "./drive-upload.ts";
import {
  createMailDraftCardSignalsRegistry,
  type MailDraftSignals,
} from "./mail-draft.ts";
import {
  createMailDraftBatchCardSignalsRegistry,
  type MailDraftBatchSignals,
} from "./mail-draft-batch.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { resolvePlatformOriginForTarget } from "../api-base.ts";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { command, computed, state, type Computed, type Command } from "ccstate";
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
    (view.request.actionType !== "wallet.approval" &&
      view.request.actionType !== "wallet.connect") ||
    target.port !== "" ||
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

// Only a resolved email request can attach the dedicated review UI. The
// document URL stays the action URL. Draft IDs never come from Markdown.
type Review = { draft: MailDraftSignals } | { batch: MailDraftBatchSignals };

function createMailReview(
  descriptor: ActionDescriptor,
  view$: Computed<Promise<ChatActionView | null>>,
) {
  const mail$ = state<Review | null>(null);
  const prepare$ = command(async ({ get, set }, signal: AbortSignal) => {
    const view = await get(view$);
    signal.throwIfAborted();
    if (
      !descriptor.threadId ||
      view?.status !== "pending" ||
      view.request.actionType !== "email.review"
    ) {
      return;
    }
    const args = view.request.arguments;
    const drafts = createMailDraftCardSignalsRegistry(descriptor.threadId);
    if ("batchId" in args) {
      const batches = createMailDraftBatchCardSignalsRegistry(
        descriptor.threadId,
        drafts,
      );
      const batch = set(batches.register$, args.batchId);
      set(batches.subscribe$, signal);
      set(mail$, { batch });
    } else {
      const draft = set(drafts.register$, {
        mailDraftId: args.draftId,
        originalUrl: descriptor.originalUrl,
        href: descriptor.originalUrl,
      });
      set(drafts.subscribe$, signal);
      set(mail$, { draft });
    }
  });
  return {
    // The thread registry owns a single subscription even if the same
    // action is mounted in multiple messages or in both panes.
    subscribeMail$: command(({ set }, signal: AbortSignal) => {
      detach(set(prepare$, signal), Reason.Deferred);
    }),
    mail$: computed((get) => {
      return get(mail$);
    }),
  };
}

function createApprovalIcon(view$: Computed<Promise<ChatActionView | null>>) {
  return computed(async (get) => {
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
}
function guardDecision(
  send$: Command<Promise<void>, [ChatActionDecision, object, AbortSignal]>,
) {
  // Exclude competing choices across separate occurrences of this action.
  const saving$ = state(false);
  const submit$ = command(
    async (
      { get, set },
      decision: ChatActionDecision,
      surface: object,
      signal: AbortSignal,
    ) => {
      if (get(saving$)) {
        return;
      }
      set(saving$, true);
      await set(send$, decision, surface, signal).finally(() => {
        set(saving$, false);
      });
    },
  );
  return {
    submit$,
    saving$: computed((get) => {
      return get(saving$);
    }),
  };
}
function watchReturn(reload$: ReturnType<typeof state<number>>) {
  return command(({ set }, signal: AbortSignal) => {
    window.addEventListener(
      "focus",
      () => {
        set(reload$, (n) => {
          return n + 1;
        });
      },
      { once: true, signal },
    );
  });
}
function createActionState(descriptor: ActionDescriptor) {
  const { actionId } = descriptor;
  const params = { actionId };
  const saved$ = state<ChatActionView | null | undefined>(undefined);
  const selected$ = state<ComputerAccessDuration | undefined>(undefined);
  const details$ = state<object | null>(null);
  const changed$ = state(false);
  const reload$ = state(0);
  const view$ = computed(async (get) => {
    const saved = get(saved$);
    if (saved !== undefined) {
      return saved;
    }
    get(reload$);
    const response = await accept(
      get(apiClient$)(chatActionsContract).get({
        params,
        query: { details: "grouped" },
      }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    return response.status === 200
      ? validateAction(descriptor, response.body)
      : null;
  });
  return { view$, saved$, selected$, details$, changed$, reload$, params };
}

function createDriveSubmission(
  descriptor: ActionDescriptor,
  { saved$, details$, changed$, reload$ }: ReturnType<typeof createActionState>,
) {
  // Only an explicit member click starts or continues a batch. Loading an
  // action URL must never schedule another upload.
  return command(
    async ({ get, set }, initial: ChatActionView, signal: AbortSignal) => {
      set(details$, null);
      set(changed$, false);
      let current = initial;
      let grant = current.dialog.driveUpload?.memberConnectionId;
      while (current.status === "pending" || current.status === "approved") {
        const body = await set(nextDriveUpload$, current, grant, signal);
        signal.throwIfAborted();
        if (!body) {
          return;
        }
        grant = body.authorizedConnectionId ?? grant;
        const response = await accept(
          get(apiClient$)(chatActionsContract).decide({
            params: { actionId: descriptor.actionId },
            body,
            fetchOptions: { signal },
          }),
          [200, 404, 409],
          signal,
          { showErrorToast: false },
        );
        signal.throwIfAborted();
        if (response.status !== 200) {
          set(saved$, undefined);
          set(reload$, (n) => {
            return n + 1;
          });
          set(changed$, true);
          return;
        }
        current = validateAction(descriptor, response.body);
        set(saved$, current);
        const status = current.driveProgress?.files[body.fileId];
        if (
          body.answer?.choice === "DENY_ONCE" ||
          (status !== "uploaded" && status !== "review")
        ) {
          return;
        }
      }
    },
  );
}

export function createChatActionSignals(descriptor: ActionDescriptor) {
  const action = createActionState(descriptor);
  const { view$, saved$, selected$, details$, changed$, reload$, params } =
    action;
  const upload$ = createDriveSubmission(descriptor, action);
  const submit$ = command(
    async (
      { get, set },
      decision: ChatActionDecision,
      surface: object,
      signal: AbortSignal,
    ) => {
      const view = await get(view$);
      signal.throwIfAborted();
      if (
        view?.request.actionType === "drive.upload" &&
        decision.choice === "approve"
      ) {
        return set(upload$, view, signal);
      }
      if (view?.status !== "pending") {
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
        [200, 202, 404, 409],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (response.status === 202) {
        openHandoff(view, decision, response.body.url);
        return;
      }
      if (response.status === 404) {
        set(saved$, null);
        set(details$, null);
        return;
      }
      if (response.status === 409) {
        set(saved$, undefined);
        set(changed$, true);
        set(selected$, undefined);
        set(reload$, (n) => {
          return n + 1;
        });
        set(details$, surface);
        return;
      }
      set(saved$, validateAction(descriptor, response.body));
      set(changed$, false);
      set(details$, null);
    },
  );
  return {
    ...descriptor,
    view$,
    ...createMailReview(descriptor, view$),
    icon$: createApprovalIcon(view$),
    // A return to chat only triggers another authenticated read.
    watchReturn$: watchReturn(reload$),
    ...guardDecision(submit$),
    details$: computed((get) => {
      return get(details$);
    }),
    selected$: computed((get) => {
      return get(selected$);
    }),
    changed$: computed((get) => {
      return get(changed$);
    }),
    setDetails$: command(({ get, set }, surface: object, open: boolean) => {
      if (open || get(details$) === surface) {
        set(details$, open ? surface : null);
      }
    }),
    selectDuration$: command(({ set }, duration: ComputerAccessDuration) => {
      set(selected$, duration);
    }),
  };
}
export type ChatActionSignals = ReturnType<typeof createChatActionSignals>;
export function createChatActionRegistry() {
  return createCardSignalsRegistry(
    (d: ActionDescriptor) => {
      return d.actionId;
    },
    createChatActionSignals,
    (signals) => {
      return signals.subscribeMail$;
    },
  );
}
