import { command } from "ccstate";
import { v5 as uuidv5 } from "uuid";
import { and, eq, gt, inArray, isNull, or } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { array, string } from "zod";
import type {
  ChatAction,
  ChatActionDialog,
} from "@okouai/api-contracts/contracts/chat-actions";
import type { WorkspaceOAuth } from "@okouai/api-contracts/validators/workspace-operation";
import { builtinMcpConnectors$ } from "./run-mcp-connectors.service";
import {
  workspaceServices,
  workspaceReplacements,
} from "@okouai/connectors/connector-catalog/artifacts/google-workspace";
import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants as grants } from "@okouai/db/schema/connector-permission-grant";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { safeJsonParse } from "../utils";
import type { ActionOwner } from "./chat-action-continuation";
import {
  chatConnectorExecutionFromRows,
  chatConnectorExecutionReadPlan,
} from "./chat-connector-execution";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { workspaceMcpOnly } from "./google-workspace-access";
import { operationDetails, workspacePlan } from "./workspace-operation";

export type WorkspaceRequest = Extract<
  ChatAction,
  { actionType: "google.workspace" }
>;
export const workspaceGrants = {
  "google-contacts": { scope: "contacts", name: "GOOGLE_CONTACTS_TOKEN" },
  "google-calendar": { scope: "calendar", name: "GOOGLE_CALENDAR_TOKEN" },
  "google-drive": { scope: "drive", name: "GOOGLE_DRIVE_TOKEN" },
  "google-sheets": { scope: "spreadsheets", name: "GOOGLE_SHEETS_TOKEN" },
} as const;
export function workspaceScope(slug: WorkspaceOAuth["connectorSlug"]) {
  return "https://www.googleapis.com/auth/" + workspaceGrants[slug].scope;
}

function workspaceSource(request: WorkspaceRequest) {
  return workspaceReplacements.get(
    workspacePlan(request.arguments.operation).connector,
  );
}

export const admittedWorkspaceAction$ = command(
  async ({ get }, request: WorkspaceRequest, signal: AbortSignal) => {
    const slug = workspaceSource(request);
    if (!slug) {
      return false;
    }
    const accounts = await get(builtinMcpConnectors$);
    signal.throwIfAborted();
    return accounts.some((account) => {
      return (
        account.slug === slug &&
        account.endpoint === workspaceServices[slug].endpoint &&
        account.connectionId === request.arguments.connectionId &&
        account.runtimeAvailable &&
        account.connectionStatus === "connected"
      );
    });
  },
);

function hasScope(
  scopes: string | null,
  connector: WorkspaceOAuth["connectorSlug"],
) {
  const granted = array(string()).safeParse(safeJsonParse(scopes ?? "")).data;
  return granted?.includes(workspaceScope(connector));
}

export function reviewAccess(dialog: ChatActionDialog | undefined) {
  return dialog?.actions.find((item) => {
    return item.id === "workspace";
  })?.oauth;
}

// Bind to the provider identity without publishing the subject or relying on display copy.
function googleIdentityBinding(
  issuer: string,
  subject: string,
  connectionId: string,
) {
  return uuidv5(JSON.stringify([issuer, subject]), connectionId);
}

function connectionForReview(
  connectorSlug: WorkspaceOAuth["connectorSlug"],
  accountBinding: string,
  match: {
    id: string | null;
    scopes: string | null;
    reconnect: boolean | null;
  },
): WorkspaceOAuth {
  if (!match.id) {
    return { accountBinding, connectorSlug, intent: "add" };
  }
  return {
    accountBinding,
    connectorSlug,
    connectionId: match.id,
    intent:
      match.reconnect || !hasScope(match.scopes, connectorSlug)
        ? "reconnect"
        : "ready",
  };
}

// Preview never resolves a credential. The Chat's selected MCP connection
// determines the Google subject. REST grants cannot be selected by email.
export const workspaceReview$ = command(
  async (
    { set },
    owner: ActionOwner,
    threadId: string | null,
    request: WorkspaceRequest,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!threadId) {
      return;
    }
    const { connectionId, operation } = request.arguments;
    const { connector, title, permissions, warning } = workspacePlan(operation);
    const mcp = workspaceSource(request);
    const features = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    signal.throwIfAborted();
    if (!mcp || !workspaceMcpOnly(features, connector)) {
      return;
    }
    const db = set(writeDb$);
    const rows = await db.select().from(
      chatConnectorExecutionReadPlan(
        {
          kind: "chat",
          chatThreadId: threadId,
          orgId: owner.orgId,
          userId: owner.userId,
        },
        mcp,
      ).as("workspace_accounts"),
    );
    signal.throwIfAborted();
    const [current] = chatConnectorExecutionFromRows(rows).selections;
    if (
      current?.connectionId !== connectionId ||
      (rows[0]?.selectedConnectionId &&
        rows[0].selectedConnectionId !== connectionId)
    ) {
      return;
    }
    const [denied] = await db
      .select({ id: grants.id })
      .from(grants)
      .where(
        and(
          eq(grants.orgId, owner.orgId),
          eq(grants.userId, owner.userId),
          eq(grants.action, "deny"),
          inArray(grants.connectorSlug, [connector, mcp]),
          inArray(grants.permission, [...permissions, operation.kind]),
          or(isNull(grants.expiresAt), gt(grants.expiresAt, nowDate())),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (denied) {
      return;
    }
    const source = alias(connectors, "workspace_source");
    const [match] = await db
      .select({
        issuer: source.externalIssuer,
        subject: source.externalId,
        email: source.externalEmail,
        id: connectors.id,
        allowed: memberConnectorAccountAllowedSql(),
        scopes: connectors.oauthGrantedScopes,
        reconnect: connectors.needsReconnect,
      })
      .from(source)
      .leftJoin(
        connectors,
        and(
          eq(connectors.orgId, source.orgId),
          eq(connectors.userId, source.userId),
          eq(connectors.connectorSlug, connector),
          eq(connectors.authMethod, "oauth"),
          eq(connectors.externalId, source.externalId),
          eq(connectors.externalIssuer, source.externalIssuer),
        ),
      )
      .where(
        and(
          eq(source.id, connectionId),
          eq(source.orgId, owner.orgId),
          eq(source.userId, owner.userId),
          eq(source.connectorSlug, mcp),
          eq(source.authMethod, "oauth"),
          eq(source.needsReconnect, false),
        ),
      );
    signal.throwIfAborted();
    if (!match?.subject || !match.email || (match.id && !match.allowed)) {
      return;
    }
    const accountBinding = googleIdentityBinding(
      match.issuer,
      match.subject,
      connectionId,
    );
    const workspaceOAuth = connectionForReview(
      connector,
      accountBinding,
      match,
    );
    return {
      title,
      connectorTarget: { kind: "builtin", connectorSlug: connector },
      description:
        match.email + " · One request. Only this task receives the result.",
      details: [
        ...(warning ? [warning] : []),
        ...(workspaceOAuth.intent === "ready"
          ? []
          : [
              "Connecting this Google account will also run the action above once.",
            ]),
        ...operationDetails(operation),
      ],
      reviewRequired: true,
      actions: [{ id: "workspace", oauth: workspaceOAuth }, { id: "deny" }],
    };
  },
);
