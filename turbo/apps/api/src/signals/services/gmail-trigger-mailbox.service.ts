import type {
  GmailTriggerMailbox,
  GmailTriggerQuery,
} from "@okouai/api-contracts/contracts/workflows";
import { connectorAuthMethodHasRequiredScopes } from "@okouai/connectors/connector-auth-method";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { and, asc, eq, inArray } from "drizzle-orm";
import { array, string } from "zod";

import { writeDb$ } from "../external/db";
import { resolveStoredBuiltinConnectorRuntimeMethod } from "./builtin-connector-credential-access.service";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import { pinGmailAutomations$ } from "./gmail-automation-account.service";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}

const scopes = array(string());

interface GoogleAccount {
  readonly id: string;
  readonly externalId: string | null;
  readonly externalIssuer: string;
}

function sameMailbox(a: GoogleAccount, b: GoogleAccount) {
  return (
    a.id === b.id ||
    (!!a.externalId &&
      a.externalId === b.externalId &&
      a.externalIssuer === b.externalIssuer)
  );
}

// A trigger selects an existing credential directly. Only use Google's
// stable identity to collapse duplicate choices, never to swap a grant.
export const gmailTriggerAccounts$ = command(
  async ({ set }, owner: Owner, signal: AbortSignal) => {
    if (!(await set(pinGmailAutomations$, owner, signal))) {
      return null;
    }
    const rows = await set(writeDb$)
      .select({
        id: connectors.id,
        slug: connectors.connectorSlug,
        email: connectors.externalEmail,
        externalId: connectors.externalId,
        externalIssuer: connectors.externalIssuer,
        method: connectors.authMethod,
        reconnect: connectors.needsReconnect,
        scopes: connectors.oauthGrantedScopes,
        allowed: memberConnectorAccountAllowedSql(),
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, owner.orgId),
          eq(connectors.userId, owner.userId),
          inArray(connectors.connectorSlug, ["gmail", "google-gmail-mcp"]),
        ),
      )
      .orderBy(asc(connectors.createdAt), asc(connectors.id));
    signal.throwIfAborted();
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      { connectorSlugs: ["gmail", "google-gmail-mcp"] },
      signal,
    );
    signal.throwIfAborted();
    const available: GmailTriggerMailbox[] = [];
    const mailboxes: GmailTriggerMailbox[] = [];
    for (const row of rows) {
      if (!row.allowed || !row.email || !row.slug || row.method !== "oauth") {
        continue;
      }
      const runtime = resolveStoredBuiltinConnectorRuntimeMethod({
        snapshot,
        stored: {
          authMethodId: row.method,
          connectorId: row.id,
          connectorSlug: row.slug,
        },
      });
      if (!runtime) {
        continue;
      }
      const missingScope =
        row.scopes !== null &&
        !connectorAuthMethodHasRequiredScopes(
          runtime.method,
          scopes.parse(JSON.parse(row.scopes)),
        );
      const reconnect = row.reconnect || missingScope;
      const mailbox: GmailTriggerMailbox = {
        id: row.id,
        email: row.email,
        action: reconnect ? "reconnect" : "use",
        ...(reconnect && row.slug === "google-gmail-mcp"
          ? { connectorSlug: row.slug }
          : {}),
      };
      available.push(mailbox);
      if (
        row.slug === "google-gmail-mcp" ||
        !rows.some((other) => {
          return other.slug === "google-gmail-mcp" && sameMailbox(row, other);
        })
      ) {
        mailboxes.push(mailbox);
      }
    }
    return { mailboxes, rows, available };
  },
);

// A previously confirmed MCP watch is still bound after rollout reversal.
// Let only ordinary Gmail accounts use the legacy default-selection path.
const existingMcpBinding$ = command(
  async ({ set }, args: Owner, id: string, signal: AbortSignal) => {
    const [bound] = await set(writeDb$)
      .select({ allowed: memberConnectorAccountAllowedSql() })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, args.orgId),
          eq(connectors.userId, args.userId),
          eq(connectors.id, id),
          eq(connectors.connectorSlug, "google-gmail-mcp"),
        ),
      );
    signal.throwIfAborted();
    if (!bound) {
      return undefined;
    }
    return bound.allowed ? id : null;
  },
);

function hasSingleIdentity(rows: readonly GoogleAccount[], id: string) {
  const source = rows.find((row) => {
    return row.id === id;
  });
  return (
    source &&
    rows.every((row) => {
      return sameMailbox(row, source);
    })
  );
}

export const confirmedGmailAccount$ = command(
  async (
    { set },
    args: Owner & {
      readonly choice?: GmailTriggerQuery;
      readonly requestedEmail?: string;
      readonly boundId?: string | null;
      readonly editing?: boolean;
    },
    signal: AbortSignal,
  ) => {
    const accounts = await set(gmailTriggerAccounts$, args, signal);
    const { gmailSourceId, gmailConnectionId } = args.choice ?? {};
    // The switch can change while Google is open. Never reinterpret a
    // submitted mailbox as the default of a different, legacy session.
    if (!accounts) {
      if (gmailSourceId || gmailConnectionId || args.requestedEmail) {
        return null;
      }
      return args.boundId
        ? set(existingMcpBinding$, args, args.boundId, signal)
        : undefined;
    }
    if (gmailSourceId && gmailSourceId !== gmailConnectionId) {
      return null;
    }
    // Existing listeners, including classic Gmail, stay on their original grant.
    const { rows } = accounts;
    const id = gmailConnectionId ?? args.boundId ?? accounts.mailboxes[0]?.id;
    const mailboxes =
      id === args.boundId ? accounts.available : accounts.mailboxes;
    const ready = mailboxes.find((m) => {
      return (
        m.id === id &&
        m.action === "use" &&
        (!args.requestedEmail ||
          m.email.toLowerCase() === args.requestedEmail.toLowerCase())
      );
    });
    if (!ready) {
      return null;
    }
    if (args.editing) {
      return args.boundId === ready.id ? ready.id : null;
    }
    if (!gmailConnectionId && !args.boundId) {
      // Older clients may proceed only for one unambiguous identity.
      // A detached listener needs a fresh human choice.
      if (args.boundId === null || !hasSingleIdentity(rows, ready.id)) {
        return null;
      }
    }
    return ready.id;
  },
);
