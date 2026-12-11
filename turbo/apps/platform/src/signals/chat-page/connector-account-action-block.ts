import { connectorChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import {
  connectorAccountSelectionSchema,
  connectorAccountTargetKey,
} from "@okouai/api-contracts/validators/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import type {
  ConnectorAccountConnection,
  ConnectorAccountSelection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";

import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { uuid } from "zod";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { connectorCatalogItemBySlug } from "../external/connectors.ts";
import {
  builtinConnectorAccountProjectionVersion$,
  customConnectorAccountProjectionVersion$,
  invalidateConnectorAccountProjection$,
} from "../okou-page/connector-account-projection.ts";
import type { ComposerConnectorSignals } from "../okou-page/connectors.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import { setAblyLoop$, setAblyPayloadLoop$ } from "../realtime.ts";
import {
  chatActionCallbackFromUrl,
  runChatActionCallback$,
} from "./action-callback.ts";
import type {
  ChatActionContext,
  ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { parseTrustedPlatformUrl } from "./trusted-platform-url.ts";

export interface ConnectorAccountActionDescriptor {
  readonly selection: ConnectorAccountSelection;
  readonly memberApprovalRequestId: string;
  readonly originalUrl: string;
  readonly callbackPrompt: string;
  readonly threadId: string;
}

type ConnectorAccountActionConnector =
  | {
      readonly kind: "builtin";
      readonly icon: PublicConnectorCatalogIcon | undefined;
    }
  | {
      readonly kind: "custom";
      readonly id: string;
      readonly displayName: string | null;
      readonly iconDataUrl: string | null;
    };

export type ConnectorAccountActionStatus =
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ready";
      readonly account: ConnectorAccountConnection;
      readonly allowed: boolean;
    };

export interface ConnectorAccountActionSignals {
  readonly status$: Computed<Promise<ConnectorAccountActionStatus>>;
  readonly connector$: Computed<Promise<ConnectorAccountActionConnector>>;
  readonly continued$: Computed<boolean>;
  readonly confirm$: Command<
    Promise<void>,
    [grantConfirmed: boolean, signal: AbortSignal]
  >;
  readonly subscribe$: Command<void, [AbortSignal]>;
}

type ConnectorAccountActionCardSignalsRegistry = CardSignalsRegistry<
  ConnectorAccountActionDescriptor,
  ConnectorAccountActionSignals
>;

export function connectorAccountActionResourceKey(
  descriptor: ConnectorAccountActionDescriptor,
): string {
  const path = `/connectors/accounts/${encodeURIComponent(descriptor.selection.connectionId.toLowerCase())}/member-approval`;
  const targetKey = connectorAccountTargetKey(descriptor.selection.target);
  const params = new URLSearchParams({
    target:
      descriptor.selection.target.kind === "custom"
        ? targetKey.toLowerCase()
        : targetKey,
    threadId: descriptor.threadId.toLowerCase(),
    callbackPrompt: descriptor.callbackPrompt,
    requestId: descriptor.memberApprovalRequestId,
  });
  return `${path}?${params.toString()}`;
}

function selectionFromUrl(
  url: URL,
  connectionId: string,
): ConnectorAccountSelection | null {
  const kind = url.searchParams.get("kind");
  const connectorSlug = url.searchParams.get("connectorSlug");
  const customConnectorId = url.searchParams.get("customConnectorId");
  const target =
    kind === "builtin" && connectorSlug && customConnectorId === null
      ? { kind, connectorSlug }
      : kind === "custom" && customConnectorId && connectorSlug === null
        ? { kind, customConnectorId: customConnectorId.toLowerCase() }
        : null;
  const parsed = connectorAccountSelectionSchema.safeParse({
    connectionId: connectionId.toLowerCase(),
    target,
  });
  return parsed.success ? parsed.data : null;
}

export function parseConnectorAccountActionUrl(
  value: string,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ConnectorAccountActionDescriptor> {
  const url = parseTrustedPlatformUrl(value);
  if (!url) {
    return { status: "unrelated" };
  }
  const current = url.pathname.match(
    /^\/connectors\/accounts\/([^/]+)\/(select|member-approval)$/u,
  );
  const connectionId = current?.[1];
  if (!connectionId) {
    return { status: "unrelated" };
  }
  if (current[2] !== "member-approval") {
    return { status: "invalid", originalUrl: value };
  }
  const selection = selectionFromUrl(url, connectionId);
  const callback = context ? chatActionCallbackFromUrl(url, context) : null;
  const requestId = uuid().safeParse(url.searchParams.get("requestId"));
  if (
    !context ||
    !selection ||
    !callback?.callbackPrompt ||
    !callback.threadId ||
    !requestId.success
  ) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      selection,
      memberApprovalRequestId: requestId.data.toLowerCase(),
      originalUrl: value,
      callbackPrompt: callback.callbackPrompt,
      threadId: callback.threadId,
    },
  };
}

// A block names one connector, so it reads that catalog entry rather than the
// whole catalog status.
function builtinActionConnector(
  connectorSlug: ConnectorSlug,
): Computed<Promise<ConnectorAccountActionConnector>> {
  const catalogItem$ = connectorCatalogItemBySlug(connectorSlug);
  return computed(async (get): Promise<ConnectorAccountActionConnector> => {
    return { kind: "builtin", icon: (await get(catalogItem$))?.icon };
  });
}

