import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import type { GoogleDrivePickerSession } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import {
  downloadGoogleDriveAttachment,
  googleDriveAttachmentMetadata,
  loadGoogleDrivePicker,
  pickGoogleDriveFiles,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { apiClient$ } from "../api-client.ts";
import type { PlatformConnectorCatalogStatusItem } from "../connector-domain.ts";
import { loadConnectorCatalogItem$ } from "../external/connectors.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { locale$ } from "../locale.ts";
import { rootSignal$ } from "../root-signal.ts";
import { isAbortError, resetSignal } from "../utils.ts";
import type { DraftSignals } from "./chat-draft.ts";
import type { ComposerConnectorSignals } from "./connectors.ts";
import { openBuiltinAccountConnectDialog$ } from "./settings/connector-account-dialogs.ts";
import { connectBuiltinConnectorOAuthAuthCode$ } from "./settings/connectors.ts";

export const googleDrivePickerEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GoogleDrivePicker];
});

interface PickerPreparation {
  readonly config: GoogleDrivePickerConfig;
  readonly session: GoogleDrivePickerSession;
  readonly connector: PlatformConnectorCatalogStatusItem | null;
}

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
  readonly uploadAttachment$: DraftSignals["uploadAttachment$"];
  readonly saveDraft$: Command<Promise<void>, [AbortSignal]>;
}

const driveTarget = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "google-drive",
});

const readSession$ = command(
  async ({ get }, threadId: string | undefined, signal: AbortSignal) => {
    const result = await accept(
      get(apiClient$)(googleDrivePickerContract).getSession({
        body: threadId ? { chatThreadId: threadId } : {},
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return result.body;
  },
);

const load$ = command(
  async ({ get, set }, threadId: string | undefined, signal: AbortSignal) => {
    const [config, session] = await Promise.all([
      accept(
        get(apiClient$)(googleDrivePickerContract).getConfig({
          fetchOptions: { signal },
        }),
        [200],
        signal,
      ),
      set(readSession$, threadId, signal),
    ]);
    signal.throwIfAborted();
    const connector =
      session.kind === "ready" || session.kind === "account-required"
        ? null
        : await set(loadConnectorCatalogItem$, "google-drive", signal);
    return { config: config.body, session, connector };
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
    { get },
    config: GoogleDrivePickerConfig,
    accessToken: string,
    task: PreparationTask,
    signal: AbortSignal,
  ) => {
    const available = await task.sdk;
    signal.throwIfAborted();
    if (!available) {
      reportSelectionFailure();
      throw new Error("Google Picker could not be loaded");
    }
    const files = await pickGoogleDriveFiles(
      config,
      accessToken,
      get(locale$),
      signal,
    );
    return files === null ? null : { files, accessToken };
  },
);

const guide$ = command(
  async (
    { set },
    options: PickerOptions,
    session: Exclude<GoogleDrivePickerSession, { readonly kind: "ready" }>,
    connector: PlatformConnectorCatalogStatusItem | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (session.kind === "account-required" || session.kind === "authorize") {
      await set(options.connector.openAccountManager$, driveTarget, signal);
      signal.throwIfAborted();
      if (session.kind === "authorize" && connector) {
        set(openBuiltinAccountConnectDialog$, connector, {
          kind: "reconnect",
          connectionId: session.connectionId,
          authMethod: session.authMethod,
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

const select$ = command(
  async (
    { set },
    options: PickerOptions,
    known: PickerPreparation | null,
    task: PreparationTask,
    signal: AbortSignal,
  ) => {
    const { config, session, connector } = known ?? (await task.route);
    signal.throwIfAborted();
    if (session.kind === "authorize") {
      const method = connector?.authMethods.find((candidate) => {
        return candidate.id === session.authMethod;
      });
      // Only a route known at selection time still has the user activation
      // its OAuth window needs; a later route uses the existing reconnect UI.
      if (!known || !connector || !method || method.grantKind !== "auth-code") {
        await set(guide$, options, session, connector, signal);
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
      const current = await set(readSession$, options.threadId, signal);
      if (
        current.kind !== "ready" ||
        current.connectionId !== connected.connectionId
      ) {
        reportSelectionFailure();
        throw new Error(
          "Google Drive authorization is not ready for this account",
        );
      }
      return await set(pick$, config, current.accessToken, task, signal);
    }
    if (session.kind !== "ready") {
      await set(guide$, options, session, connector, signal);
      return null;
    }
    // Picker is an in-page Google dialog, so account/expiry revalidation does
    // not consume the user activation needed by a separate OAuth window.
    const current = await set(readSession$, options.threadId, signal);
    if (current.kind !== "ready") {
      const currentConnector =
        current.kind === "account-required"
          ? null
          : await set(loadConnectorCatalogItem$, "google-drive", signal);
      await set(guide$, options, current, currentConnector, signal);
      return null;
    }
    return await set(pick$, config, current.accessToken, task, signal);
  },
);

async function loadDriveFile(
  file: PickedGoogleDriveFile,
  accessToken: string,
  signal: AbortSignal,
): Promise<File | null> {
  const [result] = await Promise.allSettled([
    downloadGoogleDriveAttachment(file, accessToken, signal),
  ]);
  signal.throwIfAborted();
  if (result.status === "fulfilled" && result.value !== "too-large") {
    return result.value;
  }

  const { name: filename } = googleDriveAttachmentMetadata(file);
  toast.error(
    result.status === "fulfilled"
      ? i18n.t(
          ($) => {
            return $.chat.attachments.fileTooLarge;
          },
          { filename },
        )
      : i18n.t(
          ($) => {
            return $.chat.attachments.uploadFailed;
          },
          { filename },
        ),
  );
  return null;
}

export function createGoogleDrivePickerSignals(options: PickerOptions) {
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
      const { kind } = prepared.session;
      return kind === "ready" || kind === "authorize"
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
  const choose$ = command(async ({ get, set }, parent: AbortSignal) => {
    const signal = set(resetPicker$, parent);
    const task = get(task$);
    if (!task) {
      throw new Error("Google Drive Picker preparation has not started");
    }
    const selected = await set(select$, options, get(route$), task, signal);
    signal.throwIfAborted();
    if (!selected?.files.length) {
      return;
    }

    // The Picker's reset only supersedes selection. Once picked, each file
    // has the same lifetime and independent cancellation as a local upload.
    const uploadSignal = get(rootSignal$);
    const uploads = selected.files.map((file) => {
      return set(
        options.uploadAttachment$,
        {
          ...googleDriveAttachmentMetadata(file),
          loadFile: (signal) => {
            return loadDriveFile(file, selected.accessToken, signal);
          },
        },
        uploadSignal,
      );
    });
    const outcomes = await Promise.allSettled(uploads);
    parent.throwIfAborted();
    await set(options.saveDraft$, parent);
    const failure = outcomes.find((outcome) => {
      return outcome.status === "rejected" && !isAbortError(outcome.reason);
    });
    if (failure?.status === "rejected") {
      throw failure.reason;
    }
  });
  return { prepare$, close$, ready$, choose$ };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
