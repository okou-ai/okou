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
  connectCustomConnectorAuthorization$,
  submitCustomConnectorConnection$,
  resetCustomConnectorConnectInput$,
} from "./custom-connectors.ts";
import {
  type ConfirmedConnectorConnection,
  clearBuiltinConnectorExternalCode$,
  clearBuiltinConnectorOAuthDeviceAuth$,
  completeBuiltinConnectorExternalCode$,
  connectBuiltinConnectorNoAuth$,
  connectBuiltinConnectorOAuthAuthCode$,
  connectBuiltinConnectorOAuthDeviceAuth$,
  setSelectedBuiltinConnectorSlug$,
  submitBuiltinManualGrant$,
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
  },
);

type CommandArgs<Target> =
  Target extends Command<unknown, infer Args> ? Args : never;

/** Snapshot the origin before starting. The same attempt owns both the
 * confirmed account and the continuation, including any asynchronous close. */
function createConnectorContinuation<
  Args extends {
    readonly connectorSlug: ConnectorSlug;
    readonly options: { readonly connectorLabel?: string };
  },
>(
  connect$: Command<
    Promise<ConfirmedConnectorConnection | false>,
    [Args, AbortSignal]
  >,
) {
  return command(
    async (
      { set },
      args: Args & {
        readonly origin: ConnectorConnectOrigin;
        readonly surface?: ConnectorConnectSurface;
      },
      parentSignal: AbortSignal,
    ) => {
      const plan = set(resolveConnectorConnectPlan$, args.origin, {
        slug: args.connectorSlug,
        label: args.options.connectorLabel,
      });
      const result = await set(connect$, args, parentSignal);
      if (result) {
        const signal = result.attemptSignal;
        signal.throwIfAborted();
        await set(
          finishConnectorConnect$,
          plan,
          args.surface ?? "inline",
          result.connectionId,
          signal,
        );
        signal.throwIfAborted();
      }
    },
  );
}

export const submitBuiltinManualGrantAndContinue$ = createConnectorContinuation(
  submitBuiltinManualGrant$,
);
export const connectBuiltinConnectorNoAuthAndContinue$ =
  createConnectorContinuation(connectBuiltinConnectorNoAuth$);
export const connectBuiltinConnectorOAuthAuthCodeAndContinue$ =
  createConnectorContinuation(connectBuiltinConnectorOAuthAuthCode$);
export const connectBuiltinConnectorOAuthDeviceAuthAndContinue$ =
  createConnectorContinuation(connectBuiltinConnectorOAuthDeviceAuth$);
export const completeBuiltinConnectorExternalCodeAndContinue$ =
  createConnectorContinuation(completeBuiltinConnectorExternalCode$);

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
        set(plan.host.connector.updateConnectorUiState$, {
          showAddDialog: false,
        });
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

/** Verify the default account exactly once, at the point the chat action runs. */
export const submitCustomConnectorConnectionAndContinue$ = command(
  async (
    { set },
    args: CommandArgs<typeof submitCustomConnectorConnection$>[0] & {
      readonly origin: CustomConnectorConnectOrigin;
    },
    parentSignal: AbortSignal,
  ) => {
    const plan = set(
      resolveCustomConnectorConnectPlan$,
      args.origin,
      args.connector,
    );
    const result = await set(
      submitCustomConnectorConnection$,
      args,
      parentSignal,
    );
    if (!result) {
      return;
    }
    const signal = result.attemptSignal;
    signal.throwIfAborted();
    await set(
      continueCustomConnectorSucceeded$,
      plan,
      result.connectionId,
      signal,
    );
    signal.throwIfAborted();
    set(resetCustomConnectorConnectInput$);
    set(closeCustomConnectorConnectSurface$, args.origin, parentSignal);
  },
);

export const cancelCustomConnectorConnectionFrom$ = command(
  ({ set }, origin: CustomConnectorConnectOrigin, signal: AbortSignal) => {
    set(cancelCustomConnectorConnection$);
    set(closeCustomConnectorConnectSurface$, origin, signal);
  },
);

/** A card-triggered authorization that continues from its origin. */
export const connectCustomConnectorAuthorizationAndContinue$ = command(
  async (
    { set },
    args: Omit<
      CommandArgs<typeof connectCustomConnectorAuthorization$>[0],
      "id"
    > & {
      readonly origin: CustomConnectorConnectOrigin;
      readonly connector: ConnectedCustomConnector;
    },
    parentSignal: AbortSignal,
  ) => {
    const plan = set(
      resolveCustomConnectorConnectPlan$,
      args.origin,
      args.connector,
    );
    const result = await set(
      connectCustomConnectorAuthorization$,
      { id: args.connector.id, account: args.account },
      parentSignal,
    );
    if (result) {
      result.attemptSignal.throwIfAborted();
      await set(
        continueCustomConnectorSucceeded$,
        plan,
        result.connectionId,
        result.attemptSignal,
      );
    }
  },
);
