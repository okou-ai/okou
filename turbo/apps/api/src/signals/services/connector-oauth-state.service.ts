import { command, computed, type Computed } from "ccstate";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorOauthStates } from "@okouai/db/schema/connector-oauth-state";
import { and, eq, gt, isNotNull, isNull, sql, type SQL } from "drizzle-orm";
import { array, enum as zEnum, object, string } from "zod";
import {
  pgBooleanDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";

import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { storedConnectorAccountMutationSelection } from "./connector-account-mutation.service";

const storedOAuthStateSelection = Object.freeze({
  id: connectorOauthStates.id,
  state: connectorOauthStates.state,
  connectorSlug: connectorOauthStates.connectorSlug,
  customConnectorId: connectorOauthStates.customConnectorId,
  storageVersion: connectorOauthStates.storageVersion,
  authMethod: connectorOauthStates.authMethod,
  userId: connectorOauthStates.userId,
  orgId: connectorOauthStates.orgId,
  redirectUri: connectorOauthStates.redirectUri,
  authorizationUrl: connectorOauthStates.authorizationUrl,
  oauthRequestedScopes: connectorOauthStates.oauthRequestedScopes,
  codeVerifier: connectorOauthStates.codeVerifier,
  oauthContext: connectorOauthStates.oauthContext,
  accountMutation: storedConnectorAccountMutationSelection(
    connectorOauthStates.accountMutation,
  ),
  createdAt: connectorOauthStates.createdAt,
  expiresAt: connectorOauthStates.expiresAt,
  consumedAt: connectorOauthStates.consumedAt,
});

type StoredOAuthStateRow = Pick<
  typeof connectorOauthStates.$inferSelect,
  keyof typeof storedOAuthStateSelection
>;

export type StoredBuiltinOAuthState = Omit<
  StoredOAuthStateRow,
  "connectorSlug" | "customConnectorId" | "storageVersion"
> & {
  readonly connectorSlug: ConnectorSlug;
  readonly customConnectorId: null;
  readonly storageVersion: null;
};

export type StoredCustomConnectorOAuthState = Omit<
  StoredOAuthStateRow,
  "authMethod" | "connectorSlug" | "customConnectorId"
> & {
  readonly connectorSlug: null;
  readonly customConnectorId: string;
};

type BuiltinOAuthStateTarget = {
  readonly kind: "builtin";
  readonly connectorSlug: ConnectorSlug;
};

type CustomOAuthStateTarget = {
  readonly kind: "custom";
};

type OAuthStateTarget = BuiltinOAuthStateTarget | CustomOAuthStateTarget;

type ConnectorOAuthStateClaimResult<TState> =
  | { readonly kind: "missing" }
  | { readonly kind: "invalid" }
  | { readonly kind: "usable"; readonly state: TState };

type CustomConnectorOAuthStateReadResult =
  | { readonly kind: "missing" }
  | { readonly kind: "invalid" }
  | {
      readonly kind: "usable";
      readonly state: StoredCustomConnectorOAuthState;
    };

type ConnectorOAuthStateStatus =
  | { readonly kind: "missing" }
  | { readonly kind: "invalid" }
  | { readonly kind: "usable" };

export const insertConnectorOAuthState$ = command(
  async (
    { set },
    values: typeof connectorOauthStates.$inferInsert,
    signal: AbortSignal,
  ): Promise<string> => {
    const db = set(writeDb$);
    const [oauthState] = await db
      .insert(connectorOauthStates)
      .values(values)
      .returning({ id: connectorOauthStates.id });
    signal.throwIfAborted();
    if (!oauthState) {
      throw new Error("Failed to create connector OAuth state");
    }
    return oauthState.id;
  },
);

function oauthStateTargetConditions(
  target: OAuthStateTarget,
): readonly [SQL, SQL] {
  if (target.kind === "builtin") {
    return [
      eq(connectorOauthStates.connectorSlug, target.connectorSlug),
      isNull(connectorOauthStates.customConnectorId),
    ] as const;
  }
  return [
    isNull(connectorOauthStates.connectorSlug),
    isNotNull(connectorOauthStates.customConnectorId),
  ] as const;
}

function matchesOAuthStateTarget(
  state: Pick<StoredOAuthStateRow, "connectorSlug" | "customConnectorId">,
  target: OAuthStateTarget,
): boolean {
  if (target.kind === "builtin") {
    return (
      state.connectorSlug === target.connectorSlug &&
      state.customConnectorId === null
    );
  }
  return state.connectorSlug === null && state.customConnectorId !== null;
}

function narrowStoredOAuthState(
  state: StoredOAuthStateRow,
  target: BuiltinOAuthStateTarget,
): StoredBuiltinOAuthState | null;
function narrowStoredOAuthState(
  state: StoredOAuthStateRow,
  target: CustomOAuthStateTarget,
): StoredCustomConnectorOAuthState | null;
function narrowStoredOAuthState(
  state: StoredOAuthStateRow,
  target: OAuthStateTarget,
): StoredBuiltinOAuthState | StoredCustomConnectorOAuthState | null;
function narrowStoredOAuthState(
  state: StoredOAuthStateRow,
  target: OAuthStateTarget,
): StoredBuiltinOAuthState | StoredCustomConnectorOAuthState | null {
  if (!matchesOAuthStateTarget(state, target)) {
    return null;
  }
  if (target.kind === "builtin") {
    if (state.connectorSlug === null || state.storageVersion !== null) {
      return null;
    }
    return {
      ...state,
      connectorSlug: state.connectorSlug,
      customConnectorId: null,
      storageVersion: null,
    };
  }
  if (state.customConnectorId === null) {
    return null;
  }
  const { authMethod: _authMethod, ...customState } = state;
  return {
    ...customState,
    connectorSlug: null,
    customConnectorId: state.customConnectorId,
  };
}

export const getConnectorOAuthStateStatus$ = command(
  async (
    { set },
    args: {
      readonly state: string;
      readonly target: OAuthStateTarget;
      readonly unboundOnly?: boolean;
    },
    signal: AbortSignal,
  ): Promise<ConnectorOAuthStateStatus> => {
    const db = set(writeDb$);
    const [storedState] = await db
      .select({
        connectorSlug: connectorOauthStates.connectorSlug,
        customConnectorId: connectorOauthStates.customConnectorId,
        consumedAt: connectorOauthStates.consumedAt,
        expiresAt: connectorOauthStates.expiresAt,
      })
      .from(connectorOauthStates)
      .where(
        and(
          eq(connectorOauthStates.state, args.state),
          args.unboundOnly
            ? isNull(connectorOauthStates.completionBinding)
            : undefined,
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!storedState) {
      return { kind: "missing" };
    }

    if (
      !matchesOAuthStateTarget(storedState, args.target) ||
      storedState.consumedAt ||
      storedState.expiresAt <= nowDate()
    ) {
      return { kind: "invalid" };
    }

    return { kind: "usable" };
  },
);

const claimOAuthStateRow$ = command(
  async (
    { set },
    args: { readonly state: string; readonly target: OAuthStateTarget },
    signal: AbortSignal,
  ): Promise<ConnectorOAuthStateClaimResult<StoredOAuthStateRow>> => {
    const db = set(writeDb$);
    const [claimedState] = await db
      .delete(connectorOauthStates)
      .where(
        and(
          eq(connectorOauthStates.state, args.state),
          ...oauthStateTargetConditions(args.target),
          isNull(connectorOauthStates.completionBinding),
          isNull(connectorOauthStates.consumedAt),
          gt(connectorOauthStates.expiresAt, nowDate()),
        ),
      )
      .returning(storedOAuthStateSelection);
    signal.throwIfAborted();
    if (claimedState) {
      return { kind: "usable", state: claimedState };
    }
    const [existingState] = await db
      .select({ id: connectorOauthStates.id })
      .from(connectorOauthStates)
      .where(eq(connectorOauthStates.state, args.state))
      .limit(1);
    signal.throwIfAborted();
    return existingState ? { kind: "invalid" } : { kind: "missing" };
  },
);

const bindingDecoder = zodDriverValueDecoder(
  object({
    family: zEnum(["builtin", "openid", "automatic", "custom"]),
    mode: zEnum(["web", "native", "sdk"]),
    proofHash: string(),
  }),
);

const returnsDecoder = zodDriverValueDecoder(
  array(
    object({
      ticketHash: string(),
      encryptedResult: string(),
    }),
  ).nullable(),
);

const boundOAuthSelection = Object.freeze({
  id: connectorOauthStates.id,
  state: connectorOauthStates.state,
  connectorSlug: connectorOauthStates.connectorSlug,
  customConnectorId: connectorOauthStates.customConnectorId,
  binding: sql`${connectorOauthStates.completionBinding}`.mapWith(
    bindingDecoder,
  ),
});

export const hasReturnCapacity = sql`coalesce(jsonb_array_length(${connectorOauthStates.pendingReturns}), 0) < 8`;

export const readReturnTarget$ = command(
  async ({ set }, state: string, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .select({
        ...boundOAuthSelection,
        hasCapacity: hasReturnCapacity.mapWith(pgBooleanDecoder),
      })
      .from(connectorOauthStates)
      .where(
        and(
          eq(connectorOauthStates.state, state),
          isNotNull(connectorOauthStates.completionBinding),
          sql`${connectorOauthStates.completionBinding}->>'mode' <> 'confirmation'`,
          isNull(connectorOauthStates.consumedAt),
          gt(connectorOauthStates.expiresAt, nowDate()),
        ),
      );
    signal.throwIfAborted();
    return row;
  },
);

interface CompletionIdentity {
  readonly attemptId: string;
  readonly userId: string;
  readonly orgId: string;
}

function liveAttempt(identity: CompletionIdentity) {
  return and(
    eq(connectorOauthStates.id, identity.attemptId),
    eq(connectorOauthStates.userId, identity.userId),
    eq(connectorOauthStates.orgId, identity.orgId),
    isNotNull(connectorOauthStates.completionBinding),
    sql`${connectorOauthStates.completionBinding}->>'mode' <> 'confirmation'`,
    isNull(connectorOauthStates.consumedAt),
    gt(connectorOauthStates.expiresAt, nowDate()),
  );
}

export const readBoundOAuthAttempt$ = command(
  async ({ set }, identity: CompletionIdentity, signal: AbortSignal) => {
    const [row] = await set(writeDb$)
      .select({
        ...storedOAuthStateSelection,
        ...boundOAuthSelection,
        pendingReturns: sql`${connectorOauthStates.pendingReturns}`.mapWith(
          returnsDecoder,
        ),
      })
      .from(connectorOauthStates)
      .where(liveAttempt(identity));
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const target =
      row.connectorSlug === null
        ? ({ kind: "custom" } as const)
        : ({ kind: "builtin", connectorSlug: row.connectorSlug } as const);
    const { binding, pendingReturns, ...state } = row;
    const stored = narrowStoredOAuthState(state, target);
    return (
      stored && {
        stored,
        binding,
        pendingReturns,
      }
    );
  },
);

// The provider result is checked before this point. Recheck the live owner,
// proof and exact ticket under the row lock. Deleting the attempt invalidates
// every sibling ticket without a separate transaction or cleanup task.
export const claimBoundOAuthAttempt$ = command(
  async (
    { set },
    args: CompletionIdentity & {
      readonly stored:
        StoredBuiltinOAuthState | StoredCustomConnectorOAuthState;
      readonly binding: NonNullable<
        typeof connectorOauthStates.$inferSelect.completionBinding
      >;
      readonly ticketHash: string | undefined;
    },
    signal: AbortSignal,
  ) => {
    const { stored, binding, ticketHash } = args;
    if (binding.mode !== "sdk" && !ticketHash) {
      return false;
    }
    const [winner] = await set(writeDb$)
      .delete(connectorOauthStates)
      .where(
        and(
          liveAttempt(args),
          eq(connectorOauthStates.state, stored.state),
          eq(connectorOauthStates.completionBinding, binding),
          stored.connectorSlug === null
            ? eq(
                connectorOauthStates.customConnectorId,
                stored.customConnectorId,
              )
            : eq(connectorOauthStates.connectorSlug, stored.connectorSlug),
          binding.mode === "sdk"
            ? undefined
            : sql`${connectorOauthStates.pendingReturns} @> ${JSON.stringify([{ ticketHash }])}::jsonb`,
        ),
      )
      .returning({ id: connectorOauthStates.id });
    signal.throwIfAborted();
    return !!winner;
  },
);

function narrowClaimedOAuthState<TState>(
  claimed: ConnectorOAuthStateClaimResult<StoredOAuthStateRow>,
  kind: OAuthStateTarget["kind"],
  narrow: (row: StoredOAuthStateRow) => TState | null,
): ConnectorOAuthStateClaimResult<TState> {
  if (claimed.kind !== "usable") {
    return claimed;
  }
  const narrowed = narrow(claimed.state);
  if (!narrowed) {
    throw new Error(`Claimed ${kind} OAuth state has invalid identity`);
  }
  return { kind: "usable", state: narrowed };
}

export const claimCustomConnectorOAuthState$ = command(
  async (
    { set },
    state: string,
    signal: AbortSignal,
  ): Promise<
    ConnectorOAuthStateClaimResult<StoredCustomConnectorOAuthState>
  > => {
    const target = { kind: "custom" } as const;
    return narrowClaimedOAuthState(
      await set(claimOAuthStateRow$, { state, target }, signal),
      target.kind,
      (row) => {
        return narrowStoredOAuthState(row, target);
      },
    );
  },
);

export const claimBuiltinConnectorOAuthState$ = command(
  async (
    { set },
    args: { readonly state: string; readonly connectorSlug: ConnectorSlug },
    signal: AbortSignal,
  ): Promise<ConnectorOAuthStateClaimResult<StoredBuiltinOAuthState>> => {
    const target = {
      kind: "builtin",
      connectorSlug: args.connectorSlug,
    } as const;
    return narrowClaimedOAuthState(
      await set(claimOAuthStateRow$, { state: args.state, target }, signal),
      target.kind,
      (row) => {
        return narrowStoredOAuthState(row, target);
      },
    );
  },
);

export function customConnectorOAuthStateByState(
  state$: Computed<string | undefined>,
): Computed<Promise<StoredOAuthStateRow | undefined>> {
  return computed(async (get) => {
    const state = get(state$);
    if (!state) {
      return undefined;
    }
    const db = get(db$);
    const [storedState] = await db
      .select(storedOAuthStateSelection)
      .from(connectorOauthStates)
      .where(
        and(
          eq(connectorOauthStates.state, state),
          isNull(connectorOauthStates.completionBinding),
        ),
      )
      .limit(1);
    return storedState;
  });
}

export function customConnectorOAuthStatePreview(
  storedState: StoredOAuthStateRow | undefined,
): CustomConnectorOAuthStateReadResult {
  if (!storedState) {
    return { kind: "missing" };
  }
  const narrowed = narrowStoredOAuthState(storedState, { kind: "custom" });
  if (
    !narrowed ||
    storedState.consumedAt ||
    storedState.expiresAt <= nowDate()
  ) {
    return { kind: "invalid" };
  }
  return { kind: "usable", state: narrowed };
}
