import { command, type Command, type Computed } from "ccstate";
import type { ChatThreadArtifactGoogleDriveRecovery } from "@okouai/api-contracts/contracts/chat-threads";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";

import { captureSourceOnboardingConnected$ } from "../../bootstrap/source-onboarding-telemetry.ts";
import {
  routeChatActionCallback$,
  type ChatActionCallback,
} from "../../chat-page/action-callback.ts";
import {
  finishArtifactDriveReconnect$,
  syncArtifactAndRefresh$,
} from "../../chat-page/artifact-google-drive-sync.ts";
import type { GoogleDriveUploadMode } from "@okouai/core/google-workspace-conversion";
import {
  activeChatConnectorAction$,
  closeChatConnectorActionConnectDialog$,
  completeCatalogConnectorChatAction$,
  completeCustomConnectorChatAction$,
  completeExactReconnectChatAction$,
  refreshCustomConnectorChatAccount$,
} from "../../chat-page/connector-action-block.ts";
import { completeDirectedConnectorAction$ } from "../../connectors-page/directed-connector-callback.ts";
import {
  reloadDirectedConnectAccounts$,
  setDirectedConnectCustomDialogKey$,
  setDirectedConnectModalKey$,
  setManualGrantDialogKey$,
} from "../../connectors-page/directed-connect-slug.ts";
import {
  closeGoogleCalendarReconnect$,
  finishGoogleCalendarReconnect$,
  googleCalendarRecoveryTarget$,
} from "../../workflows-page/google-calendar-recovery.ts";
import {
  composerConnectHosts$,
  type ComposerConnectHost,
} from "../composer-connect-hosts.ts";
import {
  closeBuiltinAccountConnectDialog$,
  closeCustomAccountConnectDialog$,
  finishConnectorAccountConnection$,
  type ConnectorAccountConnectMode,
} from "./connector-account-dialogs.ts";
import {
  cancelCustomConnectorConnection$,
  connectCustomConnectorAuthorizationAndSettle$,
  submitCustomConnectorConnection$,
} from "./custom-connectors.ts";
import {
  clearBuiltinConnectorExternalCode$,
  clearBuiltinConnectorOAuthDeviceAuth$,
  completeBuiltinConnectorExternalCodeAndSettle$,
  connectBuiltinConnectorNoAuthAndSettle$,
  connectBuiltinConnectorOAuthAuthCodeAndSettle$,
  connectBuiltinConnectorOAuthDeviceAuthAndSettle$,
  setSelectedBuiltinConnectorSlug$,
  submitBuiltinManualGrantAndSettle$,
} from "./connectors.ts";

/**
 * Where a built-in connector connection was started. The connect command
 * derives what follows an accepted connection from it, and which surface to
 * close, so a view describes where it is instead of passing a continuation.
 */
export type ConnectorConnectOrigin =
  /** Nothing follows beyond the connection itself. */
  | { readonly kind: "none" }
  /** Connector settings: add or reconnect an account of this connector. */
  | { readonly kind: "account"; readonly mode: ConnectorAccountConnectMode }
  /** A surface that tracks its connector as the selected built-in connector. */
  | {
      readonly kind: "selected-connector";
      /** The onboarding source step records the connection. */
      readonly captureOnboardingSource: boolean;
    }
  /** The chat connector action that opened the connect dialog. */
  | { readonly kind: "chat-action" }
  /** The Google Calendar automation being recovered. */
  | { readonly kind: "google-calendar-recovery" }
  /** The standalone connect route that a chat action linked to. */
  | { readonly kind: "directed-connect" }
  /** The standalone authorize route that a chat action linked to. */
  /** The composer registered under this key. */
  | { readonly kind: "composer"; readonly hostKey: string }
  /** Syncing this artifact to Google Drive, which needed a connection. */
  | ({ readonly kind: "artifact-drive-sync" } & ArtifactDriveSyncTarget)
  /** Restore Drive consent for this artifact without resuming an upload. */
  | ({
      readonly kind: "artifact-drive-reconnect";
    } & ArtifactDriveReconnectTarget);

interface ArtifactDriveReconnectTarget {
  readonly threadId: string;
  readonly artifactId: string;
}

interface ArtifactDriveSyncTarget {
  readonly threadId: string;
  readonly recoveryAtStart?: ChatThreadArtifactGoogleDriveRecovery | undefined;
  readonly artifactId: string;
  readonly filename?: string;
  readonly mode: GoogleDriveUploadMode;
}

