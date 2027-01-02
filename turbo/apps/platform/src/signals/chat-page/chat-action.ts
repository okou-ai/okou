import type { WorkspaceOAuth } from "@okouai/api-contracts/validators/workspace-operation";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import {
  connectBuiltinConnectorOAuthAuthCode$,
  getOnlyAvailableCatalogBrowserAuthMethodDetail,
} from "../okou-page/settings/connectors.ts";
import { detach, Reason } from "../utils.ts";
import { chatActionChangedEvent } from "@okouai/api-contracts/validators/realtime";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { prepareDriveReview$ } from "./drive-upload.ts";
import { openIsolatedWindow } from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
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
import {
  command,
  computed,
  state,
  type Computed,
  type Command,
  type State,
} from "ccstate";
import { isChatActionLocation } from "../integration-continuation.ts";
import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";
import {
  chatActionViewSchema,
  type ChatActionView,
  type ChatActionDecision,
} from "@okouai/api-contracts/validators/chat-actions";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import { readFirewallPermissionMetadata } from "../firewall-permission-metadata.ts";
import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import { reverify$ } from "../reverification.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ActionDescriptor {
  readonly actionId: string;
  readonly originalUrl: string;
  readonly threadId?: string;
  readonly onSettled?: (actionId: string) => void;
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

function handoffUrl(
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
    return target.href;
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
  return target.href;
}

// Only a resolved email request can attach the dedicated review UI. The
// document URL stays the action URL. Draft IDs never come from Markdown.
type Review = { draft: MailDraftSignals } | { batch: MailDraftBatchSignals };

