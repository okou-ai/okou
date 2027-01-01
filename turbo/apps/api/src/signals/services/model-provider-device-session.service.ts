import { modelProviderAuthSessions as sessions } from "@okouai/db/schema/model-provider-auth-session";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import {
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { safeJsonParse, safeSync, tapError } from "../utils";
import {
  decryptPersistentSecretValue,
  decryptSecretValue,
  encryptPersistentSecretValue,
  encryptSecretValue,
} from "./crypto.utils";
import type { PersonalProviderAccountMutation } from "./model-provider-account.service";

export const deviceProviders = {
  "claude-code": {
    connectorType: "claude-code-oauth-token",
    source: "claude-code-device-auth",
  },
  grok: { connectorType: "grok", source: "grok-device-auth" },
  codex: { connectorType: "codex-oauth-token", source: "codex-device-auth" },
  antigravity: {
    connectorType: "antigravity",
    source: "antigravity-device-auth",
  },
} as const;

export type DeviceProvider = keyof typeof deviceProviders;
export interface DeviceOwner {
  readonly provider: DeviceProvider;
  readonly orgId: string;
  readonly userId: string;
}

export interface DeviceSession extends DeviceOwner {
  readonly id: string;
}

const sessionTokenSchema = object({ version: literal(1), sessionId: uuid() });
const accountFields = {
  version: literal(1),
  mode: zEnum(["add", "reconnect"]).optional(),
  modelProviderId: uuid().optional(),
} as const;
const pkceFields = {
  state: string().min(1),
  codeVerifier: string().min(1),
} as const;

// The v1 Google payload has no type or scope fields.
// Select the schema by the authenticated route.
export const stateSchemas = {
  antigravity: object({ ...accountFields, ...pkceFields }),
  "claude-code": object({
    ...accountFields,
    type: literal("claude-code"),
    scope: literal("personal"),
    ...pkceFields,
  }),
  grok: object({
    ...accountFields,
    type: literal("grok"),
    clientId: string().min(1),
    deviceCode: string().min(1),
    interval: number().int().positive(),
  }),
  codex: object({
    ...accountFields,
    type: literal("codex"),
    scope: literal("personal"),
    deviceAuthId: string().min(1),
    userCode: string().min(1),
  }),
} as const;

type ProviderState = zInfer<(typeof stateSchemas)[DeviceProvider]>;
export type AccountSelection = Pick<ProviderState, "mode" | "modelProviderId">;

function accountMutation(
  state: AccountSelection,
): PersonalProviderAccountMutation {
  if (state.mode === "reconnect" && state.modelProviderId) {
    return { kind: "reconnect", accountId: state.modelProviderId };
  }
  return state.mode === "add" ? { kind: "add" } : { kind: "replace-active" };
}

export function deviceAccount<P extends DeviceProvider>(
  session: Omit<DeviceSession, "provider"> & { readonly provider: P },
  state: AccountSelection,
): {
  orgId: string;
  userId: string;
  type: (typeof deviceProviders)[P]["connectorType"];
  authSession: {
    id: string;
    userId: string;
    source: (typeof deviceProviders)[P]["source"];
  };
  mode: PersonalProviderAccountMutation;
} {
  const { id, orgId, userId, provider } = session;
  const { connectorType, source } = deviceProviders[provider];
  return {
    orgId,
    userId,
    type: connectorType,
    authSession: { id, userId, source },
    mode: accountMutation(state),
  };
}

export type DeviceAccount = ReturnType<
  typeof deviceAccount<Exclude<DeviceProvider, "grok">>
>;

export const sessionLabel = {
  antigravity: "Sign-in",
  "claude-code": "Claude Code device auth session",
  codex: "Codex device auth session",
  grok: "Grok sign-in",
} as const;

function ownerWhere({ orgId, userId, provider }: DeviceOwner) {
  const { connectorType, source } = deviceProviders[provider];
  return and(
    eq(sessions.orgId, orgId),
    eq(sessions.userId, userId),
    eq(sessions.connectorType, connectorType),
    eq(sessions.source, source),
  );
}

function sessionWhere(session: DeviceSession) {
  return and(eq(sessions.id, session.id), ownerWhere(session));
}

function active() {
  return inArray(sessions.status, [
    "initializing",
    "awaiting_user_approval",
    "completing",
  ]);
}

// A successful import is committed only by the credential publication statement.
function terminalSet(
  provider: DeviceProvider,
  status: "cancelled" | "expired" | "error",
  message: string | null,
  now = nowDate(),
) {
  return {
    status,
    approvalUrl: null,
    encryptedProviderState: null,
    errorMessage:
      message === "" && provider !== "antigravity"
        ? null
        : (message?.slice(0, 500) ?? null),
    cancelledAt: status === "cancelled" ? now : null,
    updatedAt: now,
    ...(provider === "antigravity"
      ? {}
      : { verificationCode: null, completedAt: null }),
  };
}

export interface DeviceAuthFailure {
  readonly message: string;
  readonly code?: "CODEX_UNSUPPORTED_REGION";
}

export const failDeviceSession$ = command(
  async (
    { set },
    session: DeviceSession,
    failure: DeviceAuthFailure,
    signal: AbortSignal,
  ) => {
    const { message, code } = failure;
    await set(writeDb$)
      .update(sessions)
      .set(terminalSet(session.provider, "error", message))
      .where(and(sessionWhere(session), active()));
    signal.throwIfAborted();
    return { status: "error", message, code } as const;
  },
);

function cancelled(provider: DeviceProvider) {
  return terminalSet(
    provider,
    "cancelled",
    `${sessionLabel[provider]} was cancelled`,
  );
}

export const cancelAbortedDeviceSession$ = command(
  async ({ set }, session: DeviceSession) => {
    await set(writeDb$)
      .update(sessions)
      .set(cancelled(session.provider))
      .where(and(sessionWhere(session), active()));
  },
);

export function deviceSessionToken(id: string) {
  return encryptSecretValue(JSON.stringify({ version: 1, sessionId: id }));
}

function decodeSession(owner: DeviceOwner, token: string) {
  const decoded = safeSync(() => {
    return sessionTokenSchema.safeParse(
      safeJsonParse(decryptSecretValue(token)),
    );
  });
  if ("error" in decoded || !decoded.ok.success) {
    const message =
      owner.provider === "antigravity"
        ? "Invalid sign-in session"
        : `Invalid ${sessionLabel[owner.provider]} token`;
    return { status: "invalid_token", message } as const;
  }
  return {
    status: "decoded",
    session: { ...owner, id: decoded.ok.data.sessionId },
  } as const;
}

function missing(provider: DeviceProvider) {
  const message =
    provider === "antigravity"
      ? "Sign-in session not found"
      : `${sessionLabel[provider]} not found`;
  return { status: "forbidden", message } as const;
}

export const cancelDeviceSession$ = command(
  async ({ set }, owner: DeviceOwner, token: string, signal: AbortSignal) => {
    const decoded = decodeSession(owner, token);
    if (decoded.status !== "decoded") {
      return decoded;
    }
    const db = set(writeDb$);
    const owned = sessionWhere(decoded.session);
    // PostgreSQL executes the modifying CTE once. The outer read confirms
    // ownership even on a retry after the session has already ended.
    const cancel = db
      .$with("cancel_active")
      .as(
        db
          .update(sessions)
          .set(cancelled(owner.provider))
          .where(and(owned, active()))
          .returning({ id: sessions.id }),
      );
    const [row] = await db
      .with(cancel)
      .select({ id: sessions.id })
      .from(sessions)
      .where(owned)
      .limit(1);
    signal.throwIfAborted();
    return row ? ({ status: "cancelled" } as const) : missing(owner.provider);
  },
);

export const deviceSessionTtlSeconds = 15 * 60;

export async function encryptDeviceState(
  owner: DeviceOwner,
  state: ProviderState,
) {
  return await encryptPersistentSecretValue(JSON.stringify(state), {
    orgId: owner.orgId,
    userId: owner.userId,
  });
}

export const createDeviceSession$ = command(
  async (
    { set },
    owner: DeviceOwner,
    approval: {
      approvalUrl: string;
      encryptedProviderState: string;
      expiresAt?: Date;
    } | null,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, provider } = owner;
    const now = nowDate();
    const db = set(writeDb$);
    const message =
      provider === "antigravity"
        ? "Superseded by a new sign-in"
        : `${sessionLabel[provider]} was superseded`;
    await db
      .update(sessions)
      .set(terminalSet(provider, "cancelled", message, now))
      .where(and(ownerWhere(owner), active()));
    signal.throwIfAborted();
    return await db
      .insert(sessions)
      .values({
        orgId,
        userId,
        ...deviceProviders[provider],
        ...(approval
          ? { status: "awaiting_user_approval" as const, ...approval }
          : { status: "initializing" as const }),
        updatedAt: now,
        expiresAt:
          approval?.expiresAt ??
          new Date(now.getTime() + deviceSessionTtlSeconds * 1000),
      })
      .returning({ id: sessions.id });
  },
);