/**
 * The form surface that started the connection. A dialog surface is closed by
 * the command once the origin's continuation has settled.
 */
type ConnectorConnectSurface =
  "inline" | "connect-modal" | "directed-manual-grant-dialog";

interface ConnectedConnector {
  readonly slug: ConnectorSlug;
  readonly label?: string;
}

type ResolvedValue<Target> =
  Target extends Computed<infer Value> ? Awaited<Value> : never;
type ActiveChatConnectorAction = NonNullable<
  ResolvedValue<typeof activeChatConnectorAction$>
>;
type GoogleCalendarRecoveryTarget = NonNullable<
  ResolvedValue<typeof googleCalendarRecoveryTarget$>
>;

/** An origin resolved against the state it continues, captured at start. */
type ConnectorConnectPlan =
  | { readonly kind: "none" }
  | {
      readonly kind: "account";
      readonly connector: ConnectedConnector;
      readonly mode: ConnectorAccountConnectMode;
    }
  | {
      readonly kind: "selected-connector";
      readonly connectorSlug: ConnectorSlug;
      readonly captureOnboardingSource: boolean;
    }
  | { readonly kind: "chat-action"; readonly action: ActiveChatConnectorAction }
  | {
      readonly kind: "google-calendar-recovery";
      readonly recovery: GoogleCalendarRecoveryTarget;
    }
  | {
      readonly kind: "directed-connect";
      readonly callback: ChatActionCallback;
    }
  | ({ readonly kind: "artifact-drive-sync" } & ArtifactDriveSyncTarget)
  | ({
      readonly kind: "artifact-drive-reconnect";
    } & ArtifactDriveReconnectTarget)
  | {
      readonly kind: "composer";
      readonly host: ComposerConnectHost;
      readonly connector: ConnectedConnector;
    };

/**
 * Resolves the origin when the connection starts, so the continuation follows
 * the surface the member acted on even if another one opens meanwhile. It must
 * stay synchronous: browser authorization opens its window from this event.
 */
const resolveConnectorConnectPlan$ = command(
  (
    { get },
    origin: ConnectorConnectOrigin,
    connector: ConnectedConnector,
  ): ConnectorConnectPlan => {
    switch (origin.kind) {
      case "none": {
        return { kind: "none" };
      }
      case "account": {
        return { kind: "account", connector, mode: origin.mode };
      }
      case "selected-connector": {
        return {
          kind: "selected-connector",
          connectorSlug: connector.slug,
          captureOnboardingSource: origin.captureOnboardingSource,
        };
      }
      case "chat-action": {
        const action = get(activeChatConnectorAction$);
        return action ? { kind: "chat-action", action } : { kind: "none" };
      }
      case "google-calendar-recovery": {
        const recovery = get(googleCalendarRecoveryTarget$);
        return recovery
          ? { kind: "google-calendar-recovery", recovery }
          : { kind: "none" };
      }
      case "directed-connect": {
        return {
          kind: "directed-connect",
          callback: get(routeChatActionCallback$),
        };
      }
      case "artifact-drive-sync":
      case "artifact-drive-reconnect": {
        return origin;
      }
      case "composer": {
        const host = get(composerConnectHosts$).get(origin.hostKey);
        if (!host) {
          return { kind: "none" };
        }
        return {
          kind: "composer",
          host,
          connector,
        };
      }
    }
  },
);

const finishComposerConnectorAddition$ = command(
  (
    { set },
    plan: Extract<ConnectorConnectPlan, { kind: "composer" }>,
    signal: AbortSignal,
  ): void => {
    signal.throwIfAborted();
    set(plan.host.refreshConnectors$);
    set(plan.host.connector.updateConnectorUiState$, { showAddDialog: false });
  },
);