function createActionSubscriptions(
  descriptor: ActionDescriptor,
  { view$, subscribeDrive$ }: ReturnType<typeof createActionResource>,
) {
  const mail$ = state<Review | null>(null);
  const prepare$ = command(async ({ get, set }, signal: AbortSignal) => {
    const view = await get(view$);
    signal.throwIfAborted();
    if (view?.status === "pending" && view.dialog.driveUpload) {
      set(subscribeDrive$, signal);
      return;
    }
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
      });
      set(drafts.subscribe$, signal);
      set(mail$, { draft });
    }
  });
  return {
    // The thread registry owns a single subscription even if the same
    // action is mounted in multiple messages or in both panes.
    subscribe$: command(({ set }, signal: AbortSignal) => {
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

// Only the details dialog subscribes. The request identifies the services;
// Agent-authored group titles never select a catalog endpoint.
function approvalPermissions(view$: Computed<Promise<ChatActionView | null>>) {
  return computed(async (get) => {
    const view = await get(view$);
    if (view?.request.actionType !== "connector.permission") {
      return null;
    }
    const { items } = view.request.arguments;
    const slugs = new Set(
      items.map((item) => {
        return item.connectorSlug;
      }),
    );
    const client = get(apiClient$);
    const catalogs = await Promise.allSettled(
      [...slugs].map((slug) => {
        return readFirewallPermissionMetadata(client, slug);
      }),
    );
    const catalog = new Map(
      catalogs.flatMap((result) => {
        // A missing catalog leaves that service's verified labels in place.
        return result.status === "fulfilled" && result.value
          ? [[result.value.connectorSlug, result.value] as const]
          : [];
      }),
    );
    const single =
      items.length === 1 &&
      !view.dialog.groups?.some((group) => {
        return group.icon === "connector";
      })
        ? items[0]
        : undefined;
    const service = single && catalog.get(single.connectorSlug);
    const description = service?.permissions.find((entry) => {
      return entry.name === single?.permission;
    })?.description;
    return {
      catalog,
      summary:
        service && description ? { label: service.label, description } : null,
    };
  });
}

function createDecisionSignals(
  decide$: Command<
    Promise<string | undefined>,
    [ChatActionDecision, object, AbortSignal]
  >,
  watchReturn$: ReturnType<typeof watchReturn>,
  details$: ReturnType<typeof state<object | null>>,
) {
  // Exclude competing choices across separate occurrences of this action.
  const saving$ = state(false);
  const operation$ = state<Promise<void> | null>(null);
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
      // Reserve the tab during the click. Only the decision response can
      // supply a destination, and it may arrive after user activation expires.
      signal.throwIfAborted();
      const popup = decision.choice === "open" ? openIsolatedWindow() : null;
      if (popup && popup.kind !== "opened") {
        toast.warning(
          i18n.t(($) => {
            return $.connectors.authorizationWindow.blocked;
          }),
        );
        return;
      }
      set(saving$, true);
      let pendingWindow = popup?.window;
      const submit = async () => {
        const url = await set(decide$, decision, surface, signal);
        signal.throwIfAborted();
        if (!url || !pendingWindow || pendingWindow.closed) {
          return;
        }
        pendingWindow.location.href = url;
        pendingWindow = undefined;
        set(details$, null);
        set(watchReturn$, signal);
      };
      const result = submit();
      set(operation$, result);
      await result.finally(() => {
        set(saving$, false);
        pendingWindow?.close();
      });
    },
  );
  return {
    submit$,
    watchReturn$,
    operation$: computed((get) => {
      return get(operation$);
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
// An OAuth callback can authorize this single reviewed operation only on
// the same account. The API independently checks the returned connection.
const authorizeWorkspace$ = command(
  async ({ get, set }, access: WorkspaceOAuth, signal: AbortSignal) => {
    const { connectorSlug, connectionId, intent } = access;
    if (intent === "ready") {
      return connectionId;
    }
    if (intent === "reconnect" && !connectionId) {
      return;
    }
    const response = await accept(
      get(apiClient$)(connectorCatalogContract).get({
        params: { connectorSlug },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const connector = response.body.connector;
    const method = getOnlyAvailableCatalogBrowserAuthMethodDetail(connector);
    if (!method || connector.slug !== connectorSlug) {
      throw new Error("Google connection unavailable");
    }
    const result = await set(
      connectBuiltinConnectorOAuthAuthCode$,
      {
        connectorSlug,
        method,
        options: {
          account: connectionId
            ? { intent: "reconnect", connectionId }
            : { intent: "add" },
          recoveryConnector: connector,
          connectorLabel: connector.label,
          connectorIcon: connector.icon,
        },
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result) {
      return;
    }
    result.attemptSignal.throwIfAborted();
    if (connectionId && result.connectionId !== connectionId) {
      throw new Error("Different Google account");
    }
    return result.connectionId;
  },
);

type ApprovalView = ChatActionView & { workspace?: WorkspaceOAuth };

const prepareDecision$ = command(
  async (
    { set },
    view: ApprovalView,
    decision: ChatActionDecision,
    signal: AbortSignal,
  ): Promise<ChatActionDecision | undefined> => {
    if (decision.choice === "respond" && view.dialog.driveUpload) {
      return set(prepareDriveReview$, view, decision, signal);
    }
    if (decision.choice !== "approve") {
      return decision;
    }
    if (view.workspace) {
      const authorizedConnectionId = await set(
        authorizeWorkspace$,
        view.workspace,
        signal,
      );
      return authorizedConnectionId
        ? { choice: "workspace", authorizedConnectionId }
        : undefined;
    }
    if (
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
    if (view.request.actionType !== "remote.access") {
      return decision;
    }
    const approve = view.dialog.actions.find((item) => {
      return item.id === "approve";
    });
    return { ...decision, reviewedPolicy: approve?.durations.join(",") };
  },
);

function approvalView(
  descriptor: ActionDescriptor,
  saved$: State<ChatActionView | null | undefined>,
  reload$: State<number>,
) {
  const params = { actionId: descriptor.actionId };
  return computed(async (get): Promise<ApprovalView | null> => {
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
    if (response.status !== 200) {
      return null;
    }
    const view = validateAction(descriptor, response.body);
    const target = view.dialog.connectorTarget;
    if (
      view.status !== "pending" ||
      view.request.actionType !== "mcp.elicitation" ||
      !("confirmation" in view.request.arguments.payload) ||
      target?.kind !== "builtin"
    ) {
      return view;
    }
    // Installed clients display the member confirmation and open its original
    // URL. Only the signed-in Web surface loads the connection to approve.
    const access = await accept(
      get(apiClient$)(chatActionsContract).workspaceAccess({ params }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    return access.status === 200 &&
      access.body.connectorSlug === target.connectorSlug
      ? { ...view, workspace: access.body }
      : null;
  });
}

function createActionResource(descriptor: ActionDescriptor) {
  const { actionId } = descriptor;
  const params = { actionId };
  const saved$ = state<ChatActionView | null | undefined>(undefined);
  const reload$ = state(0);
  const view$ = approvalView(descriptor, saved$, reload$);
  const invalidate$ = command(({ set }) => {
    set(saved$, undefined);
    set(reload$, (n) => {
      return n + 1;
    });
  });
  const subscribeDrive$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "member",
        topic: chatActionChangedEvent(actionId),
        invalidations: [invalidate$],
      },
      signal,
    );
  });
  const decide$ = command(
    (
      { get, set },
      view: ChatActionView,
      body: ChatActionDecision,
      signal: AbortSignal,
    ) => {
      const submit = async () => {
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
        if (response.status === 200) {
          // A fast Drive worker can publish the next receipt before the POST returns.
          // Let the pending read refresh instead of caching an older checkpoint.
          if (!view.dialog.driveUpload || response.body.status !== "pending") {
            const next = validateAction(descriptor, response.body);
            set(saved$, next);
            if (next.status !== "pending") {
              descriptor.onSettled?.(descriptor.actionId);
            }
          }
        } else if (response.status === 404) {
          set(saved$, null);
          descriptor.onSettled?.(descriptor.actionId);
        }
        return response;
      };
      // Always invalidate the pending read. A confirmed response is already
      // cached. Otherwise the next view comes from GET, including after a lost reply.
      return submit().finally(() => {
        if (!signal.aborted) {
          set(reload$, (version) => {
            return version + 1;
          });
        }
      });
    },
  );
  return {
    view$,
    decide$,
    invalidate$,
    subscribeDrive$,
    watchReturn$: watchReturn(reload$),
  };
}

export function createChatActionSignals(descriptor: ActionDescriptor) {
  const action = createActionResource(descriptor);
  const { view$ } = action;
  const selected$ = state<ComputerAccessDuration | undefined>(undefined);
  const details$ = state<object | null>(null);
  const changed$ = state(false);
  const decide$ = command(
    async (
      { get, set },
      decision: ChatActionDecision,
      surface: object,
      signal: AbortSignal,
    ) => {
      const view = await get(view$);
      signal.throwIfAborted();
      if (view?.status !== "pending") {
        return;
      }
      if (decision.choice === "respond" && view.dialog.driveProgress?.review) {
        set(details$, null);
      }
      const body = await set(prepareDecision$, view, decision, signal);
      signal.throwIfAborted();
      if (
        !body ||
        (body.choice === "workspace" &&
          (get(details$) !== surface || (await get(view$)) !== view))
      ) {
        return;
      }
      const response = await set(action.decide$, view, body, signal);
      signal.throwIfAborted();
      if (response.status === 202) {
        return handoffUrl(view, decision, response.body.url);
      }
      if (response.status === 409) {
        set(selected$, undefined);
        const current = await get(view$);
        signal.throwIfAborted();
        const pending = current?.status === "pending";
        set(changed$, pending);
        set(details$, pending && !view.dialog.driveUpload ? surface : null);
        return;
      }
      set(changed$, false);
      set(details$, null);
      return undefined;
    },
  );
  return {
    ...descriptor,
    view$,
    ...createActionSubscriptions(descriptor, action),
    subscribeDrive$: action.subscribeDrive$,
    icon$: createApprovalIcon(view$),
    permissions$: approvalPermissions(view$),
    ...createDecisionSignals(decide$, action.watchReturn$, details$),
    reload$: action.invalidate$,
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
      return signals.subscribe$;
    },
  );
}