export const awaitDeviceApproval$ = command(
  async (
    { set },
    session: DeviceSession,
    approvalUrl: string,
    state: Extract<ProviderState, { scope: "personal" }>,
  ) => {
    const encryptedProviderState = await encryptDeviceState(session, state);
    const [row] = await set(writeDb$)
      .update(sessions)
      .set({
        status: "awaiting_user_approval",
        approvalUrl,
        verificationCode: state.type === "codex" ? state.userCode : null,
        encryptedProviderState,
        updatedAt: nowDate(),
      })
      .where(and(sessionWhere(session), eq(sessions.status, "initializing")))
      .returning({ expiresAt: sessions.expiresAt });
    if (!row) {
      throw new Error(`Failed to update ${sessionLabel[session.provider]}`);
    }
    return row.expiresAt;
  },
);

export const loadPendingDeviceSession$ = command(
  async ({ set }, owner: DeviceOwner, token: string, signal: AbortSignal) => {
    const { provider, orgId, userId } = owner;
    const decoded = decodeSession(owner, token);
    if (decoded.status !== "decoded") {
      return provider === "antigravity"
        ? ({ status: "session_ended", message: decoded.message } as const)
        : decoded;
    }
    const { session } = decoded;
    const db = set(writeDb$);
    const [row] = await db
      .select({
        status: sessions.status,
        updatedAt: sessions.updatedAt,
        expiresAt: sessions.expiresAt,
        errorMessage: sessions.errorMessage,
        encryptedProviderState: sessions.encryptedProviderState,
      })
      .from(sessions)
      .where(sessionWhere(session))
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return missing(provider);
    }
    if (row.expiresAt.getTime() <= nowDate().getTime()) {
      await db
        .update(sessions)
        .set(terminalSet(provider, "expired", null))
        .where(and(sessionWhere(session), active()));
      signal.throwIfAborted();
      return provider === "antigravity"
        ? ({
            status: "session_ended",
            message: "Sign-in expired. Start again.",
          } as const)
        : ({
            status: "expired",
            message: `${sessionLabel[provider]} expired`,
          } as const);
    }
    if (row.status !== "awaiting_user_approval") {
      switch (provider) {
        case "codex": {
          return { status: "pending", errorMessage: row.errorMessage } as const;
        }
        case "claude-code": {
          return {
            status: "invalid_token",
            message: "Claude Code device auth session is not ready",
          } as const;
        }
        case "grok":
        case "antigravity": {
          return {
            status: "session_ended",
            message: "Sign-in is not pending",
          } as const;
        }
      }
    }
    const decrypted = row.encryptedProviderState
      ? await tapError(
          decryptPersistentSecretValue(row.encryptedProviderState, {
            orgId,
            userId,
          }),
        )
      : null;
    signal.throwIfAborted();
    return {
      status: "ready",
      session,
      updatedAt: row.updatedAt,
      payload: decrypted ? safeJsonParse(decrypted) : undefined,
    } as const;
  },
);

