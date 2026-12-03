import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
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
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { locale$ } from "../locale.ts";
import { rootSignal$ } from "../root-signal.ts";
import { isAbortError, resetSignal } from "../utils.ts";
import type { DraftSignals } from "./chat-draft.ts";

export const googleDrivePickerEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GoogleDrivePicker];
});

interface PickerOptions {
  readonly uploadAttachment$: DraftSignals["uploadAttachment$"];
  readonly saveDraft$: Command<Promise<void>, [AbortSignal]>;
}

function reportSelectionFailure() {
  toast.error(
    i18n.t(($) => {
      return $.chat.attachments.googleDrivePicker.authorizationError;
    }),
  );
}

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

type PickerAccount = MemberConnectorOverviewEntry["accounts"][number] & {
  readonly externalEmail: string;
};

const pickerPreference$ = computed(async (get) => {
  const sessionKey = get(authenticatedSessionKey$);
  const clerk = await get(clerk$);
  if (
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

const loadPickerAccounts$ = command(async ({ get }, signal: AbortSignal) => {
  const result = await accept(
    get(apiClient$)(chatConnectorAccessContract).memberOverviewTarget({
      query: { kind: "builtin", connectorSlug: "google-drive" },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  return (result.body[0]?.accounts ?? []).filter(
    (account): account is PickerAccount => {
      return account.enabled && Boolean(account.externalEmail);
    },
  );
});

const loadPickerConfig$ = command(async ({ get }, signal: AbortSignal) => {
  const config = await accept(
    get(apiClient$)(googleDrivePickerContract).getConfig({
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  return (await loadGoogleDrivePicker(signal)) ? config.body : null;
});

interface PickerPreparation {
  readonly config: GoogleDrivePickerConfig | null;
  readonly accounts: readonly PickerAccount[];
  readonly selectedAccount: PickerAccount | undefined;
  readonly preference: ReturnType<typeof localStorageSignals> | null;
  readonly owner: string | null;
}

function accountForUpload(
  prepared: PickerPreparation,
  connectionId: string | null | undefined,
) {
  // An explicit null opens Google's account chooser for this upload.
  if (connectionId === null) {
    return undefined;
  }
  const account =
    connectionId === undefined
      ? prepared.selectedAccount
      : prepared.accounts.find((candidate) => {
          return candidate.connectionId === connectionId;
        });
  return (
    account ?? (connectionId || prepared.accounts.length > 0 ? null : undefined)
  );
}

function createUploadPickedDriveFiles(options: PickerOptions) {
  return command(
    async (
      { get, set },
      files: readonly PickedGoogleDriveFile[],
      accessToken: string,
      signal: AbortSignal,
    ) => {
      const uploadSignal = get(rootSignal$);
      const outcomes = await Promise.allSettled(
        files.map((file) => {
          return set(
            options.uploadAttachment$,
            {
              ...googleDriveAttachmentMetadata(file),
              loadFile: (fileSignal) => {
                return loadDriveFile(file, accessToken, fileSignal);
              },
            },
            uploadSignal,
          );
        }),
      );
      signal.throwIfAborted();
      await set(options.saveDraft$, signal);
      const failure = outcomes.find((outcome) => {
        return outcome.status === "rejected" && !isAbortError(outcome.reason);
      });
      if (failure?.status === "rejected") {
        throw failure.reason;
      }
    },
  );
}

export function createGoogleDrivePickerSignals(options: PickerOptions) {
  const uploadFiles$ = createUploadPickedDriveFiles(options);
  const preparation$ = state<Promise<PickerPreparation> | null>(null);
  const prepared$ = state<PickerPreparation | null>(null);
  const resetPreparation$ = resetSignal();
  const resetPicker$ = resetSignal();

  const ready$ = computed((get) => {
    return get(preparation$);
  });
  const accountChoice$ = computed((get) => {
    const prepared = get(prepared$);
    if (
      !prepared ||
      prepared.accounts.length === 0 ||
      (prepared.accounts.length === 1 && prepared.selectedAccount)
    ) {
      return null;
    }
    return {
      accounts: prepared.accounts,
      selectedConnectionId: prepared.selectedAccount?.connectionId,
    };
  });
  const load$ = command(
    async (
      { get, set },
      cachedConfig: GoogleDrivePickerConfig | null | undefined,
      signal: AbortSignal,
    ) => {
      const owner = get(authenticatedSessionKey$);
      const [config, accounts, preference] = await Promise.all([
        cachedConfig ?? set(loadPickerConfig$, signal),
        set(loadPickerAccounts$, signal),
        get(pickerPreference$),
      ]);
      signal.throwIfAborted();
      const remembered = preference ? set(preference.readFresh$) : null;
      const selectedAccount =
        accounts.length === 1 && !remembered
          ? accounts[0]
          : accounts.find((account) => {
              return account.connectionId === remembered;
            });
      const prepared = { config, accounts, selectedAccount, preference, owner };
      set(prepared$, prepared);
      return prepared;
    },
  );
  const prepare$ = command(({ get, set }, parent: AbortSignal) => {
    const signal = set(resetPreparation$, parent);
    const cachedConfig = get(prepared$)?.config;
    set(prepared$, null);
    const preparation = set(load$, cachedConfig, signal);
    set(preparation$, preparation);
    return preparation;
  });
  const close$ = command(({ set }) => {
    set(resetPreparation$);
    set(resetPicker$);
    set(preparation$, null);
    set(prepared$, null);
  });
  const choose$ = command(
    async (
      { get, set },
      connectionId: string | null | undefined,
      parent: AbortSignal,
    ) => {
      const signal = set(resetPicker$, parent);
      // The ready path calls GIS synchronously while the menu click owns user activation.
      const prepared =
        get(prepared$) ?? (await (get(preparation$) ?? set(prepare$, parent)));
      signal.throwIfAborted();
      if (
        !prepared.config ||
        prepared.owner !== get(authenticatedSessionKey$) ||
        navigator.userActivation?.isActive === false
      ) {
        reportSelectionFailure();
        return;
      }
      const account = accountForUpload(prepared, connectionId);
      if (account === null) {
        reportSelectionFailure();
        return;
      }
      const selectionAccount = account
        ? {
            email: account.externalEmail,
            onOpen: () => {
              if (
                prepared.owner === get(authenticatedSessionKey$) &&
                prepared.preference
              ) {
                set(prepared.preference.set$, account.connectionId);
              }
            },
          }
        : undefined;
      const locale = get(locale$);
      const [selection] = await Promise.allSettled([
        pickGoogleDriveFiles(prepared.config, locale, selectionAccount, signal),
      ]);
      signal.throwIfAborted();
      if (selection.status === "rejected") {
        reportSelectionFailure();
        throw selection.reason;
      }
      if (
        !selection.value?.files.length ||
        prepared.owner !== get(authenticatedSessionKey$)
      ) {
        return;
      }
      await set(
        uploadFiles$,
        selection.value.files,
        selection.value.accessToken,
        parent,
      );
    },
  );

  return { prepare$, close$, ready$, accountChoice$, choose$ };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
