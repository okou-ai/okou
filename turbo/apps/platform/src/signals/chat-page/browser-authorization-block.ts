import { browserAuthorizationRequestsContract } from "@okouai/api-contracts/client/browser";
import { command, computed, state, type State } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { setAblyLoop$ } from "../realtime.ts";
import {
  authorizationChatCallback,
  runAuthorizationChatCallback$,
} from "./action-callback.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
} from "./chat-action-context.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface BrowserAuthorizationDescriptor {
  readonly requestToken: string;
  readonly originalUrl: string;
}

export function parseBrowserAuthorizationUrl({
  url,
  value,
}: TrustedPlatformLink): BrowserAuthorizationDescriptor | null {
  const requestToken = url.pathname.match(
    /^\/browser\/authorize\/([^/]+)$/u,
  )?.[1];
  return requestToken ? { requestToken, originalUrl: value } : null;
}

function createBrowserAuthorizationSignals(
  descriptor: BrowserAuthorizationDescriptor,
  context: ChatActionContext,
  sharedRevision$: State<number>,
) {
  const revision$ = state(0);
  const request$ = computed(async (get) => {
    get(sharedRevision$);
    get(revision$);
    const result = await accept(
      get(apiClient$)(browserAuthorizationRequestsContract).get({
        params: { requestToken: descriptor.requestToken },
      }),
      [200, 403, 404, 410],
    );
    if (result.status === 200) {
      authorizationChatCallback(
        descriptor.originalUrl,
        result.body.chatThreadId,
      );
    }
    return result.status === 200 &&
      chatActionIdMatches(result.body.chatThreadId, context.threadId)
      ? result.body
      : null;
  });
  const refresh$ = command(({ set }) => {
    set(revision$, (value) => {
      return value + 1;
    });
  });
  const allow$ = command(async ({ get, set }, signal: AbortSignal) => {
    const request = await get(request$);
    signal.throwIfAborted();
    if (!request) {
      throw new Error(
        "Cloud browser authorization is unavailable in this chat",
      );
    }
    if (!request.completedAt) {
      await accept(
        get(apiClient$)(browserAuthorizationRequestsContract).apply({
          params: { requestToken: descriptor.requestToken },
          body: {},
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
    }
    set(refresh$);
    await set(
      runAuthorizationChatCallback$,
      {
        originalUrl: descriptor.originalUrl,
        chatThreadId: context.threadId,
        authorizationId: request.id,
      },
      signal,
    );
    set(refresh$);
  });
  return { ...descriptor, request$, allow$ };
}

export type BrowserAuthorizationSignals = ReturnType<
  typeof createBrowserAuthorizationSignals
>;

export function createBrowserAuthorizationCardSignalsRegistry(
  context: ChatActionContext,
) {
  const sharedRevision$ = state(0);
  const invalidate$ = command(({ set }) => {
    set(sharedRevision$, (value) => {
      return value + 1;
    });
    return false;
  });
  const sharedSubscribe$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "desktopShellAuthorizationChanged",
        loopCommand$: invalidate$,
      },
      signal,
    );
  });
  return createCardSignalsRegistry(
    (descriptor: BrowserAuthorizationDescriptor) => {
      return descriptor.originalUrl;
    },
    (descriptor) => {
      return createBrowserAuthorizationSignals(
        descriptor,
        context,
        sharedRevision$,
      );
    },
    sharedSubscribe$,
  );
}
