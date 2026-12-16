import { reverify$ } from "../reverification.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import {
  remoteDeviceApprovalSchema,
  remoteApprovalScope,
  type RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import {
  hash$,
  historyState$,
  pathname$,
  replaceSearchParams$,
  searchParams$,
} from "../route.ts";
import { onRef } from "../utils.ts";
import {
  currentServiceAction,
  updateRemoteDeviceAccess$,
  remoteHostStatus$,
  deviceAccessAllowed,
  invalidateRemoteDeviceDirectory$,
  remoteDeviceDirectory$,
  subscribeRemoteDevicesChanged$,
} from "../remote-devices.ts";
import {
  chatActionCallbackFromUrl,
  runChatActionCallback$,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import { currentLeftThread$ } from "./chat-thread-pane-state.ts";
import {
  type TrustedPlatformLink,
  parseTrustedPlatformLink,
} from "./trusted-platform-url.ts";

export interface RemoteDeviceApprovalDescriptor {
  readonly service?: RemoteService;
  readonly originalUrl: string;
  readonly deviceId: string;
  readonly actionId: string;
  readonly reason: string;
  readonly threadId: string;
  readonly callbackPrompt: string | null;
}

export function parseRemoteDeviceApprovalUrl(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<RemoteDeviceApprovalDescriptor> {
  const threadId = url.pathname.match(/^\/chats\/([^/]+)$/u)?.[1];
  if (!threadId || !url.searchParams.has("remoteConnectionApproval")) {
    return { status: "unrelated" };
  }
  const parsed = remoteDeviceApprovalSchema.safeParse({
    deviceId: url.searchParams.get("remoteConnectionApproval")?.toLowerCase(),
    actionId: url.searchParams.get("actionId")?.toLowerCase(),
    reason: url.searchParams.get("reason"),
    service: url.searchParams.get("remoteService") ?? undefined,
  });
  const callback = context ? chatActionCallbackFromUrl(url, context) : null;
  if (
    !context ||
    !chatActionIdMatches(threadId, context.threadId) ||
    !parsed.success ||
    !callback
  ) {
    return { status: "invalid", originalUrl: value };
  }
  return {
    status: "valid",
    descriptor: {
      ...parsed.data,
      originalUrl: value,
      threadId: context.threadId,
      callbackPrompt: callback.callbackPrompt,
    },
  };
}

function approvalStatus(action: RemoteDeviceApprovalDescriptor) {
  return computed(async (get) => {
    const device = (await get(remoteDeviceDirectory$)).find(({ id }) => {
      return id === action.deviceId;
    });
    const computer = device?.connections.find((connection) => {
      return connection.kind === "desktop";
    });
    let offline = false;
    if (computer) {
      const hosts = await get(remoteHostStatus$);
      offline = hosts?.get(computer.id)?.status === "offline";
    }
    if (!device || !device.services) {
      return offline || !device || action.service
        ? ({ device: undefined, allowed: false, scope: undefined } as const)
        : ({
            device,
            allowed: deviceAccessAllowed(device, now()),
            scope: undefined,
          } as const);
    }
    const scope = remoteApprovalScope(device, action.service);
    const time = now();
    if (
      !scope ||
      scope.services.some((item) => {
        return currentServiceAction(item, time) === "deny";
      })
    ) {
      return { device: undefined, allowed: false, scope: undefined } as const;
    }
    const allowed = scope.services.every((item) => {
      return currentServiceAction(item, time) === "allow";
    });
    // An offline host can still have a persistent forwarding grant to revoke.
    if (offline && !(allowed && scope.target === "forward")) {
      return { device: undefined, allowed: false, scope: undefined } as const;
    }
    return { device, scope, allowed } as const;
  });
}

function createRemoteDeviceApprovalSignals(
  action: RemoteDeviceApprovalDescriptor,
) {
  const cancelled$ = state(false);
  const needsContinuation$ = state(false);
  const status$ = approvalStatus(action);
  const cancel$ = command(({ get, set }) => {
    if (!get(cancelled$)) {
      set(cancelled$, true);
    }
  });
  const revokeForward$ = command(async ({ get, set }, signal: AbortSignal) => {
    const current = await get(status$);
    signal.throwIfAborted();
    if (
      get(cancelled$) ||
      !current.allowed ||
      current.scope?.target !== "forward"
    ) {
      return;
    }
    await set(
      updateRemoteDeviceAccess$,
      action.deviceId,
      { service: "forward", action: "ask" },
      signal,
    );
    signal.throwIfAborted();
    set(needsContinuation$, false);
  });
  const confirm$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(cancelled$)) {
      return;
    }
    const current = await get(status$);
    signal.throwIfAborted();
    if (!current.device) {
      return;
    }
    if (!current.allowed) {
      await set(reverify$, signal);
      const service = current.scope?.target;
      if (service) {
        await accept(
          get(apiClient$)(remoteDevicesContract).setServiceAccess({
            params: { deviceId: action.deviceId },
            body: {
              service,
              action: "approve",
              threadId: action.threadId,
            },
            fetchOptions: { signal },
          }),
          [204],
          signal,
        );
      } else {
        await accept(
          get(apiClient$)(remoteDevicesContract).approveConnection({
            params: { threadId: action.threadId },
            body: { deviceId: action.deviceId },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
      }
      if (action.callbackPrompt !== null) {
        set(needsContinuation$, true);
      }
      set(invalidateRemoteDeviceDirectory$);
      await Promise.allSettled([get(remoteDeviceDirectory$)]);
      signal.throwIfAborted();
    }
    if (get(needsContinuation$) && action.callbackPrompt !== null) {
      await set(
        runChatActionCallback$,
        {
          threadId: action.threadId,
          callbackPrompt: action.callbackPrompt,
          callbackIds: {
            clientEventId: action.actionId,
            chatThreadSortEventId: action.actionId,
          },
        },
        signal,
      );
      set(needsContinuation$, false);
    }
  });
  return {
    action,
    status$,
    cancelled$: computed((get) => {
      return get(cancelled$);
    }),
    needsContinuation$: computed((get) => {
      return get(needsContinuation$);
    }),
    cancel$,
    revokeForward$,
    confirm$,
  };
}

export type RemoteDeviceApprovalSignals = ReturnType<
  typeof createRemoteDeviceApprovalSignals
>;

export function createRemoteDeviceApprovalRegistry() {
  return createCardSignalsRegistry(
    (action: RemoteDeviceApprovalDescriptor) => {
      return action.originalUrl;
    },
    createRemoteDeviceApprovalSignals,
    subscribeRemoteDevicesChanged$,
  );
}

export const remoteDeviceApprovalLink$ = computed((get) => {
  const threadId = get(currentLeftThread$)?.threadId;
  const params = get(searchParams$);
  if (!threadId || !params.has("remoteConnectionApproval")) {
    return null;
  }
  const link = parseTrustedPlatformLink(
    `${get(pathname$)}?${params.toString()}`,
  );
  const result = link && parseRemoteDeviceApprovalUrl(link, { threadId });
  return result?.status === "valid"
    ? result.descriptor
    : ({ invalid: true, originalUrl: params.toString() } as const);
});

const linkSignals$ = state<RemoteDeviceApprovalSignals | null>(null);
export const remoteDeviceApprovalLinkSignals$ = computed((get) => {
  return get(linkSignals$);
});

export const mountRemoteDeviceApprovalLink$ = onRef(
  command(({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    const action = get(remoteDeviceApprovalLink$);
    if (!action || "invalid" in action) {
      return;
    }
    const signals = createRemoteDeviceApprovalSignals(action);
    set(subscribeRemoteDevicesChanged$, signal);
    set(linkSignals$, signals);
    signal.addEventListener(
      "abort",
      () => {
        if (get(linkSignals$) === signals) {
          set(linkSignals$, null);
        }
      },
      { once: true },
    );
  }),
);

export const closeRemoteDeviceApprovalLink$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  for (const key of [
    "remoteConnectionApproval",
    "remoteService",
    "reason",
    "actionId",
    "callbackPrompt",
    "threadId",
  ]) {
    params.delete(key);
  }
  set(replaceSearchParams$, params, get(historyState$), get(hash$));
});
