import { randomBytes } from "node:crypto";
import { command } from "ccstate";
import { TEAMS_FILE_SCOPES } from "./teams-file-connector";
import { number, object, string, enum as zEnum } from "zod";

import { connectorOAuthStateExpiresAt } from "../../lib/connector-oauth-state";
import { safeJsonParse } from "../utils";
import { resolveOAuthRequestedScopeSnapshot } from "./connector-oauth-scope-snapshot.service";
import {
  claimBuiltinConnectorOAuthState$,
  claimCustomConnectorOAuthState$,
  insertConnectorOAuthState$,
} from "./connector-oauth-state.service";

type TeamsOAuthPurpose = "teams-start" | "teams-callback";

// Keep identity and installation links in their original state namespace during
// rollout. Only the custom connector callback can persist file credentials.
const identityStateSlug = "microsoft-365";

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
      readonly files?: {
        readonly id: string;
        readonly storageVersion: number;
        readonly updatedAt: Date;
        readonly clientId: string;
      };
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const { files } = args;
    const state = `${args.purpose}.${files ? "files." : ""}${randomBytes(32).toString("hex")}`;
    await set(
      insertConnectorOAuthState$,
      {
        state,
        ...(files
          ? {
              customConnectorId: files.id,
              storageVersion: files.storageVersion,
            }
          : { connectorSlug: identityStateSlug }),
        authMethod: args.purpose,
        userId: args.userId,
        orgId: args.orgId,
        redirectUri: args.redirectUri,
        oauthClientId: files?.clientId,
        oauthRequestedScopes: files ? JSON.stringify(TEAMS_FILE_SCOPES) : null,
        oauthContext: JSON.stringify({
          prompt: args.prompt,
          flow: args.flow,
          definitionUpdatedAt: files?.updatedAt.getTime(),
        }),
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
    const managed = args.state.startsWith("teams-callback.files.");
    const claimed = managed
      ? await set(claimCustomConnectorOAuthState$, args.state, signal)
      : await set(
          claimBuiltinConnectorOAuthState$,
          { state: args.state, connectorSlug: identityStateSlug },
          signal,
        );
    if (
      claimed.kind !== "usable" ||
      ("authMethod" in claimed.state &&
        claimed.state.authMethod !== args.purpose)
    ) {
      return null;
    }
    const context = object({
      prompt: string().nullable(),
      definitionUpdatedAt: number().optional(),
      flow: zEnum(["connect", "install"]).optional(),
    }).parse(safeJsonParse(claimed.state.oauthContext ?? ""));
    const { customConnectorId, storageVersion, oauthClientId } = claimed.state;
    const files =
      customConnectorId &&
      storageVersion &&
      oauthClientId &&
      context.definitionUpdatedAt !== undefined
        ? {
            connectorId: customConnectorId,
            storageVersion,
            clientId: oauthClientId,
            definitionUpdatedAt: new Date(context.definitionUpdatedAt),
          }
        : null;
    if (managed !== Boolean(files)) {
      return null;
    }
    return {
      userId: claimed.state.userId,
      orgId: claimed.state.orgId,
      redirectUri: claimed.state.redirectUri,
      files,
      requestedScopes: resolveOAuthRequestedScopeSnapshot(
        claimed.state.oauthRequestedScopes,
        [],
      ),
      prompt: context.prompt,
      flow: context.flow,
    };
  },
);