function customActionConnector(
  customConnectorId: string,
): Computed<Promise<ConnectorAccountActionConnector>> {
  return computed(async (get): Promise<ConnectorAccountActionConnector> => {
    const connector = (await get(customConnectors$)).find((candidate) => {
      return candidate.id === customConnectorId;
    });
    return {
      kind: "custom",
      id: customConnectorId,
      displayName: connector?.displayName ?? null,
      iconDataUrl: connector?.iconDataUrl ?? null,
    };
  });
}

function createConnectorAccountActionSubscription(
  target: ConnectorAccountSelection["target"],
  statusRevision$: State<number>,
): Command<void, [AbortSignal]> {
  const bumpStatus$ = command(({ set }) => {
    set(statusRevision$, (revision) => {
      return revision + 1;
    });
    return false;
  });
  const onConnectorChanged$ = command(({ set }, payload: unknown) => {
    if (target.kind !== "builtin") {
      return false;
    }
    const parsed = connectorChangedPayloadSchema.safeParse(payload);
    if (parsed.success && parsed.data.connectorSlug === target.connectorSlug) {
      set(bumpStatus$);
    }
    return false;
  });
  return command(({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        topic: "connectorAccountAccessChanged",
        loopCommand$: bumpStatus$,
      },
      signal,
    );
    if (target.kind === "builtin") {
      set(
        setAblyPayloadLoop$,
        {
          topic: "connector:changed",
          loopCommand$: onConnectorChanged$,
        },
        signal,
      );
    }
  });
}

function createConnectorAccountActionStatus(
  descriptor: ConnectorAccountActionDescriptor,
  statusRevision$: State<number>,
  accessRevision$: Computed<string> | undefined,
): Computed<Promise<ConnectorAccountActionStatus>> {
  const target = descriptor.selection.target;
  return computed(async (get): Promise<ConnectorAccountActionStatus> => {
    get(statusRevision$);
    if (accessRevision$) {
      get(accessRevision$);
    }
    get(
      target.kind === "builtin"
        ? builtinConnectorAccountProjectionVersion$
        : customConnectorAccountProjectionVersion$,
    );
    const client = get(apiClient$);
    const [account, access] = await Promise.all([
      accept(
        client(connectorAccountsContract).connection({
          params: { connectionId: descriptor.selection.connectionId },
          query: target,
        }),
        [200, 404],
      ),
      accept(
        client(chatConnectorAccessContract).accountPolicies({
          query: target,
        }),
        [200, 404],
      ),
    ]);
    if (account.status === 404 || access.status === 404) {
      return { kind: "unavailable" };
    }
    const policy = access.body.find(({ connectionId }) => {
      return connectionId === account.body.id;
    });
    if (!policy) {
      return { kind: "unavailable" };
    }
    return {
      kind: "ready",
      account: account.body,
      allowed: policy.enabled,
    };
  });
}

export function createConnectorAccountActionSignals(
  descriptor: ConnectorAccountActionDescriptor,
  connector?: ComposerConnectorSignals,
  answeredEventIds$?: Computed<ReadonlySet<string>>,
): ConnectorAccountActionSignals {
  const target = descriptor.selection.target;
  const { threadId, memberApprovalRequestId: requestId } = descriptor;
  const connector$ =
    target.kind === "builtin"
      ? builtinActionConnector(target.connectorSlug)
      : customActionConnector(target.customConnectorId);
  const localContinued$ = state(false);
  const continued$ = computed((get): boolean => {
    return (
      get(localContinued$) ||
      (answeredEventIds$ ? get(answeredEventIds$).has(requestId) : false)
    );
  });
  const statusRevision$ = state(0);
  const accessRevision$ = connector?.chatAccess.targetRevision(target);
  const status$ = createConnectorAccountActionStatus(
    descriptor,
    statusRevision$,
    accessRevision$,
  );

  const confirm$ = command(
    async (
      { get, set },
      grantConfirmed: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      if (get(continued$)) {
        return;
      }
      const client = get(apiClient$);
      const receipt = await accept(
        client(chatInputStatusContract).get({
          params: { threadId, eventId: requestId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      if (receipt.body.status !== "unavailable") {
        set(localContinued$, true);
        return;
      }
      set(statusRevision$, (revision) => {
        return revision + 1;
      });
      const status = await get(status$);
      signal.throwIfAborted();
      if (status.kind !== "ready" || get(continued$)) {
        return;
      }
      const { connectionId } = descriptor.selection;
      if (!status.allowed) {
        if (!grantConfirmed) {
          return;
        }
        await accept(
          client(chatConnectorAccessContract).approveAccount({
            params: { connectionId },
            body: { target },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        set(invalidateConnectorAccountProjection$, target);
      }
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt: `Before using the approved connector account, run okou connector account switch ${connectorAccountTargetKey(target)} --connection-id ${connectionId}. Then continue: ${descriptor.callbackPrompt}`,
          callbackIds: {
            clientEventId: requestId,
            chatThreadSortEventId: requestId,
          },
        },
        signal,
      );
      set(localContinued$, true);
    },
  );
  const subscribe$ = createConnectorAccountActionSubscription(
    target,
    statusRevision$,
  );
  return {
    status$,
    connector$,
    confirm$,
    continued$,
    subscribe$,
  };
}

export function createConnectorAccountActionCardSignalsRegistry(
  connector: ComposerConnectorSignals,
  answeredEventIds$?: Computed<ReadonlySet<string>>,
): ConnectorAccountActionCardSignalsRegistry {
  return createCardSignalsRegistry(
    connectorAccountActionResourceKey,
    (descriptor) => {
      return createConnectorAccountActionSignals(
        descriptor,
        connector,
        answeredEventIds$,
      );
    },
    (signals) => {
      return signals.subscribe$;
    },
  );
}