export const claimDeviceSession$ = command(
  async (
    { set },
    session: DeviceSession & { readonly updatedAt?: Date },
    signal: AbortSignal,
  ) => {
    const claimed = await set(writeDb$)
      .update(sessions)
      .set({ status: "completing", updatedAt: nowDate() })
      .where(
        and(
          sessionWhere(session),
          eq(sessions.status, "awaiting_user_approval"),
          session.updatedAt
            ? eq(sessions.updatedAt, session.updatedAt)
            : undefined,
        ),
      );
    signal.throwIfAborted();
    return Boolean(claimed.rowCount);
  },
);

// RFC 8628 polls can return pending after the token endpoint has been claimed.
// A concurrent cancel or replacement must never be changed back to pending.
export const resumeGrokPoll$ = command(
  async (
    { set },
    session: DeviceSession,
    slowerState: zInfer<typeof stateSchemas.grok> | undefined,
    signal: AbortSignal,
  ) => {
    const encryptedProviderState = slowerState
      ? await encryptDeviceState(session, slowerState)
      : undefined;
    signal.throwIfAborted();
    const result = await set(writeDb$)
      .update(sessions)
      .set({
        status: "awaiting_user_approval",
        encryptedProviderState,
        updatedAt: nowDate(),
      })
      .where(and(sessionWhere(session), eq(sessions.status, "completing")));
    signal.throwIfAborted();
    return Boolean(result.rowCount);
  },
);
