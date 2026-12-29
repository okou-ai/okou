import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import { reverify$ } from "../reverification.ts";
import type { ThreadConnectorSignals } from "./thread-connector-signals.ts";
import {
  connectorAccountSelectionSchema,
  connectorAccountTargetKey,
} from "@okouai/api-contracts/validators/connector-accounts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type {
  ConnectorAccountConnection,
  ConnectorAccountSelection,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { uuid } from "zod";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { customConnectors$ } from "../okou-page/settings/custom-connectors.ts";
import {
  type CardInputReceipts,
  type CardReceipt,
  createCardReceipt,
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
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ConnectorAccountActionDescriptor {
  readonly selection: ConnectorAccountSelection;
  readonly memberApprovalRequestId: string;
  readonly originalUrl: string;
  readonly callbackPrompt: string;
  readonly threadId: string;
}

export type ConnectorAccountActionConnector =
  | {
      readonly kind: "builtin";
      readonly definition: PlatformConnectorCatalogStatusItem | null;
    }
  | {
      readonly kind: "custom";
      readonly id: string;
      readonly definition: CustomConnectorResponse | undefined;
    };

export type ConnectorAccountActionStatus =
  | { readonly kind: "unavailable" }
  | {
      readonly kind: "ready";
      readonly account: ConnectorAccountConnection;
      readonly allowed: boolean;
    };

export interface ConnectorAccountActionSignals {
  readonly duration$: Computed<UserPermissionGrantExpiresIn>;
  readonly setDuration$: Command<void, [UserPermissionGrantExpiresIn]>;
  readonly status$: Computed<Promise<ConnectorAccountActionStatus>>;
  readonly connector$: Computed<Promise<ConnectorAccountActionConnector>>;
  readonly followup$: Computed<CardReceipt | null>;
  readonly confirm$: Command<
    Promise<void>,
    [
      grantConfirmed: boolean,
      duration: UserPermissionGrantExpiresIn,
      signal: AbortSignal,
    ]
  >;
}

type ConnectorAccountActionCardSignalsRegistry = CardSignalsRegistry<
  ConnectorAccountActionDescriptor,
  ConnectorAccountActionSignals
>;

function connectorAccountActionResourceKey(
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
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ConnectorAccountActionDescriptor> {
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
      definition: connector,
    };
  });
}

export function createConnectorAccountActionSignals(
  descriptor: ConnectorAccountActionDescriptor,
  shared: ThreadConnectorSignals,
  receipts$?: CardInputReceipts,
): ConnectorAccountActionSignals {
  const { target, connectionId } = descriptor.selection;
  const { threadId, memberApprovalRequestId: requestId } = descriptor;
  const { definition$, connection } = shared.target(target);
  const { connection$, allowed$ } = connection(connectionId);
  const connector$ =
    target.kind === "custom"
      ? customActionConnector(target.customConnectorId)
      : computed(async (get): Promise<ConnectorAccountActionConnector> => {
          return {
            kind: "builtin",
            definition: definition$ ? await get(definition$) : null,
          };
        });
  const receipt = createCardReceipt(threadId, requestId, receipts$);
  const duration$ = state<UserPermissionGrantExpiresIn>("1h");
  const localContinued$ = state(false);
  const followup$ = computed((get) => {
    return get(receipt.status$) ?? (get(localContinued$) ? "sent" : null);
  });
  const status$ = computed(
    async (get): Promise<ConnectorAccountActionStatus> => {
      const [account, allowed] = await Promise.all([
        get(connection$),
        get(allowed$),
      ]);
      return account && allowed !== undefined
        ? { kind: "ready", account, allowed }
        : { kind: "unavailable" };
    },
  );

  const confirm$ = command(
    async (
      { get, set },
      grantConfirmed: boolean,
      expiresIn: UserPermissionGrantExpiresIn,
      signal: AbortSignal,
    ): Promise<void> => {
      if (get(followup$) || (await set(receipt.check$, signal))) {
        return;
      }
      const status = await get(status$);
      signal.throwIfAborted();
      if (
        status.kind !== "ready" ||
        status.account.connectionStatus !== "connected" ||
        status.account.scopeMismatch ||
        get(followup$)
      ) {
        return;
      }
      if (!status.allowed) {
        if (!grantConfirmed) {
          return;
        }
        // The label names this duration while it is saved and after a failure.
        set(duration$, expiresIn);
        if (!(await set(reverify$, signal))) {
          return;
        }
        await accept(
          get(apiClient$)(chatConnectorAccessContract).approveAccount({
            params: { connectionId },
            body: { target, ...(expiresIn === "1h" ? {} : { expiresIn }) },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        if (get(followup$)) {
          return;
        }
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
  return {
    setDuration$: command(({ set }, value: UserPermissionGrantExpiresIn) => {
      set(duration$, value);
    }),
    duration$: computed((get) => {
      return get(duration$);
    }),
    status$,
    connector$,
    confirm$,
    followup$,
  };
}

export function createConnectorAccountActionCardSignalsRegistry(
  shared: ThreadConnectorSignals,
  receipts$: CardInputReceipts,
): ConnectorAccountActionCardSignalsRegistry {
  return createCardSignalsRegistry(
    connectorAccountActionResourceKey,
    (descriptor) => {
      return createConnectorAccountActionSignals(descriptor, shared, receipts$);
    },
    shared.subscribeAccess$,
  );
}
