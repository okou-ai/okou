import { command } from "ccstate";
import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import { and, eq, exists, gt, isNull, isNotNull, or, sql } from "drizzle-orm";
import { enum as zEnum } from "zod";
import type {
  ConnectorAccountMutationIntent,
  PendingConnectorAuthorization,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  connectorAuthMethodIdSchema,
  connectorSlugSchema,
} from "@okouai/api-contracts/contracts/connector-identity";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorOauthStates as attempts } from "@okouai/db/schema/connector-oauth-state";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { connectorOAuthAccountIds } from "../../lib/connector-oauth-state";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { badRequestMessage } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { setResHeader$ } from "../context/hono";
import { writeDb$ } from "../external/db";
import { storedConnectorAccountMutationSelection } from "./connector-account-mutation.service";
import {
  prepareConnectorBinding$,
  setConnectorProofCookie$,
} from "./connector-oauth-binding.service";
import { resolveOAuthRequestedScopeSnapshot } from "./connector-oauth-scope-snapshot.service";
import { customConnectorVisibleTo } from "./custom-connector-access";
type Family = ConnectorOAuthBinding["family"];

function pendingAttempt(
  auth: { readonly userId: string; readonly orgId: string },
  id: string,
) {
  return and(
    eq(attempts.id, id),
    eq(attempts.userId, auth.userId),
    eq(attempts.orgId, auth.orgId),
    sql`${attempts.completionBinding}->>'mode' = 'confirmation'`,
    // An OAuth state from before the cutover is not an approval. Apply the
    // same condition to inspect and the one-time browser proof exchange.
    sql`EXISTS (
      SELECT 1 FROM ${chatActionRequests} a
      WHERE a.provider_attempt_id = ${id}::uuid
        AND a.org_id = ${auth.orgId} AND a.user_id = ${auth.userId}
        AND a.action_type = 'connector.authorize' AND a.schema_version = 1
        AND a.arguments->>'attemptId' = ${id}
        AND a.outcome IS NULL AND a.expires_at > statement_timestamp()
    )`,
    isNull(attempts.consumedAt),
    isNotNull(attempts.authorizationUrl),
    gt(attempts.expiresAt, nowDate()),
  );
}

export const previewConnectorAuthorization$ = command(
  async (
    { get, set },
    id: string,
    signal: AbortSignal,
  ): Promise<PendingConnectorAuthorization | undefined> => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "session") {
      return undefined;
    }
    const [row] = await set(writeDb$)
      .select({
        slug: attempts.connectorSlug,
        customId: attempts.customConnectorId,
        displayName: orgCustomConnectors.displayName,
        account: storedConnectorAccountMutationSelection(
          attempts.accountMutation,
        ),
        method: attempts.authMethod,
        scopes: attempts.oauthRequestedScopes,
        url: attempts.authorizationUrl,
        family: sql`${attempts.completionBinding}->>'family'`.mapWith(
          zodDriverValueDecoder(
            zEnum(["builtin", "openid", "automatic", "custom"]),
          ),
        ),
        source: sql`${attempts.completionBinding}->>'source'`.mapWith(
          zodDriverValueDecoder(zEnum(["ios", "cli", "agent"])),
        ),
      })
      .from(attempts)
      .leftJoin(
        orgCustomConnectors,
        and(
          eq(orgCustomConnectors.id, attempts.customConnectorId),
          eq(orgCustomConnectors.orgId, auth.orgId),
          eq(orgCustomConnectors.storageVersion, attempts.storageVersion),
          customConnectorVisibleTo(auth.userId),
        ),
      )
      .where(
        and(
          pendingAttempt(auth, id),
          or(
            isNotNull(attempts.connectorSlug),
            isNotNull(orgCustomConnectors.id),
          ),
        ),
      );
    signal.throwIfAborted();
    if (!row?.url) {
      return undefined;
    }
    const target = row.customId
      ? { kind: "custom" as const, customConnectorId: row.customId }
      : {
          kind: "builtin" as const,
          connectorSlug: connectorSlugSchema.parse(row.slug),
        };
    const scopes =
      row.family === "builtin" || row.family === "openid"
        ? resolveOAuthRequestedScopeSnapshot(row.scopes, [])
        : (row.scopes ?? new URL(row.url).searchParams.get("scope") ?? "")
            .split(/\s+/u)
            .filter(Boolean);
    return {
      target,
      source: row.source,
      connector: row.displayName ?? row.slug ?? id,
      authMethod: connectorAuthMethodIdSchema.parse(row.method),
      family: row.family,
      account: row.account,
      scopes: [...scopes],
    };
  },
);

interface Confirmation {
  readonly id: string;
  readonly family: Family;
  readonly account: ConnectorAccountMutationIntent;
  readonly authMethod: string;
  readonly target:
    | { readonly slug: string }
    | { readonly customId: string; readonly storageVersion: number };
}

// The owning start route has already applied step-up and current method visibility.
// The same conditional write admits one browser, without renewing the deadline.
export const confirmConnectorAuthorization$ = command(
  async (
    { get, set },
    { id, family, account, authMethod, target }: Confirmation,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const proof = set(prepareConnectorBinding$, {
      family,
      completion: { mode: "web" },
    });
    if (!proof.ok) {
      return proof.response;
    }
    const db = set(writeDb$);
    const [approved] = await db
      .update(attempts)
      .set({ completionBinding: proof.binding })
      .where(
        and(
          pendingAttempt(auth, id),
          sql`${attempts.completionBinding}->>'family' = ${family}`,
          eq(attempts.authMethod, authMethod),
          eq(attempts.accountMutation, account),
          "slug" in target
            ? eq(attempts.connectorSlug, target.slug)
            : and(
                eq(attempts.customConnectorId, target.customId),
                eq(attempts.storageVersion, target.storageVersion),
              ),
          account.intent === "reconnect"
            ? exists(
                db
                  .select({ id: connectors.id })
                  .from(connectors)
                  .where(
                    and(
                      eq(connectors.id, account.connectionId),
                      eq(connectors.userId, auth.userId),
                      eq(connectors.orgId, auth.orgId),
                      "slug" in target
                        ? eq(connectors.connectorSlug, target.slug)
                        : eq(connectors.customConnectorId, target.customId),
                    ),
                  ),
              )
            : undefined,
        ),
      )
      .returning({ authorizationUrl: attempts.authorizationUrl });
    signal.throwIfAborted();
    if (!approved?.authorizationUrl) {
      return badRequestMessage("Invalid or expired connector authorization");
    }
    set(setConnectorProofCookie$, id, proof.cookie);
    return {
      status: 200 as const,
      body: {
        result: "authorization" as const,
        authorizationUrl: approved.authorizationUrl,
        oauthAttemptId: id,
        connectionId: connectorOAuthAccountIds(family, account, id)
          .connectionId,
      },
    };
  },
);
