import { connectorNativeAppReturnUrl } from "@okouai/api-contracts/validators/connectors";
import { randomBytes } from "node:crypto";
import { command } from "ccstate";
import { and, eq, gt, isNull, sql } from "drizzle-orm";
import {
  connectorOAuthProviderResultSchema,
  type ConnectorOAuthReturnTarget,
  type ConnectorOAuthCompletionRequest,
} from "@okouai/api-contracts/contracts/connector-oauth-completion";
import type { ConnectorOAuthBinding } from "@okouai/db/jsonb-contracts/connector-oauth";
import { connectorOauthStates } from "@okouai/db/schema/connector-oauth-state";
import {
  pgBooleanDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import {
  connectorOAuthRedirectResponse,
  recordConnectorOAuthEvent,
} from "../../lib/connector-oauth-state";
import { env } from "../../lib/env";
import { nowDate, monotonicNow } from "../../lib/time";
import { setResHeader$ } from "../context/hono";
import { organizationAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";
import { safeJsonParse } from "../utils";
import { connectorHttpsReturn } from "./connector-native-return";
import {
  oauthProofHash,
  readConnectorProofCookie$,
} from "./connector-oauth-binding.service";
import {
  readReturnTarget$,
  hasReturnCapacity,
  readBoundOAuthAttempt$,
} from "./connector-oauth-state.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";

export type ConnectorProviderQuery = Readonly<
  Record<string, string | undefined>
>;

interface ReturnInput {
  readonly target: ConnectorOAuthReturnTarget;
  readonly query: ConnectorProviderQuery;
}

function validResult(
  family: ConnectorOAuthBinding["family"],
  query: ConnectorProviderQuery,
) {
  const openId = Object.keys(query).some((key) => {
    return key.startsWith("openid.");
  });
  if (family === "openid") {
    return (
      !query.code &&
      !query.auth_code &&
      !query.error &&
      (query["openid.mode"] === "cancel" ||
        (query["openid.mode"] === "id_res" &&
          !!query["openid.return_to"] &&
          !!query["openid.sig"]))
    );
  }
  if (openId || (query.auth_code && (family !== "builtin" || query.code))) {
    return false;
  }
  return !!query.error !== !!(query.code ?? query.auth_code);
}

// Limit both KMS work and retained data for each 15-minute attempt. The
// UPDATE repeats the bound so concurrent returns cannot evict older results.
export const stageConnectorReturn$ = command(
  async ({ set }, { target, query }: ReturnInput, signal: AbortSignal) => {
    if (!query.state) {
      return undefined;
    }
    const startedAt = monotonicNow();
    const row = await set(readReturnTarget$, query.state, signal);
    if (!row) {
      return undefined;
    }
    const { family, mode } = row.binding;
    const expected = family === "openid" ? "builtin" : family;
    if (
      !row.hasCapacity ||
      mode === "sdk" ||
      target.kind !== expected ||
      (target.kind === "builtin" &&
        target.connectorSlug !== row.connectorSlug) ||
      !validResult(family, query)
    ) {
      return null;
    }
    const serialized = JSON.stringify(query);
    if (
      Buffer.byteLength(serialized) > 16_384 ||
      !connectorOAuthProviderResultSchema.safeParse(query).success
    ) {
      return null;
    }
    const ticket = randomBytes(32).toString("base64url");
    const encryptedResult = await encryptStoredSecretValue(
      serialized,
      {},
      signal,
    );
    signal.throwIfAborted();
    const entry = { ticketHash: oauthProofHash(ticket), encryptedResult };
    const [written] = await set(writeDb$)
      .update(connectorOauthStates)
      .set({
        pendingReturns: sql`coalesce(${connectorOauthStates.pendingReturns},'[]'::jsonb) || ${JSON.stringify([entry])}::jsonb`,
      })
      .where(
        and(
          eq(connectorOauthStates.id, row.id),
          eq(connectorOauthStates.completionBinding, row.binding),
          gt(connectorOauthStates.expiresAt, nowDate()),
          isNull(connectorOauthStates.consumedAt),
          hasReturnCapacity,
        ),
      )
      .returning({
        // Both custom flows use the same binding. Only their server-written
        // context distinguishes Automatic. Return just that bit for metrics.
        ...(family === "custom" && {
          customAutomatic:
            sql`(${connectorOauthStates.oauthContext}::json ->> 'authMode' = 'automatic') IS TRUE`.mapWith(
              pgBooleanDecoder,
            ),
        }),
        pendingBytes:
          sql`pg_column_size(${connectorOauthStates.pendingReturns})`.mapWith(
            pgIntegerDecoder,
          ),
      });
    signal.throwIfAborted();
    if (!written) {
      return null;
    }
    recordConnectorOAuthEvent({
      phase: "staged",
      family: written.customAutomatic ? "custom-automatic" : family,
      mode,
      pendingBytes: written.pendingBytes,
      elapsedMs: monotonicNow() - startedAt,
    });
    return {
      attemptId: row.id,
      ticket,
      desktopReturn: row.binding.desktopReturn,
      nativeAppReturn:
        mode === "native" ? connectorHttpsReturn(row) : undefined,
    };
  },
);

export const boundConnectorRedirect$ = command(
  async ({ set }, input: ReturnInput, signal: AbortSignal) => {
    if (input.query.responseMode === "json") {
      set(setResHeader$, "Cache-Control", "no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      return {
        status: 200,
        body: {
          status: "error",
          message: "Restart connector authorization in an updated client",
        },
      } as const;
    }
    const result = await set(stageConnectorReturn$, input, signal);
    // Cross from the API host directly to the verified app link. A second
    // same-site navigation in Safari can stay in the browser instead.
    const native = result?.nativeAppReturn;
    const url = native
      ? new URL(connectorNativeAppReturnUrl(native))
      : new URL("/connectors/oauth/return", env("APP_URL"));
    // Fragments stay out of referrers and the next server request.
    url.hash = result
      ? new URLSearchParams({
          ...(native ? {} : { attemptId: result.attemptId }),
          ...(result.desktopReturn && { platform: "desktop" }),
          ticket: result.ticket,
        }).toString()
      : "error=invalid_return";
    const response = connectorOAuthRedirectResponse(url.toString());
    response.headers.set("Cache-Control", "no-store");
    response.headers.set("Referrer-Policy", "no-referrer");
    return response;
  },
);

export const verifyConnectorReturn$ = command(
  async (
    { get, set },
    input: ConnectorOAuthCompletionRequest,
    signal: AbortSignal,
  ) => {
    const { userId, orgId } = get(organizationAuthContext$);
    const identity = { userId, orgId, attemptId: input.attemptId };
    const attempt = await set(readBoundOAuthAttempt$, identity, signal);
    if (!attempt) {
      return null;
    }
    const { binding, stored } = attempt;
    if ((binding.mode === "sdk") !== (input.kind === "sdk")) {
      return null;
    }
    if (binding.mode === "web" && input.proof !== undefined) {
      return null;
    }
    const proof =
      binding.mode === "web"
        ? set(readConnectorProofCookie$, input.attemptId)
        : input.proof;
    if (!proof || oauthProofHash(proof) !== binding.proofHash) {
      return null;
    }

    let query: ConnectorProviderQuery;
    let ticketHash: string | undefined;
    if (input.kind === "return") {
      ticketHash = oauthProofHash(input.ticket);
      const entry = attempt.pendingReturns?.find((item) => {
        return item.ticketHash === ticketHash;
      });
      if (!entry) {
        return null;
      }
      const plaintext = await decryptStoredSecretValue(entry.encryptedResult);
      signal.throwIfAborted();
      query = connectorOAuthProviderResultSchema.parse(
        safeJsonParse(plaintext),
      );
    } else {
      query = input.query;
    }
    if (query.state !== stored.state || !validResult(binding.family, query)) {
      return null;
    }
    return { query, claim: { ...identity, stored, binding, ticketHash } };
  },
);
