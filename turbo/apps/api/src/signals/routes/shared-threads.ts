import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  readSharedThreadVisibility$,
  updateSharedThreadVisibility$,
} from "../services/shared-thread-visibility.service";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { command } from "ccstate";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { deleteSharedThread$ } from "../services/shared-thread-artifacts.service";
import {
  organizationAuthContext$,
  requiredAuthContext$,
} from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { authorization$, cookie$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import {
  createSharedThread$,
  type CreateSharedThreadArgs,
  readSharedThread$,
  readSharedThreadMeta$,
} from "../services/shared-thread.service";
import type { RouteEntry } from "../route-entry";

const sharedThreadNotFound = () => {
  return notFound("Shared conversation not found");
};

const createSharedThreadHandler = (
  route:
    | typeof sharedThreadsContract.create
    | typeof sharedThreadVisibilityContract.create,
) => {
  return authRoute(
    sharedThreadAuth("chat-event:read"),
    command(async ({ get, set }, signal: AbortSignal) => {
      const parsed = await get(bodyResultOf(route));
      signal.throwIfAborted();
      return parsed.ok
        ? await set(
            createSharedThreadResponse$,
            { ...parsed.data, ...get(pathParamsOf(route)) },
            signal,
          )
        : parsed.response;
    }),
  );
};

const sharedThreadAuth = (
  requiredCapability: "chat-event:read" | "chat-thread:write",
) => {
  return {
    requireOrganization: true,
    missingOrganizationStatus: 401 as const,
    requiredCapability,
  };
};

const createSharedThreadResponse$ = command(
  async (
    { get, set },
    body: Pick<
      CreateSharedThreadArgs,
      "threadId" | "eventIds" | "id" | "audience"
    >,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);

    set(setResHeader$, "Cache-Control", "private, no-store");
    const result = await set(
      createSharedThread$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        threadId: body.threadId,
        eventIds: body.eventIds,
        ...(body.audience === undefined ? {} : { audience: body.audience }),
        ...(body.id === undefined ? {} : { id: body.id }),
        canReadAttachments:
          auth.tokenType !== "agent" ||
          auth.capabilities?.includes("file:read") === true,
      },
      signal,
    );
    signal.throwIfAborted();
    switch (result.kind) {
      case "thread-not-found": {
        return notFound("Chat thread not found");
      }
      case "no-shareable-messages": {
        return {
          status: 400 as const,
          body: {
            error: {
              message: "The selection contains no shareable messages",
              code: "NO_SHAREABLE_MESSAGES" as const,
            },
          },
        };
      }
      case "too-large": {
        return {
          status: 413 as const,
          body: {
            error: {
              message: "The selected messages are too large to share",
              code: "SHARED_THREAD_TOO_LARGE" as const,
            },
          },
        };
      }
      case "attachments-forbidden": {
        return {
          status: 403 as const,
          body: {
            error: {
              message: "Sharing attachments requires file:read capability",
              code: "FORBIDDEN" as const,
            },
          },
        };
      }
      case "artifact-unavailable": {
        return badRequestMessage(
          "A selected artifact or hosted dependency is unavailable for sharing",
        );
      }
      case "id-conflict": {
        return conflict("A shared conversation with this ID already exists");
      }
      default: {
        return { status: 201 as const, body: { id: result.id } };
      }
    }
  },
);

const getSharedThread$ = command(async ({ get, set }, signal: AbortSignal) => {
  const params = get(pathParamsOf(sharedThreadsContract.get));
  set(setResHeader$, "Cache-Control", "no-store");
  const auth =
    get(authorization$) || get(cookie$)
      ? await set(
          requiredAuthContext$,
          { requiredCapability: "chat-event:read" },
          signal,
        )
      : null;
  const row = await set(
    readSharedThread$,
    params.id,
    auth && !("status" in auth) ? auth.userId : undefined,
    signal,
  );
  if (!row) {
    return auth && "status" in auth ? auth : sharedThreadNotFound();
  }
  // Public snapshots do not depend on a valid viewer credential. Restricted
  // snapshots never receive an identity from a failed authentication attempt.
  return { status: 200 as const, body: row };
});

const getSharedThreadMeta$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(pathParamsOf(sharedThreadsContract.meta));
    const row = await set(readSharedThreadMeta$, params.id, signal);
    signal.throwIfAborted();
    set(setResHeader$, "Cache-Control", "no-store");
    return row
      ? { status: 200 as const, body: { title: row.title } }
      : sharedThreadNotFound();
  },
);

const deleteSharedThreadInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const { id } = get(pathParamsOf(sharedThreadsContract.delete));
    set(setResHeader$, "Cache-Control", "private, no-store");
    const deleted = await set(
      deleteSharedThread$,
      { id, userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    return deleted
      ? { status: 204 as const, body: undefined }
      : sharedThreadNotFound();
  },
);

const getVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await set(
    readSharedThreadVisibility$,
    {
      ...get(organizationAuthContext$),
      ...get(pathParamsOf(sharedThreadVisibilityContract.get)),
    },
    signal,
  );
  return body ? { status: 200 as const, body } : sharedThreadNotFound();
});

const updateVisibility$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const parsed = await get(bodyResultOf(sharedThreadVisibilityContract.update));
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const result = await set(
    updateSharedThreadVisibility$,
    {
      ...get(organizationAuthContext$),
      ...get(pathParamsOf(sharedThreadVisibilityContract.update)),
      ...parsed.data,
    },
    signal,
  );
  if (result.kind === "not-found") {
    return sharedThreadNotFound();
  }
  if (result.kind === "conflict") {
    return conflict("Conversation visibility changed; reload before editing");
  }
  if (result.kind === "public-attachments") {
    return badRequestMessage(
      "This conversation includes legacy public attachments. Create a new share to change visibility.",
    );
  }
  return { status: 200 as const, body: result.body };
});

export const sharedThreadRoutes: readonly RouteEntry[] = [
  {
    route: sharedThreadVisibilityContract.create,
    handler: createSharedThreadHandler(sharedThreadVisibilityContract.create),
  },
  {
    route: sharedThreadVisibilityContract.get,
    handler: authRoute(sharedThreadAuth("chat-thread:write"), getVisibility$),
  },
  {
    route: sharedThreadVisibilityContract.update,
    handler: authRoute(
      sharedThreadAuth("chat-thread:write"),
      updateVisibility$,
    ),
  },
  {
    route: sharedThreadsContract.delete,
    handler: authRoute(
      sharedThreadAuth("chat-thread:write"),
      deleteSharedThreadInner$,
    ),
  },
  {
    route: sharedThreadsContract.create,
    handler: createSharedThreadHandler(sharedThreadsContract.create),
  },
  { route: sharedThreadsContract.get, handler: getSharedThread$ },
  { route: sharedThreadsContract.meta, handler: getSharedThreadMeta$ },
];