const continueConnectorConnectPlan$ = command(
  async (
    { set },
    plan: ConnectorConnectPlan,
    connectionId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    switch (plan.kind) {
      case "none": {
        return;
      }
      case "account": {
        await set(
          finishConnectorAccountConnection$,
          {
            target: { kind: "builtin", connectorSlug: plan.connector.slug },
            connectionId,
            connectorLabel: plan.connector.label ?? plan.connector.slug,
            mode: plan.mode,
          },
          signal,
        );
        return;
      }
      case "selected-connector": {
        if (plan.captureOnboardingSource) {
          set(captureSourceOnboardingConnected$, plan.connectorSlug);
        }
        return;
      }
      case "chat-action": {
        if (plan.action.kind === "catalog-reconnect") {
          await set(
            completeExactReconnectChatAction$,
            plan.action,
            connectionId,
            signal,
          );
        } else if (plan.action.kind === "catalog") {
          await set(completeCatalogConnectorChatAction$, plan.action, signal);
        }
        return;
      }
      case "google-calendar-recovery": {
        await set(
          finishGoogleCalendarReconnect$,
          plan.recovery,
          connectionId,
          signal,
        );
        return;
      }
      case "directed-connect": {
        await set(completeDirectedConnectorAction$, plan.callback, signal);
        return;
      }
      case "composer": {
        set(finishComposerConnectorAddition$, plan, signal);
        return;
      }
      case "artifact-drive-reconnect": {
        set(finishArtifactDriveReconnect$, { ...plan, connectionId }, signal);
        return;
      }
      case "artifact-drive-sync": {
        await set(
          syncArtifactAndRefresh$,
          {
            threadId: plan.threadId,
            recoveryAtStart: plan.recoveryAtStart,
            artifactId: plan.artifactId,
            connectionId,
            filename: plan.filename,
            mode: plan.mode,
          },
          signal,
        );
        return;
      }
    }
  },
);

/** Closes the connect dialog of the origin's surface after a connection. */
const closeConnectorConnectModal$ = command(
  ({ set }, plan: ConnectorConnectPlan, signal: AbortSignal): void => {
    set(clearBuiltinConnectorOAuthDeviceAuth$);
    set(clearBuiltinConnectorExternalCode$);
    switch (plan.kind) {
      case "none": {
        return;
      }
      case "account": {
        set(closeBuiltinAccountConnectDialog$);
        return;
      }
      case "selected-connector": {
        set(setSelectedBuiltinConnectorSlug$, null);
        return;
      }
      case "chat-action": {
        set(closeChatConnectorActionConnectDialog$);
        return;
      }
      case "google-calendar-recovery": {
        set(closeGoogleCalendarReconnect$, plan.recovery);
        return;
      }
      case "directed-connect": {
        set(setDirectedConnectModalKey$, null, signal);
        return;
      }
      case "composer": {
        set(plan.host.connector.updateConnectorUiState$, {
          selectedConnectorSlug: null,
          selectedConnector: null,
        });
        return;
      }
      case "artifact-drive-sync":
      case "artifact-drive-reconnect": {
        return;
      }
    }
  },
);

/** Runs the plan, then closes the dialog surface that started the connection. */
const finishConnectorConnect$ = command(
  async (
    { set },
    plan: ConnectorConnectPlan,
    surface: ConnectorConnectSurface,
    connectionId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(continueConnectorConnectPlan$, plan, connectionId, signal);
    signal.throwIfAborted();
    if (surface === "connect-modal") {
      set(closeConnectorConnectModal$, plan, signal);
    } else if (surface === "directed-manual-grant-dialog") {
      set(setManualGrantDialogKey$, null, signal);
    }
    if (plan.kind === "account" && plan.mode.kind === "reconnect") {
      // The Picker must take focus after the account dialog has closed.
      await plan.mode.resumePicker?.(connectionId, signal);
    }
  },
);

type CommandArgs<Target> =
  Target extends Command<unknown, infer Args> ? Args : never;

/** The settle command's arguments with its continuation replaced by an origin. */
type ContinuedArgs<Target> = Omit<CommandArgs<Target>[0], "onSuccess"> & {
  readonly origin: ConnectorConnectOrigin;
  readonly surface?: ConnectorConnectSurface;
};

type ManualGrantArgs = ContinuedArgs<typeof submitBuiltinManualGrantAndSettle$>;
type NoAuthArgs = ContinuedArgs<typeof connectBuiltinConnectorNoAuthAndSettle$>;
type OAuthAuthCodeArgs = ContinuedArgs<
  typeof connectBuiltinConnectorOAuthAuthCodeAndSettle$
>;
type OAuthDeviceAuthArgs = ContinuedArgs<
  typeof connectBuiltinConnectorOAuthDeviceAuthAndSettle$
>;
type ExternalCodeArgs = ContinuedArgs<
  typeof completeBuiltinConnectorExternalCodeAndSettle$
>;

