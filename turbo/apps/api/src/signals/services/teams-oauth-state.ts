import { randomBytes } from "node:crypto";
import { command } from "ccstate";
import { TEAMS_FILE_SCOPES } from "@okouai/connectors/auth-providers/oauth/microsoft";
import { object, string, enum as zEnum } from "zod";

import { connectorOAuthStateExpiresAt } from "../../lib/connector-oauth-state";
import { safeJsonParse } from "../utils";
import { resolveOAuthRequestedScopeSnapshot } from "./connector-oauth-scope-snapshot.service";
import {
  claimBuiltinConnectorOAuthState$,
  insertConnectorOAuthState$,
} from "./connector-oauth-state.service";

type TeamsOAuthPurpose = "teams-start" | "teams-callback";

export const createTeamsOAuthState$ = command(
  async (
    { set },
    args: {
      readonly purpose: TeamsOAuthPurpose;
      readonly userId: string;
      readonly orgId: string;
      readonly redirectUri: string;
      readonly prompt: string | null;
      readonly flow?: "connect" | "install";
      readonly fileClientId?: string;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const state = `${args.purpose}.${randomBytes(32).toString("hex")}`;
    await set(
      insertConnectorOAuthState$,
      {
        state,
        connectorSlug: "microsoft-365",
        authMethod: args.purpose,
        userId: args.userId,
        orgId: args.orgId,
        redirectUri: args.redirectUri,
        oauthClientId: args.fileClientId,
        oauthRequestedScopes: args.fileClientId
          ? JSON.stringify(TEAMS_FILE_SCOPES)
          : null,
        oauthContext: JSON.stringify({ prompt: args.prompt, flow: args.flow }),
        accountMutation: { intent: "add" },
        expiresAt: connectorOAuthStateExpiresAt(),
      },
      signal,
    );
    return state;
  },
);

export const claimTeamsOAuthState$ = command(
  async (
    { set },
    args: { readonly state: string; readonly purpose: TeamsOAuthPurpose },
    signal: AbortSignal,
  ) => {
    if (!args.state.startsWith(`${args.purpose}.`)) {
      return null;
    }
    const claimed = await set(
      claimBuiltinConnectorOAuthState$,
      { state: args.state, connectorSlug: "microsoft-365" },
      signal,
    );
    if (
      claimed.kind !== "usable" ||
      claimed.state.authMethod !== args.purpose
    ) {
      return null;
    }
    const context = object({
      prompt: string().nullable(),
      flow: zEnum(["connect", "install"]).optional(),
    }).parse(safeJsonParse(claimed.state.oauthContext ?? ""));
    return {
      userId: claimed.state.userId,
      orgId: claimed.state.orgId,
      redirectUri: claimed.state.redirectUri,
      oauthClientId: claimed.state.oauthClientId,
      requestedScopes: resolveOAuthRequestedScopeSnapshot(
        claimed.state.oauthRequestedScopes,
        [],
      ),
      prompt: context.prompt,
      flow: context.flow,
    };
  },
);
