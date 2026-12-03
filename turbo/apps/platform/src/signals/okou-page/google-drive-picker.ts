import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { ChatConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import type { GoogleDrivePickerSession } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command, type State } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import {
  loadGoogleDrivePicker,
  pickGoogleDriveFiles,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { apiClient$ } from "../api-client.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { loadConnectorCatalogItem$ } from "../external/connectors.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { locale$ } from "../locale.ts";
import { resetSignal } from "../utils.ts";
import type { ComposerConnectorSignals } from "./connectors.ts";
import {
  openBuiltinAccountConnectDialog$,
  type ConnectorAccountConnectMode,
} from "./settings/connector-account-dialogs.ts";
import { connectBuiltinConnectorOAuthAuthCode$ } from "./settings/connectors.ts";

export const googleDrivePickerEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GoogleDrivePicker];
});

export interface DrivePickerAccountChoice {
  readonly accounts: ChatConnectorOverviewEntry["accounts"];
  readonly currentConnectionId: string | null;
  readonly rememberedConnectionId: string | null;
}

interface DefaultPickerRoute {
  readonly kind: "default";
  readonly config: GoogleDrivePickerConfig;
  readonly connectionId: string | undefined;
  readonly session: GoogleDrivePickerSession;
  readonly connector: PlatformConnectorCatalogStatusItem | null;
}

type PickerPreparation =
  | DefaultPickerRoute
  | {
      readonly kind: "choose-account";
      readonly config: GoogleDrivePickerConfig;
      readonly choice: DrivePickerAccountChoice;
    };

/** The route settles before the Picker SDK, so loading never gates a click. */
interface PreparationTask {
  readonly route: Promise<PickerPreparation>;
  /** False when this browser cannot load the Picker SDK the route needs. */
  readonly sdk: Promise<boolean>;
}

interface PickerOptions {
  readonly threadId: string | undefined;
  readonly connector: ComposerConnectorSignals;
  readonly refreshConnectors$: Command<void, []>;
  readonly openAccountSubmenu$: Command<void, []>;
}

export const drivePickerMenuItemId = "google-drive-picker";

export const drivePickerTarget = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "google-drive",
});

const readSession$ = command(
  async (
    { get },
    threadId: string | undefined,
    selection: string | { automaticConnectionId: string } | undefined,
    signal: AbortSignal,
  ) => {
    const automatic = typeof selection === "object";
    const connectionId = automatic
      ? selection.automaticConnectionId
      : selection;
    const result = await accept(
      get(apiClient$)(googleDrivePickerContract).getSession({
        body: {
          ...(threadId ? { chatThreadId: threadId } : {}),
          ...(connectionId ? { connectionId } : {}),
        },
        fetchOptions: { signal },
      }),
      automatic ? [200, 403] : [200],
      signal,
    );
    signal.throwIfAborted();
    return result.status === 403
      ? { kind: "account-required" as const }
      : result.body;
  },
);

const pickerPreference$ = computed(async (get) => {
  const sessionKey = get(authenticatedSessionKey$);
  const clerk = await get(clerk$);
  if (
    !sessionKey ||
    !clerk.organization ||
    !clerk.user ||
    !clerk.session ||
    sessionKey !==
      JSON.stringify([clerk.organization.id, clerk.user.id, clerk.session.id])
  ) {
    return null;
  }
  return localStorageSignals(
    `drive-picker-account:${clerk.organization.id}:${clerk.user.id}`,
  );
});

