import { createHash } from "node:crypto";
import { command } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { browserAuthorizationRequests } from "@okouai/db/schema/browser-authorization-request";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { createChatAction$ } from "./chat-actions";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";

const BROWSER_AUTHORIZATION_REQUEST_TTL_MS = 60 * 60 * 1000;

type BrowserAuthorizationRequestRow =
  typeof browserAuthorizationRequests.$inferSelect;

type CreateBrowserAuthorizationRequestResult =
  | {
      readonly status: "created";
      readonly authorizationUrl: string;
      readonly expiresAt: string;
    }
  | { readonly status: "run_not_found" }
  | { readonly status: "unsupported_context" };

type ReadBrowserAuthorizationRequestResult =
  | {
      readonly status: "found";
      readonly id: string;
      readonly chatThreadId: string;
      readonly expiresAt: string;
      readonly completedAt: string | null;
      readonly cloudBrowserEnabled: boolean;
    }
  | { readonly status: "not_found" }
  | { readonly status: "expired" };

type ApplyBrowserAuthorizationRequestResult =
  | { readonly status: "applied" }
  | { readonly status: "not_found" }
  | { readonly status: "expired" }
  | { readonly status: "scope_not_found" };

function hashSecret(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

function isUuid(value: string): boolean {
  return /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/iu.test(
    value,
  );
}

const resolveChatThreadId$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ): Promise<string | "run_not_found" | "unsupported_context"> => {
    if (!isUuid(args.runId)) {
      return "run_not_found";
    }
    const [run] = await get(db$)
      .select({ chatThreadId: activeAgentRuns.chatThreadId })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.userId, args.userId),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run) {
      return "run_not_found";
    }
    return run.chatThreadId ?? "unsupported_context";
  },
);

const loadAuthorizedRequest$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
      readonly now: Date;
      readonly requireOrgOnThread: boolean;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "found";
        readonly request: BrowserAuthorizationRequestRow;
      }
    | { readonly status: "not_found" | "expired" | "scope_not_found" }
  > => {
    const db = get(db$);
    const [row] = await db
      .select({
        request: browserAuthorizationRequests,
        threadId: chatThreads.id,
      })
      .from(browserAuthorizationRequests)
      .leftJoin(
        chatThreads,
        and(
          eq(chatThreads.id, browserAuthorizationRequests.chatThreadId),
          eq(chatThreads.userId, args.userId),
          args.requireOrgOnThread
            ? eq(chatThreads.orgId, args.orgId)
            : undefined,
        ),
      )
      .where(
        and(
          eq(
            browserAuthorizationRequests.requestTokenHash,
            hashSecret(args.requestToken),
          ),
          eq(browserAuthorizationRequests.orgId, args.orgId),
          eq(browserAuthorizationRequests.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return { status: "not_found" };
    }
    if (row.request.expiresAt.getTime() <= args.now.getTime()) {
      return { status: "expired" };
    }
    if (!row.threadId) {
      return {
        status: args.requireOrgOnThread ? "scope_not_found" : "not_found",
      };
    }
    return { status: "found", request: row.request };
  },
);

export const createBrowserAuthorizationRequest$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly presentation?: ApprovalPresentation;
    },
    signal: AbortSignal,
  ): Promise<CreateBrowserAuthorizationRequestResult> => {
    const chatThreadId = await set(resolveChatThreadId$, args, signal);
    signal.throwIfAborted();
    if (
      chatThreadId === "run_not_found" ||
      chatThreadId === "unsupported_context"
    ) {
      return { status: chatThreadId };
    }

    const created = await set(
      createChatAction$,
      {
        schemaVersion: 1,
        request: { actionType: "browser.authorize", arguments: {} },
        presentation: args.presentation,
      },
      signal,
    );
    if (!created) {
      return { status: "unsupported_context" };
    }
    const expiresAt = new Date(
      nowDate().getTime() + BROWSER_AUTHORIZATION_REQUEST_TTL_MS,
    );
    return {
      status: "created",
      authorizationUrl: created.url,
      expiresAt: expiresAt.toISOString(),
    };
  },
);

export const readBrowserAuthorizationRequest$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<ReadBrowserAuthorizationRequestResult> => {
    const loaded = await set(
      loadAuthorizedRequest$,
      { ...args, now: nowDate(), requireOrgOnThread: false },
      signal,
    );
    signal.throwIfAborted();
    if (loaded.status !== "found") {
      return loaded.status === "expired"
        ? { status: "expired" }
        : { status: "not_found" };
    }
    return {
      status: "found",
      id: loaded.request.id,
      chatThreadId: loaded.request.chatThreadId,
      expiresAt: loaded.request.expiresAt.toISOString(),
      completedAt: loaded.request.completedAt?.toISOString() ?? null,
      cloudBrowserEnabled: true,
    };
  },
);

export const applyBrowserAuthorizationRequest$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<ApplyBrowserAuthorizationRequestResult> => {
    const db = set(writeDb$);
    const now = nowDate();
    const loaded = await set(
      loadAuthorizedRequest$,
      { ...args, now, requireOrgOnThread: true },
      signal,
    );
    signal.throwIfAborted();
    if (loaded.status !== "found") {
      return loaded;
    }

    await db
      .update(browserAuthorizationRequests)
      .set({ completedAt: now, updatedAt: now })
      .where(eq(browserAuthorizationRequests.id, loaded.request.id));
    signal.throwIfAborted();

    return { status: "applied" };
  },
);
