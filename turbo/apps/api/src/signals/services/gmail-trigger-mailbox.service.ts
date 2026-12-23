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

// Only the label and the connection intent leave the server. A Gmail MCP
// connection can identify a mailbox but cannot register its REST watch.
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
      { connectorSlugs: ["gmail"] },
      signal,
    );
    signal.throwIfAborted();
    const mailboxes: GmailTriggerMailbox[] = [];
    for (const row of rows) {
      if (!row.allowed || !row.email) {
        continue;
      }
      if (row.slug === "google-gmail-mcp") {
        if (
          row.externalId &&
          !rows.some((other) => {
            return other.slug === "gmail" && sameMailbox(row, other);
          })
        ) {
          mailboxes.push({ id: row.id, email: row.email, action: "add" });
        }
        continue;
      }
      if (row.method !== "oauth") {
        continue;
      }
      const runtime = resolveStoredBuiltinConnectorRuntimeMethod({
        snapshot,
        stored: {
          authMethodId: row.method,
          connectorId: row.id,
          connectorSlug: "gmail",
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
      mailboxes.push({
        id: row.id,
        email: row.email,
        action: row.reconnect || missingScope ? "reconnect" : "use",
      });
    }
    return { mailboxes, rows };
  },
);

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
      return [gmailSourceId, gmailConnectionId, args.requestedEmail].some(
        Boolean,
      )
        ? null
        : undefined;
    }
    const { mailboxes, rows } = accounts;
    const id = gmailConnectionId ?? args.boundId ?? mailboxes[0]?.id;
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
    const oauth = rows.find((r) => {
      return r.id === ready.id;
    });
    if (!oauth) {
      return null;
    }
    if (!gmailConnectionId) {
      // Older clients and agent calls may proceed only for one unambiguous
      // identity. A detached listener needs a fresh human choice.
      if (
        gmailSourceId ||
        args.boundId === null ||
        rows.some((r) => {
          return !sameMailbox(r, oauth);
        })
      ) {
        return null;
      }
    } else if (gmailSourceId) {
      const source = rows.find((r) => {
        return r.id === gmailSourceId;
      });
      if (!source?.allowed || !sameMailbox(source, oauth)) {
        return null;
      }
    }
    return ready.id;
  },
);