/** Each command stays busy until the origin's continuation has settled. */
export const submitBuiltinManualGrantAndContinue$ = command(
  async (
    { set },
    { origin, surface = "inline", ...args }: ManualGrantArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveConnectorConnectPlan$, origin, {
      slug: args.connectorSlug,
      label: args.options.connectorLabel,
    });
    await set(
      submitBuiltinManualGrantAndSettle$,
      {
        ...args,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            finishConnectorConnect$,
            plan,
            surface,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);

export const connectBuiltinConnectorNoAuthAndContinue$ = command(
  async (
    { set },
    { origin, surface = "inline", ...args }: NoAuthArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveConnectorConnectPlan$, origin, {
      slug: args.connectorSlug,
      label: args.options.connectorLabel,
    });
    await set(
      connectBuiltinConnectorNoAuthAndSettle$,
      {
        ...args,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            finishConnectorConnect$,
            plan,
            surface,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);

export const connectBuiltinConnectorOAuthAuthCodeAndContinue$ = command(
  async (
    { set },
    { origin, surface = "inline", ...args }: OAuthAuthCodeArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveConnectorConnectPlan$, origin, {
      slug: args.connectorSlug,
      label: args.options.connectorLabel,
    });
    await set(
      connectBuiltinConnectorOAuthAuthCodeAndSettle$,
      {
        ...args,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            finishConnectorConnect$,
            plan,
            surface,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);

export const connectBuiltinConnectorOAuthDeviceAuthAndContinue$ = command(
  async (
    { set },
    { origin, surface = "inline", ...args }: OAuthDeviceAuthArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveConnectorConnectPlan$, origin, {
      slug: args.connectorSlug,
      label: args.options.connectorLabel,
    });
    await set(
      connectBuiltinConnectorOAuthDeviceAuthAndSettle$,
      {
        ...args,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            finishConnectorConnect$,
            plan,
            surface,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);

export const completeBuiltinConnectorExternalCodeAndContinue$ = command(
  async (
    { set },
    { origin, surface = "inline", ...args }: ExternalCodeArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveConnectorConnectPlan$, origin, {
      slug: args.connectorSlug,
      label: args.options.connectorLabel,
    });
    await set(
      completeBuiltinConnectorExternalCodeAndSettle$,
      {
        ...args,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            finishConnectorConnect$,
            plan,
            surface,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);

// ---------------------------------------------------------------------------
// Custom connectors
// ---------------------------------------------------------------------------

/** Where a custom connector connection was started; see ConnectorConnectOrigin. */
export type CustomConnectorConnectOrigin =
  /** Connector settings: add or reconnect an account of this connector. */
  | { readonly kind: "account"; readonly mode: ConnectorAccountConnectMode }
  /** The action card that owns this dialog, in Chat or on its exact reconnect route. */
  | { readonly kind: "chat-action" }
  /** The standalone connect route that a chat action linked to. */
  | { readonly kind: "directed-connect" }
  /** The composer registered under this key. */
  | { readonly kind: "composer"; readonly hostKey: string };

interface ConnectedCustomConnector {
  readonly id: string;
  readonly displayName: string;
}

type CustomConnectorConnectPlan =
  | { readonly kind: "none" }
  | {
      readonly kind: "account";
      readonly connector: ConnectedCustomConnector;
      readonly mode: ConnectorAccountConnectMode;
    }
  | {
      readonly kind: "chat-action";
      readonly action: Extract<
        ActiveChatConnectorAction,
        { kind: "custom" | "custom-reconnect" }
      >;
    }
  | {
      readonly kind: "directed-connect";
      readonly callback: ChatActionCallback;
    }
  | { readonly kind: "composer"; readonly host: ComposerConnectHost };

const resolveCustomConnectorConnectPlan$ = command(
  (
    { get },
    origin: CustomConnectorConnectOrigin,
    connector: ConnectedCustomConnector,
  ): CustomConnectorConnectPlan => {
    switch (origin.kind) {
      case "account": {
        return { kind: "account", connector, mode: origin.mode };
      }
      case "chat-action": {
        const action = get(activeChatConnectorAction$);
        return action?.kind === "custom" || action?.kind === "custom-reconnect"
          ? { kind: "chat-action", action }
          : { kind: "none" };
      }
      case "directed-connect": {
        return {
          kind: "directed-connect",
          callback: get(routeChatActionCallback$),
        };
      }
      case "composer": {
        const host = get(composerConnectHosts$).get(origin.hostKey);
        return host ? { kind: "composer", host } : { kind: "none" };
      }
    }
  },
);

/** Follows any accepted connection, authorized for its target or not. */
const continueCustomConnectorConnected$ = command(
  async (
    { set },
    plan: CustomConnectorConnectPlan,
    signal: AbortSignal,
  ): Promise<void> => {
    if (plan.kind === "chat-action" && plan.action.kind === "custom") {
      await set(refreshCustomConnectorChatAccount$, plan.action, signal);
    }
  },
);

/** Follows a connection that is ready for the surface that started it. */
const continueCustomConnectorSucceeded$ = command(
  async (
    { set },
    plan: CustomConnectorConnectPlan,
    connectionId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    switch (plan.kind) {
      case "none": {
        return;
      }
      case "account": {
        await set(
          finishConnectorAccountConnection$,
          {
            target: { kind: "custom", customConnectorId: plan.connector.id },
            connectionId,
            connectorLabel: plan.connector.displayName,
            mode: plan.mode,
          },
          signal,
        );
        return;
      }
      case "chat-action": {
        if (plan.action.kind === "custom-reconnect") {
          await set(
            completeExactReconnectChatAction$,
            plan.action,
            connectionId,
            signal,
          );
        } else {
          await set(completeCustomConnectorChatAction$, plan.action, signal);
        }
        return;
      }
      case "directed-connect": {
        set(reloadDirectedConnectAccounts$, signal);
        await set(completeDirectedConnectorAction$, plan.callback, signal);
        return;
      }
      case "composer": {
        set(plan.host.refreshConnectors$);
        return;
      }
    }
  },
);

/** Closes the connect dialog of the surface that started the connection. */
const closeCustomConnectorConnectSurface$ = command(
  (
    { get, set },
    origin: CustomConnectorConnectOrigin,
    signal: AbortSignal,
  ): void => {
    switch (origin.kind) {
      case "account": {
        set(closeCustomAccountConnectDialog$);
        return;
      }
      case "chat-action": {
        set(closeChatConnectorActionConnectDialog$);
        return;
      }
      case "directed-connect": {
        set(setDirectedConnectCustomDialogKey$, null, signal);
        return;
      }
      case "composer": {
        const host = get(composerConnectHosts$).get(origin.hostKey);
        if (host) {
          set(host.connector.updateConnectorUiState$, {
            selectedCustomConnectorId: null,
          });
        }
        return;
      }
    }
  },
);

type CustomConnectionArgs = Omit<
  CommandArgs<typeof submitCustomConnectorConnection$>[0],
  "onConnected" | "onSuccess" | "onClose"
> & { readonly origin: CustomConnectorConnectOrigin };

/** One loadable owns the connection, its continuation and the dialog close. */
export const submitCustomConnectorConnectionAndContinue$ = command(
  async (
    { set },
    { origin, ...args }: CustomConnectionArgs,
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(
      resolveCustomConnectorConnectPlan$,
      origin,
      args.connector,
    );
    await set(
      submitCustomConnectorConnection$,
      {
        ...args,
        onConnected: (_connectionId, attemptSignal) => {
          return set(continueCustomConnectorConnected$, plan, attemptSignal);
        },
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            continueCustomConnectorSucceeded$,
            plan,
            connectionId,
            attemptSignal,
          );
        },
        onClose: () => {
          set(closeCustomConnectorConnectSurface$, origin, signal);
        },
      },
      signal,
    );
  },
);

export const cancelCustomConnectorConnectionFrom$ = command(
  (
    { set },
    origin: CustomConnectorConnectOrigin,
    signal: AbortSignal,
  ): void => {
    set(cancelCustomConnectorConnection$, () => {
      set(closeCustomConnectorConnectSurface$, origin, signal);
    });
  },
);

/** A card-triggered authorization that continues from its origin. */
export const connectCustomConnectorAuthorizationAndContinue$ = command(
  async (
    { set },
    {
      origin,
      connector,
      ...args
    }: Omit<
      CommandArgs<typeof connectCustomConnectorAuthorizationAndSettle$>[0],
      "onSuccess" | "id"
    > & {
      readonly origin: CustomConnectorConnectOrigin;
      readonly connector: ConnectedCustomConnector;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const plan = set(resolveCustomConnectorConnectPlan$, origin, connector);
    await set(
      connectCustomConnectorAuthorizationAndSettle$,
      {
        ...args,
        id: connector.id,
        onSuccess: (connectionId, attemptSignal) => {
          return set(
            continueCustomConnectorSucceeded$,
            plan,
            connectionId,
            attemptSignal,
          );
        },
      },
      signal,
    );
  },
);
