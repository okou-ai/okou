import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { chatThreadComputerUseHostContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$ } from "../external/db";
import { badRequestMessage, notFound } from "../../lib/error";
import { chatThreadOrganizationCondition } from "../services/chat-thread-organization.service";
import type { RouteEntry } from "../route-entry";

const threadExists$ = command(
  async (
    { get },
    params: {
      readonly threadId: string;
      readonly userId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          eq(chatThreads.id, params.threadId),
          eq(chatThreads.userId, params.userId),
          chatThreadOrganizationCondition(params.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return thread !== undefined;
  },
);

const computerUseHostBody$ = bodyResultOf(
  chatThreadComputerUseHostContract.update,
);

/** Wire-compat route for installed mobile clients; thread-level host and cloud browser toggles are retired. */
const updateComputerUseHostInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(chatThreadComputerUseHostContract.update));
    const body = await get(computerUseHostBody$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }

    if (
      !(await set(
        threadExists$,
        {
          threadId: params.id,
          userId: auth.userId,
          orgId: auth.orgId,
        },
        signal,
      ))
    ) {
      return notFound("Chat thread not found");
    }
    signal.throwIfAborted();

    const connectionId = body.data.computerUseHostId;
    if (connectionId !== null && body.data.cloudBrowserEnabled === true) {
      return badRequestMessage(
        "Cloud browser and Computer Use cannot be enabled together",
      );
    }
    if (connectionId !== null) {
      return notFound("Computer-use host not found");
    }

    return { status: 204 as const, body: undefined };
  },
);

export const chatThreadComputerUseHostRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadComputerUseHostContract.update,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      updateComputerUseHostInner$,
    ),
  },
];
