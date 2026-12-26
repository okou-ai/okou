import { feedConsumeArtifactTransforms } from "@okouai/api-contracts/client-transforms/artifact-mentions";
import {
  feedListIosTransforms,
  feedSummaryIosTransforms,
} from "@okouai/api-contracts/client-transforms/feed-credit-expiry";
import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_CLI,
  CLIENT_TYPE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import { command } from "ccstate";
import {
  readReflection$,
  readActiveFeedCards$,
  readSuggestionManagement$,
  readFeedItems$,
} from "../services/agent-suggestion-read.service";
import { authRoute } from "../auth/auth-route";
import { organizationAuthContext$ } from "../auth/auth-context";
import { proactivePreferenceAccess$ } from "../services/proactive-preference-access";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { request$, setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import {
  suggestionAccess$,
  createSuggestion$,
  updateSuggestion$,
  removeSuggestion$,
  consumeSuggestion$,
  recordSuggestionFeedback$,
} from "../services/agent-suggestions.service";
import { dismissFeedEvent$ } from "../services/feed-events.service";
import {
  readFeedSources$,
  updateFeedSources$,
  feedUnreadCount$,
  markFeedItemRead$,
} from "../services/feed-sources.service";

// Web and Android floors cover reminder readers. Keep the opt-in for older
// iOS and unidentified readers before selecting the page and counting (#60107).
function supportsCreditExpiry(
  clientType: string | undefined,
  optIn: "1" | undefined,
) {
  return (
    clientType === CLIENT_TYPE_APP ||
    clientType === CLIENT_TYPE_ANDROID ||
    (clientType !== CLIENT_TYPE_CLI && optIn === "1")
  );
}

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const owner = await set(suggestionAccess$, signal);
  if ("status" in owner) {
    return owner;
  }
  const query = get(queryOf(feedContract.list));
  const includeCreditExpiry =
    get(organizationAuthContext$).tokenType === "session" &&
    query.type !== "suggestion" &&
    supportsCreditExpiry(
      get(request$).header(CLIENT_TYPE_HEADER),
      query.creditExpiry,
    );
  return await set(
    readFeedItems$,
    owner,
    query.type,
    includeCreditExpiry,
    signal,
  );
});
const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = await set(suggestionAccess$, signal);
  if ("status" in owner) {
    return owner;
  }
  const body = await get(bodyResultOf(feedContract.create));
  signal.throwIfAborted();
  return body.ok
    ? await set(createSuggestion$, owner, body.data, signal)
    : body.response;
});
const update$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = await set(suggestionAccess$, signal);
  if ("status" in owner) {
    return owner;
  }
  const body = await get(bodyResultOf(feedContract.update));
  signal.throwIfAborted();
  return body.ok
    ? await set(
        updateSuggestion$,
        owner,
        get(pathParamsOf(feedContract.update)).id,
        body.data,
        signal,
      )
    : body.response;
});
const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = await set(suggestionAccess$, signal);
  return "status" in owner
    ? owner
    : await set(
        removeSuggestion$,
        owner,
        get(pathParamsOf(feedContract.remove)).id,
        signal,
      );
});
const consume$ = command(async ({ get, set }, signal: AbortSignal) => {
  const owner = await set(suggestionAccess$, signal);
  if ("status" in owner) {
    return owner;
  }
  const body = await get(bodyResultOf(feedContract.consume));
  signal.throwIfAborted();
  return body.ok
    ? await set(
        consumeSuggestion$,
        owner,
        get(pathParamsOf(feedContract.consume)).id,
        body.data,
        signal,
      )
    : body.response;
});
const sessionOrAgentAuth = {
  accept: ["session", "agent"],
  requireOrganization: true,
  agentAccess: true,
} as const;
const agentAuth = {
  accept: ["agent"],
  requireOrganization: true,
  agentAccess: true,
} as const;
const sourcesAccess$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return await set(suggestionAccess$, signal);
  }
  const denied = await set(proactivePreferenceAccess$, signal);
  return denied ?? { userId: auth.userId, orgId: auth.orgId };
});

