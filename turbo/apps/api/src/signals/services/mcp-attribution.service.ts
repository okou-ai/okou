import { createHash } from "node:crypto";
import { mcpAttribution } from "@okouai/db/schema/mcp-attribution";
import { command } from "ccstate";
import { and, eq, lte } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { clerk$, clerkOAuthApplicationName } from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import {
  awaitWithSignal,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

function clientHash(clientId: string) {
  return createHash("sha256").update(clientId).digest("hex");
}

const signupReturnWindowMs = 60 * 60 * 1000;

// Client metadata URLs can include per-installation identifiers. Never send
// arbitrary URLs, application names or OAuth parameters to analytics.
async function clientLabel(clientId: string, signal: AbortSignal) {
  switch (clientId) {
    case "https://claude.ai/oauth/claude-code-client-metadata": {
      return "Claude Code";
    }
    case "https://claude.ai/oauth/mcp-oauth-client-metadata": {
      return "Claude";
    }
    case "https://cursor.com/oauth/mcp-client.json": {
      return "Cursor";
    }
  }
  if (
    /^https:\/\/chatgpt\.com\/oauth\/codex\/(?:[\w-]+\/)?client\.json$/u.test(
      clientId,
    )
  ) {
    return "Codex";
  }
  if (!/^[\w-]{1,256}$/u.test(clientId)) {
    return "Other";
  }

  // Dynamic registrations have opaque IDs. Their names are self-reported
  // labels only and must never determine access to any resource.
  const name = await settleIncludingAbort(
    clerkOAuthApplicationName(
      clientId,
      AbortSignal.any([signal, AbortSignal.timeout(750)]),
    ),
  );
  signal.throwIfAborted();
  // A failed lookup cannot tell us that this was a different client.
  if (!name.ok || name.value === undefined) {
    return "Unresolved";
  }
  const normalized = name.value.trim().toLowerCase();
  return (
    ["Claude Code", "Claude", "Cursor", "Codex"].find((label) => {
      return label.toLowerCase() === normalized;
    }) ?? "Other"
  );
}

export const recordMcpSignup$ = command(
  async (
    { get, set },
    userId: string,
    clientId: string,
    signal: AbortSignal,
  ) => {
    if (env("ENV") !== "production" || !env("POSTHOG_KEY")) {
      return;
    }
    // A copied or re-opened redirect must not turn an old account into a signup.
    // Account age alone never attributes a signup to MCP.
    const recordedAt = nowDate();
    const deadline = AbortSignal.any([signal, AbortSignal.timeout(1000)]);
    const user = await awaitWithSignal(
      get(clerk$).users.getUser(userId, undefined, deadline),
      deadline,
    );
    signal.throwIfAborted();
    if (
      user.createdAt === undefined ||
      user.createdAt < recordedAt.getTime() - signupReturnWindowMs ||
      user.createdAt > recordedAt.getTime()
    ) {
      return;
    }
    await set(writeDb$)
      .insert(mcpAttribution)
      .values({
        userId,
        stage: "signup",
        clientIdHash: clientHash(clientId),
        recordedAt,
      })
      .onConflictDoNothing({
        target: [mcpAttribution.userId, mcpAttribution.stage],
      });
    signal.throwIfAborted();
  },
);

export const captureFirstMcpAuthorization$ = command(
  async (
    { get, set },
    userId: string,
    clientId: string,
    signal: AbortSignal,
  ) => {
    const key = env("POSTHOG_KEY");
    if (env("ENV") !== "production" || !key) {
      return;
    }
    const clientIdHash = clientHash(clientId);
    const [first] = await set(writeDb$)
      .insert(mcpAttribution)
      .values({
        userId,
        stage: "authorized",
        clientIdHash,
        recordedAt: nowDate(),
      })
      .onConflictDoNothing({
        target: [mcpAttribution.userId, mcpAttribution.stage],
      })
      .returning({ recordedAt: mcpAttribution.recordedAt });
    signal.throwIfAborted();
    if (!first) {
      return;
    }

    const [signup] = await get(db$)
      .select({ clientIdHash: mcpAttribution.clientIdHash })
      .from(mcpAttribution)
      .where(
        and(
          eq(mcpAttribution.userId, userId),
          eq(mcpAttribution.stage, "signup"),
          lte(mcpAttribution.recordedAt, first.recordedAt),
        ),
      );
    signal.throwIfAborted();
    const isNewUser = signup?.clientIdHash === clientIdHash;
    const client = await clientLabel(clientId, signal);
    signal.throwIfAborted();
    const response = await fetch(new URL("/capture/", env("POSTHOG_HOST")), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        api_key: key,
        event: "mcp_first_authorized",
        uuid: uuidv5(`mcp-first-authorized:${userId}`, uuidv5.URL),
        distinct_id: userId,
        timestamp: first.recordedAt.toISOString(),
        properties: {
          source: "api",
          client,
          client_id_hash: clientIdHash,
          is_new_user: isNewUser,
          $set_once: {
            first_mcp_client: client,
            ...(isNewUser ? { mcp_signup_client: client } : {}),
          },
          $geoip_disable: true,
        },
      }),
      signal: AbortSignal.any([signal, AbortSignal.timeout(1500)]),
    });
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    signal.throwIfAborted();
    if (!response.ok) {
      throw new Error("PostHog MCP authorization capture failed");
    }
  },
);

export const deleteMcpAttribution$ = command(
  async ({ set }, userId: string, signal: AbortSignal) => {
    await set(writeDb$)
      .delete(mcpAttribution)
      .where(eq(mcpAttribution.userId, userId));
    signal.throwIfAborted();
  },
);
