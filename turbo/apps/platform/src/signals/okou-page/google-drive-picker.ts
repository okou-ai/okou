import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import type { GoogleDrivePickerSession } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Command } from "ccstate";
import { accept } from "../../lib/accept.ts";
import {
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
import { resetSignal } from "../utils.ts";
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

interface PickerOptions {
  readonly threadId: string | undefined;
  readonly connector: ComposerConnectorSignals;
  readonly refreshConnectors$: Command<void, []>;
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
    if (session.kind === "ready" || session.kind === "authorize") {
      await loadGoogleDrivePicker(signal);
    }
    return { config: config.body, session, connector };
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
    { get, set },
    options: PickerOptions,
    prepared: PickerPreparation,
    signal: AbortSignal,
  ): Promise<readonly PickedGoogleDriveFile[] | null> => {
    const { config, session, connector } = prepared;
    if (session.kind === "authorize") {
      const method = connector?.authMethods.find((candidate) => {
        return candidate.id === session.authMethod;
      });
      if (!connector || !method || method.grantKind !== "auth-code") {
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
        throw new Error(
          "Google Drive authorization is not ready for this account",
        );
      }
      return await pickGoogleDriveFiles(
        config,
        current.accessToken,
        get(locale$),
        signal,
      );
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
    return await pickGoogleDriveFiles(
      config,
      current.accessToken,
      get(locale$),
      signal,
    );
  },
);

export function createGoogleDrivePickerSignals(options: PickerOptions) {
  const files$ = state<readonly PickedGoogleDriveFile[]>([]);
  const prepared$ = state<Promise<PickerPreparation> | null>(null);
  const selection$ = state<Promise<
    readonly PickedGoogleDriveFile[] | null
  > | null>(null);
  const resetPreparation$ = resetSignal();
  const resetPicker$ = resetSignal();
  const ready$ = computed(async (get) => {
    return await get(prepared$);
  });
  const result$ = computed(async (get) => {
    return await get(selection$);
  });
  const prepare$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(resetPreparation$, parent);
    const prepared = set(load$, options.threadId, signal);
    set(prepared$, prepared);
    return prepared;
  });
  const close$ = command(({ set }) => {
    set(resetPreparation$);
    set(resetPicker$);
    set(prepared$, null);
    set(selection$, null);
  });
  const choose$ = command(
    async ({ set }, prepared: PickerPreparation, parent: AbortSignal) => {
      const signal = set(resetPicker$, parent);
      const selection = set(select$, options, prepared, signal);
      set(selection$, selection);
      const selected = await selection;
      signal.throwIfAborted();
      if (selected) {
        set(files$, selected);
      }
    },
  );
  return { files$, prepare$, close$, ready$, result$, choose$ };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