export const feedRoutes: readonly RouteEntry[] = [
  {
    route: feedContract.reflection,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "no-store");
        const body = await get(readReflection$);
        signal.throwIfAborted();
        return { status: 200 as const, body };
      }),
    ),
  },
  {
    route: feedContract.sources,
    handler: authRoute(
      sessionOrAgentAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "no-store");
        const owner = await set(sourcesAccess$, signal);
        return "status" in owner
          ? owner
          : {
              status: 200 as const,
              body: await get(readFeedSources$),
            };
      }),
    ),
  },
  {
    route: feedContract.updateSources,
    handler: authRoute(
      sessionOrAgentAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        const owner = await set(sourcesAccess$, signal);
        if ("status" in owner) {
          return owner;
        }
        const body = await get(bodyResultOf(feedContract.updateSources));
        signal.throwIfAborted();
        return body.ok
          ? {
              status: 200 as const,
              body: await set(updateFeedSources$, owner, body.data, signal),
            }
          : body.response;
      }),
    ),
  },
  {
    route: feedContract.summary,
    responseTransforms: feedSummaryIosTransforms,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "no-store");
        const owner = await set(suggestionAccess$, signal);
        if ("status" in owner) {
          return owner;
        }
        const includeCreditExpiry = supportsCreditExpiry(
          get(request$).header(CLIENT_TYPE_HEADER),
          get(queryOf(feedContract.summary)).creditExpiry,
        );
        const [unreadCount, page] = await Promise.all([
          set(feedUnreadCount$, includeCreditExpiry, signal),
          set(
            readActiveFeedCards$,
            owner,
            { firstOnly: true, includeCreditExpiry },
            signal,
          ),
        ]);
        signal.throwIfAborted();
        return {
          status: 200 as const,
          body: {
            unreadCount,
            hasUnread: unreadCount > 0,
            firstItem: page.items[0] ?? null,
          },
        };
      }),
    ),
  },
  {
    route: feedContract.markRead,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      command(async ({ get, set }, signal: AbortSignal) => {
        const owner = await set(suggestionAccess$, signal);
        return "status" in owner
          ? owner
          : await set(
              markFeedItemRead$,
              owner,
              get(pathParamsOf(feedContract.markRead)).id,
              signal,
            );
      }),
    ),
  },
  {
    route: feedContract.dismiss,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      command(async ({ get, set }, signal: AbortSignal) => {
        const owner = await set(suggestionAccess$, signal);
        return "status" in owner
          ? owner
          : await set(
              dismissFeedEvent$,
              owner,
              get(pathParamsOf(feedContract.dismiss)).id,
              signal,
            );
      }),
    ),
  },
  {
    route: feedContract.manage,
    handler: authRoute(
      agentAuth,
      command(async ({ get, set }, signal: AbortSignal) => {
        set(setResHeader$, "Cache-Control", "no-store");
        const owner = await set(suggestionAccess$, signal);
        return "status" in owner
          ? owner
          : await set(
              readSuggestionManagement$,
              owner,
              get(queryOf(feedContract.manage)).after,
              signal,
            );
      }),
    ),
  },
  {
    route: feedContract.feedback,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      command(async ({ get, set }, signal: AbortSignal) => {
        const owner = await set(suggestionAccess$, signal);
        if ("status" in owner) {
          return owner;
        }
        const body = await get(bodyResultOf(feedContract.feedback));
        signal.throwIfAborted();
        return body.ok
          ? await set(
              recordSuggestionFeedback$,
              owner,
              get(pathParamsOf(feedContract.feedback)).id,
              body.data,
              signal,
            )
          : body.response;
      }),
    ),
  },
  {
    route: feedContract.list,
    handler: authRoute(sessionOrAgentAuth, list$),
    responseTransforms: feedListIosTransforms,
  },
  { route: feedContract.create, handler: authRoute(agentAuth, create$) },
  { route: feedContract.update, handler: authRoute(agentAuth, update$) },
  { route: feedContract.remove, handler: authRoute(agentAuth, remove$) },
  {
    route: feedContract.consume,
    responseTransforms: feedConsumeArtifactTransforms,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      consume$,
    ),
  },
];