const readAccounts$ = command(
  async (
    { get, set },
    threadId: string | undefined,
    signal: AbortSignal,
  ): Promise<{
    choice: DrivePickerAccountChoice;
    directConnectionId: string | undefined;
  } | null> => {
    const result = await accept(
      get(apiClient$)(chatConnectorAccessContract).overviewTarget({
        query: { ...drivePickerTarget, ...(threadId ? { threadId } : {}) },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    const entry = result.body.connector;
    if (!entry) {
      return null;
    }
    const accounts = entry.accounts.filter((account) => {
      return account.enabled;
    });
    if (accounts.length === 0) {
      return null;
    }
    const preference = await get(pickerPreference$);
    signal.throwIfAborted();
    const remembered = preference ? set(preference.readFresh$) : null;
    const currentConnectionId = threadId
      ? entry.currentConnectionId
      : (accounts.find((account) => {
          return account.isDefault;
        })?.connectionId ?? null);
    const onlyAccount = accounts.length === 1 ? accounts[0] : undefined;
    const rememberedConnectionId = accounts.some((account) => {
      return account.connectionId === remembered;
    })
      ? remembered
      : null;
    const highlighted = remembered
      ? rememberedConnectionId
      : currentConnectionId;
    return {
      directConnectionId:
        onlyAccount && (!remembered || remembered === onlyAccount.connectionId)
          ? onlyAccount.connectionId
          : undefined,
      choice: {
        currentConnectionId: highlighted,
        rememberedConnectionId,
        accounts: accounts.sort((a, b) => {
          return (
            Number(b.connectionId === highlighted) -
            Number(a.connectionId === highlighted)
          );
        }),
      },
    };
  },
);

const readDefaultRoute$ = command(
  async (
    { set },
    threadId: string | undefined,
    config: GoogleDrivePickerConfig,
    connectionId: string | undefined,
    signal: AbortSignal,
  ): Promise<DefaultPickerRoute> => {
    const session = await set(
      readSession$,
      threadId,
      connectionId ? { automaticConnectionId: connectionId } : undefined,
      signal,
    );
    const connector =
      session.kind === "ready" || session.kind === "account-required"
        ? null
        : await set(loadConnectorCatalogItem$, "google-drive", signal);
    return { kind: "default", config, connectionId, session, connector };
  },
);

const load$ = command(
  async (
    { get, set },
    threadId: string | undefined,
    signal: AbortSignal,
  ): Promise<PickerPreparation> => {
    const [config, accounts] = await Promise.all([
      accept(
        get(apiClient$)(googleDrivePickerContract).getConfig({
          fetchOptions: { signal },
        }),
        [200],
        signal,
      ),
      set(readAccounts$, threadId, signal),
    ]);
    signal.throwIfAborted();
    if (accounts && !accounts.directConnectionId) {
      return {
        kind: "choose-account",
        config: config.body,
        choice: accounts.choice,
      };
    }
    return await set(
      readDefaultRoute$,
      threadId,
      config.body,
      accounts?.directConnectionId,
      signal,
    );
  },
);

async function readyPreparation(
  task: PreparationTask,
): Promise<PickerPreparation> {
  if (!(await task.sdk)) {
    throw new Error("Google Picker could not be loaded");
  }
  return await task.route;
}

/** A failed selection reports itself; failed API requests have their own toast. */
function reportSelectionFailure(): void {
  toast.error(
    i18n.t(($) => {
      return $.chat.attachments.googleDrivePicker.authorizationError;
    }),
  );
}

const pick$ = command(
  async (
    { get, set },
    config: GoogleDrivePickerConfig,
    session: Extract<GoogleDrivePickerSession, { kind: "ready" }>,
    task: PreparationTask,
    signal: AbortSignal,
  ) => {
    const owner = get(authenticatedSessionKey$);
    const preference = await get(pickerPreference$);
    signal.throwIfAborted();
    const available = await task.sdk;
    signal.throwIfAborted();
    if (!available) {
      reportSelectionFailure();
      throw new Error("Google Picker could not be loaded");
    }
    return await pickGoogleDriveFiles(
      config,
      session.accessToken,
      get(locale$),
      signal,
      () => {
        if (preference && get(authenticatedSessionKey$) === owner) {
          set(preference.set$, session.connectionId);
        }
      },
    );
  },
);

interface PickerGuide {
  readonly session: Exclude<
    GoogleDrivePickerSession,
    { readonly kind: "ready" }
  >;
  readonly connector: PlatformConnectorCatalogStatusItem | null;
  readonly resumePicker?: Extract<
    ConnectorAccountConnectMode,
    { kind: "reconnect" }
  >["resumePicker"];
}

const guide$ = command(
  async (
    { set },
    options: PickerOptions,
    { session, connector, resumePicker }: PickerGuide,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (session.kind === "account-required" || session.kind === "authorize") {
      await set(
        options.connector.openAccountManager$,
        drivePickerTarget,
        signal,
      );
      signal.throwIfAborted();
      if (session.kind === "authorize" && connector) {
        set(openBuiltinAccountConnectDialog$, connector, {
          kind: "reconnect",
          connectionId: session.connectionId,
          authMethod: session.authMethod,
          ...(resumePicker ? { resumePicker } : {}),
        });
      }
      return;
    }
    if (!connector) {
      reportSelectionFailure();
      throw new Error("Google Drive connector is not available");
    }
    set(options.connector.updateConnectorUiState$, {
      showAddDialog: false,
      selectedConnectorSlug: connector.slug,
      selectedConnector: connector,
    });
  },
);

const selectDefault$ = command(
  async (
    { set },
    options: PickerOptions,
    prepared: DefaultPickerRoute & { readonly routeWasKnown: boolean },
    task: PreparationTask,
    signal: AbortSignal,
  ): Promise<readonly PickedGoogleDriveFile[] | "choose-account" | null> => {
    const { config, connectionId, session, connector, routeWasKnown } =
      prepared;
    const selection = connectionId
      ? { automaticConnectionId: connectionId }
      : undefined;
    signal.throwIfAborted();
    if (connectionId && session.kind === "account-required") {
      return "choose-account";
    }
    if (session.kind === "authorize") {
      const method = connector?.authMethods.find((candidate) => {
        return candidate.id === session.authMethod;
      });
      // Only a route known at selection time still has the user activation
      // its OAuth window needs; a later route uses the existing reconnect UI.
      if (
        !routeWasKnown ||
        !connector ||
        !method ||
        method.grantKind !== "auth-code"
      ) {
        await set(guide$, options, { session, connector }, signal);
        return null;
      }
      // The existing Connector flow opens its window before the first await,
      // and verifies the exact account before accepting authorization.
      const connected = await set(
        connectBuiltinConnectorOAuthAuthCode$,
        "google-drive",
        method,
        {
          account: { intent: "reconnect", connectionId: session.connectionId },
          connectorLabel: connector.label,
          connectorIcon: connector.icon,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!connected) {
        return null;
      }
      set(options.refreshConnectors$);
      const current = await set(
        readSession$,
        options.threadId,
        selection,
        signal,
      );
      if (connectionId && current.kind === "account-required") {
        return "choose-account";
      }
      if (
        current.kind !== "ready" ||
        current.connectionId !== connected.connectionId
      ) {
        reportSelectionFailure();
        throw new Error(
          "Google Drive authorization is not ready for this account",
        );
      }
      return await set(pick$, config, current, task, signal);
    }
    if (session.kind !== "ready") {
      await set(guide$, options, { session, connector }, signal);
      return null;
    }
    // Picker is an in-page Google dialog, so account/expiry revalidation does
    // not consume the user activation needed by a separate OAuth window.
    const current = await set(
      readSession$,
      options.threadId,
      selection,
      signal,
    );
    if (connectionId && current.kind === "account-required") {
      return "choose-account";
    }
    if (current.kind !== "ready") {
      const currentConnector =
        current.kind === "account-required"
          ? null
          : await set(loadConnectorCatalogItem$, "google-drive", signal);
      await set(
        guide$,
        options,
        { session: current, connector: currentConnector },
        signal,
      );
      return null;
    }
    return await set(pick$, config, current, task, signal);
  },
);

function createPickerAccountSelection(
  options: PickerOptions,
  saveFiles$: Command<
    void,
    [readonly PickedGoogleDriveFile[] | null, AbortSignal]
  >,
) {
  return command(
    async (
      { set },
      config: GoogleDrivePickerConfig,
      task: PreparationTask,
      selection: { connectionId: string; remembered: boolean },
      signal: AbortSignal,
    ): Promise<"choose-account" | undefined> => {
      const { connectionId } = selection;
      const session = await set(
        readSession$,
        options.threadId,
        selection.remembered
          ? { automaticConnectionId: connectionId }
          : connectionId,
        signal,
      );
      if (selection.remembered && session.kind !== "ready") {
        return "choose-account";
      }
      if (
        (session.kind !== "ready" && session.kind !== "authorize") ||
        session.connectionId !== connectionId
      ) {
        reportSelectionFailure();
        return;
      }
      if (session.kind === "ready") {
        const selected = await set(pick$, config, session, task, signal);
        set(saveFiles$, selected, signal);
        return;
      }
      const connector = await set(
        loadConnectorCatalogItem$,
        "google-drive",
        signal,
      );
      if (!connector) {
        reportSelectionFailure();
        return;
      }
      await set(
        guide$,
        options,
        {
          session,
          connector,
          resumePicker: async (connectedId, attemptSignal) => {
            const resumeSignal = AbortSignal.any([signal, attemptSignal]);
            resumeSignal.throwIfAborted();
            if (connectedId !== connectionId) {
              reportSelectionFailure();
              return;
            }
            const current = await set(
              readSession$,
              options.threadId,
              connectionId,
              resumeSignal,
            );
            if (
              current.kind !== "ready" ||
              current.connectionId !== connectionId
            ) {
              reportSelectionFailure();
              return;
            }
            const selected = await set(
              pick$,
              config,
              current,
              task,
              resumeSignal,
            );
            set(saveFiles$, selected, resumeSignal);
          },
        },
        signal,
      );
      return undefined;
    },
  );
}

function createPickerAccountRecovery(
  options: PickerOptions,
  task$: State<PreparationTask | null>,
  route$: State<PickerPreparation | null>,
) {
  return command(
    async (
      { get, set },
      task: PreparationTask,
      config: GoogleDrivePickerConfig,
      signal: AbortSignal,
    ) => {
      const accounts = await set(readAccounts$, options.threadId, signal);
      signal.throwIfAborted();
      if (get(task$) !== task) {
        return;
      }
      if (accounts) {
        set(route$, {
          kind: "choose-account",
          config,
          choice: accounts.choice,
        });
        set(options.openAccountSubmenu$);
        return;
      }
      const route = await set(
        readDefaultRoute$,
        options.threadId,
        config,
        undefined,
        signal,
      );
      signal.throwIfAborted();
      if (get(task$) !== task) {
        return;
      }
      const session = route.session;
      // A newly available account still needs confirmation after a rejection.
      await set(
        guide$,
        options,
        {
          session:
            session.kind === "ready" ? { kind: "account-required" } : session,
          connector: route.connector,
        },
        signal,
      );
    },
  );
}

export function createGoogleDrivePickerSignals(options: PickerOptions) {
  const files$ = state<readonly PickedGoogleDriveFile[]>([]);
  const task$ = state<PreparationTask | null>(null);
  /** Read synchronously by a selection that may need to open OAuth. */
  const route$ = state<PickerPreparation | null>(null);
  const resetPreparation$ = resetSignal();
  const resetPicker$ = resetSignal();
  const ready$ = computed((get) => {
    const task = get(task$);
    return task ? readyPreparation(task) : null;
  });
  const publish$ = command(
    async (
      { set },
      route: Promise<PickerPreparation>,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const prepared = await route;
      signal.throwIfAborted();
      set(route$, prepared);
      return prepared.kind === "choose-account" ||
        prepared.connectionId !== undefined ||
        prepared.session.kind === "ready" ||
        prepared.session.kind === "authorize"
        ? await loadGoogleDrivePicker(signal)
        : true;
    },
  );
  const prepare$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(resetPreparation$, parent);
    set(route$, null);
    const route = set(load$, options.threadId, signal);
    const sdk = set(publish$, route, signal);
    set(task$, { route, sdk });
    return sdk;
  });
  const close$ = command(({ set }) => {
    set(resetPreparation$);
    set(resetPicker$);
    set(task$, null);
    set(route$, null);
  });
  const accountChoice$ = computed((get) => {
    const prepared = get(route$);
    return prepared?.kind === "choose-account" ? prepared.choice : null;
  });
  const saveFiles$ = command(
    (
      { set },
      selected: readonly PickedGoogleDriveFile[] | null,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (selected) {
        set(files$, selected);
      }
    },
  );
  const selectAccount$ = createPickerAccountSelection(options, saveFiles$);
  const recoverAccountChoice$ = createPickerAccountRecovery(
    options,
    task$,
    route$,
  );
  const choose$ = command(
    async (
      { get, set },
      connectionId: string | undefined,
      parent: AbortSignal,
    ) => {
      const signal = set(resetPicker$, parent);
      const task = get(task$);
      if (!task) {
        throw new Error("Google Drive Picker preparation has not started");
      }
      const known = get(route$);
      const prepared = known ?? (await task.route);
      signal.throwIfAborted();
      const remembered =
        prepared.kind === "choose-account"
          ? prepared.choice.rememberedConnectionId
          : null;
      const selectedId = connectionId ?? remembered;
      if (selectedId) {
        const result = await set(
          selectAccount$,
          prepared.config,
          task,
          { connectionId: selectedId, remembered: connectionId === undefined },
          signal,
        );
        if (result === "choose-account") {
          await set(recoverAccountChoice$, task, prepared.config, signal);
        }
      } else if (prepared.kind === "choose-account") {
        // The primary row dismisses the menu before handing off to this pane.
        await task.route;
        signal.throwIfAborted();
        set(options.openAccountSubmenu$);
      } else {
        const selected = await set(
          selectDefault$,
          options,
          { ...prepared, routeWasKnown: known !== null },
          task,
          signal,
        );
        if (selected === "choose-account") {
          await set(recoverAccountChoice$, task, prepared.config, signal);
        } else {
          set(saveFiles$, selected, signal);
        }
      }
    },
  );
  return {
    files$,
    accountChoice$,
    prepare$,
    close$,
    ready$,
    choose$,
  };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
