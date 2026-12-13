import { command, type Command } from "ccstate";

import { nowDate } from "../../lib/time";
import {
  builtinConnectorCredentialRuntimeValueRef,
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
} from "./builtin-connector-credential-runtime.service";
import {
  createConnectorRuntimeAuthSelection,
  readConnectorRuntimeAuthSelection$,
} from "./connector-catalog-slug-source.service";

const TOKEN_REFRESH_BUFFER_MS = 5 * 60 * 1000;

const sources = {
  gmail: {
    runtimeEnvironmentName: "GMAIL_TOKEN",
    missing: "Connect Gmail before adding a Gmail event automation",
    reconnect: "Reconnect Gmail before using Gmail event automations",
  },
  "google-calendar": {
    runtimeEnvironmentName: "GOOGLE_CALENDAR_TOKEN",
    missing:
      "Connect Google Calendar before adding a Google Calendar event automation",
    reconnect:
      "Reconnect Google Calendar before using Google Calendar event automations",
  },
  "google-forms": {
    runtimeEnvironmentName: "GOOGLE_FORMS_TOKEN",
    missing:
      "Connect Google Forms before adding a Google Forms response automation",
    reconnect:
      "Reconnect Google Forms before using Google Forms response automations",
  },
  "google-meet": {
    runtimeEnvironmentName: "GOOGLE_MEET_TOKEN",
    missing: "Connect Google Meet before adding a Google Meet event automation",
    reconnect:
      "Reconnect Google Meet before using Google Meet event automations",
  },
  notion: {
    runtimeEnvironmentName: "NOTION_TOKEN",
    missing: "Connect Notion before adding a Notion event automation",
    reconnect: "Reconnect Notion before using Notion event automations",
  },
} as const;

interface Owner {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
}

interface WatchOwner extends Owner {
  readonly refreshExpiredToken?: boolean;
}

interface Access {
  readonly connectorId: string;
  readonly accessToken: string;
}

interface EmailAccess extends Access {
  readonly emailAddress: string | null;
}

type AccessResult<T> =
  | { readonly kind: "ok"; readonly access: T }
  | { readonly kind: "bad_request"; readonly message: string };

type Resolve<T, Args> = Command<Promise<AccessResult<T>>, [Args, AbortSignal]>;

// Only providers that stop subscriptions without refreshing accept that option.
// Each returns just the identity fields its watch needs.
function createAutomationConnectorAccess(
  connectorSlug: "google-forms" | "notion",
): Resolve<Access, Owner>;
function createAutomationConnectorAccess(
  connectorSlug: "gmail" | "google-calendar",
): Resolve<EmailAccess, WatchOwner>;
function createAutomationConnectorAccess(
  connectorSlug: "google-meet",
): Resolve<EmailAccess & { readonly externalId: string | null }, WatchOwner>;
function createAutomationConnectorAccess(
  connectorSlug: keyof typeof sources,
): Resolve<Access, WatchOwner> {
  const { runtimeEnvironmentName, missing, reconnect } = sources[connectorSlug];
  const alwaysRefreshExpired =
    connectorSlug === "google-forms" || connectorSlug === "notion";
  // Meet shares its catalog snapshot within the graph. The other watches
  // read the current catalog at each access, including during renewal.
  const meetCatalog$ =
    connectorSlug === "google-meet"
      ? createConnectorRuntimeAuthSelection({ connectorSlugs: [connectorSlug] })
      : null;
  return command(
    async (
      { get, set },
      args: WatchOwner,
      signal: AbortSignal,
    ): Promise<AccessResult<Access>> => {
      const currentTime = nowDate();
      const snapshot = meetCatalog$
        ? await get(meetCatalog$)
        : await set(
            readConnectorRuntimeAuthSelection$,
            { connectorSlugs: [connectorSlug] },
            signal,
          );
      signal.throwIfAborted();
      const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
        snapshot,
        orgId: args.orgId,
        userId: args.userId,
        connectorSlug,
        connectorId: args.connectorId,
      });
      signal.throwIfAborted();
      if (loaded.kind === "missing") {
        return { kind: "bad_request", message: missing };
      }
      if (loaded.kind === "unavailable" || loaded.connection.needsReconnect) {
        return { kind: "bad_request", message: reconnect };
      }
      const connection = loaded.connection;
      const ref = builtinConnectorCredentialRuntimeValueRef(
        connection,
        runtimeEnvironmentName,
      );
      if (ref === null) {
        return { kind: "bad_request", message: reconnect };
      }
      const values = await set(
        loadBuiltinConnectorCredentialValues$,
        { connection, valueRefs: [ref] },
        signal,
      );
      // Meet relies on the value reader's cancellation check. The other
      // watches also check after control returns to this command.
      if (connectorSlug !== "google-meet") {
        signal.throwIfAborted();
      }
      let accessToken = values.get(ref);
      if (!accessToken) {
        return { kind: "bad_request", message: reconnect };
      }
      const expires = connection.tokenExpiresAt;
      const expiring =
        expires === null ||
        expires.getTime() <= currentTime.getTime() + TOKEN_REFRESH_BUFFER_MS;
      if (
        expiring &&
        (alwaysRefreshExpired || args.refreshExpiredToken !== false)
      ) {
        const refreshed = await set(
          refreshBuiltinConnectorCredentialAccess$,
          {
            connection,
            orgId: args.orgId,
            userId: args.userId,
            runtimeEnvironmentName,
            persist: { markNeedsReconnectOnFailure: true },
          },
          signal,
        );
        if (refreshed.kind === "configuration-unavailable") {
          return {
            kind: "bad_request",
            message:
              connectorSlug === "notion"
                ? "Notion OAuth client env vars are not configured"
                : "Google OAuth client env vars are not configured",
          };
        }
        if (refreshed.kind !== "ok") {
          return { kind: "bad_request", message: reconnect };
        }
        accessToken = refreshed.accessToken;
      }

      const { connectorId } = connection;
      if (connectorSlug === "google-forms" || connectorSlug === "notion") {
        return { kind: "ok", access: { connectorId, accessToken } };
      }
      const emailAddress = connection.externalEmail;
      const access =
        connectorSlug === "google-meet"
          ? {
              connectorId,
              externalId: connection.externalId,
              emailAddress,
              accessToken,
            }
          : { connectorId, emailAddress, accessToken };
      return { kind: "ok", access };
    },
  );
}

export const resolveGoogleMeetAccess$ =
  createAutomationConnectorAccess("google-meet");
export const resolveGoogleCalendarAccess$ =
  createAutomationConnectorAccess("google-calendar");
export const resolveGmailAccess$ = createAutomationConnectorAccess("gmail");
export const resolveGoogleFormsAccess$ =
  createAutomationConnectorAccess("google-forms");
export const resolveNotionCredentialAccess$ =
  createAutomationConnectorAccess("notion");
