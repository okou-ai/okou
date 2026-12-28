import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import { googleRemediationSwitch } from "@okouai/core/feature-switch-key";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import {
  authorizeGoogleDrive,
  downloadGoogleDriveAttachment,
  googleDriveAttachmentMetadata,
  openGoogleDriveFilePicker,
  readGoogleDriveAccountEmail,
  readGoogleSdkBootstrap,
  type GoogleDriveAuthorization,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { locale$ } from "../locale.ts";
import { isAbortError, resetSignal } from "../utils.ts";
import type { DraftSignals } from "./chat-draft.ts";

interface PickerOptions {
  readonly uploadAttachment$: DraftSignals["uploadAttachment$"];
  readonly saveDraft$: Command<Promise<void>, [AbortSignal]>;
  readonly threadId?: string | undefined;
}

async function loadDriveFile(
  file: PickedGoogleDriveFile,
  accessToken: string,
  signal: AbortSignal,
): Promise<File | null> {
  const result = await downloadGoogleDriveAttachment(file, accessToken, signal);
  signal.throwIfAborted();
  if (result !== "too-large") {
    return result;
  }

  const { name: filename } = googleDriveAttachmentMetadata(file);
  toast.error(
    i18n.t(
      ($) => {
        return $.chat.attachments.fileTooLarge;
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

async function loadPickerAccounts(
  client: ApiClientFactory,
  connectorSlug: string,
) {
  const result = await accept(
    client(chatConnectorAccessContract).memberOverviewTarget({
      query: { kind: "builtin", connectorSlug },
    }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return (result.body[0]?.accounts ?? []).filter(
    (account): account is PickerAccount => {
      return account.enabled && Boolean(account.externalEmail);
    },
  );
}

function createUploadPickedDriveFiles(options: PickerOptions) {
  return command(
    async (
      { set },
      files: readonly PickedGoogleDriveFile[],
      accessToken: string,
      uploadSignal: AbortSignal,
      signal: AbortSignal,
    ) => {
      uploadSignal.throwIfAborted();
      const downloading = new Set<number>();
      const outcomes = await Promise.allSettled(
        files.map((file, index) => {
          return set(
            options.uploadAttachment$,
            {
              ...googleDriveAttachmentMetadata(file),
              loadFile: async (fileSignal) => {
                downloading.add(index);
                const bytes = await loadDriveFile(
                  file,
                  accessToken,
                  fileSignal,
                );
                downloading.delete(index);
                return bytes;
              },
            },
            uploadSignal,
          );
        }),
      );
      signal.throwIfAborted();
      // Storage reports its own errors. Only downloads that never handed
      // bytes to storage need a Drive-specific message.
      for (const index of downloading) {
        const outcome = outcomes[index];
        const file = files[index];
        if (
          file &&
          outcome?.status === "rejected" &&
          !isAbortError(outcome.reason)
        ) {
          const { name: filename } = googleDriveAttachmentMetadata(file);
          toast.error(
            i18n.t(
              ($) => {
                return $.chat.attachments.googleDrivePicker.downloadFailed;
              },
              { filename },
            ),
          );
        }
      }
      await set(options.saveDraft$, signal);
      signal.throwIfAborted();
      const failure = outcomes.find((outcome) => {
        return outcome.status === "rejected" && !isAbortError(outcome.reason);
      });
      if (failure?.status === "rejected") {
        throw failure.reason;
      }
    },
  );
}

interface TemporaryPickerAccount {
  readonly id: string;
  readonly email: string;
  readonly authorization: GoogleDriveAuthorization;
}

const temporaryDriveSelection$ = state<{
  readonly owner: string;
  readonly accounts: readonly TemporaryPickerAccount[];
  readonly selectedId: string | null;
} | null>(null);

const temporaryDriveAccounts$ = computed((get) => {
  const temporary = get(temporaryDriveSelection$);
  return temporary?.owner === get(authenticatedSessionKey$) ? temporary : null;
});

function usableTemporaryAuthorization(account: TemporaryPickerAccount) {
  return (
    Number.isFinite(account.authorization.expiresAt) &&
    account.authorization.expiresAt > now() + 30_000
  );
}

type PickerChoice =
  | { readonly kind: "saved"; readonly account: PickerAccount }
  | { readonly kind: "temporary"; readonly account: TemporaryPickerAccount }
  | { readonly kind: "other" };

const pickDriveFiles$ = command(
  async (
    { get, set },
    options: PickerOptions,
    choice: PickerChoice,
    config: GoogleDrivePickerConfig,
    signal: AbortSignal,
  ) => {
    const owner = get(authenticatedSessionKey$);
    if (!owner) {
      return null;
    }
    const locale = get(locale$);
    if (choice.kind === "saved") {
      const response = await accept(
        get(apiClient$)(googleDrivePickerContract).getSession({
          body: {
            connectionId: choice.account.connectionId,
            ...(options.threadId ? { chatThreadId: options.threadId } : {}),
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      const session = response.body;
      const token =
        session.kind === "ready" &&
        session.connectionId === choice.account.connectionId
          ? session.accessToken
          : null;
      if (!token) {
        throw new Error("The saved Google Drive authorization is unavailable");
      }
      const preference = await get(pickerPreference$);
      signal.throwIfAborted();
      if (owner !== get(authenticatedSessionKey$)) {
        return null;
      }
      const files = await openGoogleDriveFilePicker(
        config,
        locale,
        token,
        () => {
          if (preference) {
            set(preference.set$, choice.account.connectionId);
          }
          const temporary = get(temporaryDriveAccounts$);
          if (temporary) {
            set(temporaryDriveSelection$, { ...temporary, selectedId: null });
          }
        },
        signal,
      );
      return files ? { files, accessToken: token } : null;
    }
    const authorization =
      choice.kind === "temporary"
        ? choice.account.authorization
        : await authorizeGoogleDrive(config.clientId, signal);
    if (!authorization) {
      return null;
    }
    const email = await readGoogleDriveAccountEmail(
      authorization.accessToken,
      signal,
    );
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$)) {
      return null;
    }
    if (
      choice.kind === "temporary" &&
      email.toLowerCase() !== choice.account.email.toLowerCase()
    ) {
      throw new Error("Google Drive authorized a different account");
    }
    const files = await openGoogleDriveFilePicker(
      config,
      locale,
      authorization.accessToken,
      () => {
        const id = `temporary:${email.toLowerCase()}`;
        const accounts = get(temporaryDriveAccounts$)?.accounts ?? [];
        set(temporaryDriveSelection$, {
          owner,
          accounts: [
            ...accounts.filter((account) => {
              return account.id !== id && usableTemporaryAuthorization(account);
            }),
            { id, email, authorization },
          ],
          selectedId: id,
        });
      },
      signal,
    );
    return files ? { files, accessToken: authorization.accessToken } : null;
  },
);

interface PickerAccountSelection {
  readonly accounts: readonly PickerAccount[] | null;
  readonly temporaryAccounts: readonly TemporaryPickerAccount[];
  readonly selectedId: string | undefined;
}

/**
 * Drive data loads when the Add menu asks for it, never when a composer
 * mounts. Each opening refreshes the accounts while the menu keeps the last
 * resolved list.
 */
function createPickerData() {
  const requests$ = state(0);
  // Read each SDK once per menu opening. The page shares pending and successful
  // loads, and a click uses the attempt started before it needs user activation.
  const pickerSdk$ = computed(async (get) => {
    get(requests$);
    return await readGoogleSdkBootstrap().picker;
  });
  const identitySdk$ = computed(async (get) => {
    get(requests$);
    return await readGoogleSdkBootstrap().identity;
  });
  const accounts$ = computed(async (get) => {
    if (get(requests$) === 0 || !get(authenticatedSessionKey$)) {
      return null;
    }
    const client = get(apiClient$);
    const switches = await get(featureSwitches$);
    const workspaceEnabled = switches[googleRemediationSwitch("google-drive")];
    const [legacy, workspace] = await Promise.all([
      loadPickerAccounts(client, "google-drive"),
      workspaceEnabled
        ? loadPickerAccounts(client, "google-workspace-drive-mcp")
        : [],
    ]);
    return { accounts: [...legacy, ...workspace], workspaceEnabled };
  });
  // Reopening Add can retry a failed request. Share both pending and
  // successful configuration reads only within the current session.
  const readConfig$ = computed((get) => {
    get(authenticatedSessionKey$);
    const client = get(apiClient$)(googleDrivePickerContract);
    let config: GoogleDrivePickerConfig | undefined;
    let pending: Promise<GoogleDrivePickerConfig> | undefined;
    const load = async () => {
      using _read = {
        [Symbol.dispose]() {
          pending = undefined;
        },
      };
      const result = await accept(client.getConfig({}), [200], undefined, {
        showErrorToast: false,
      });
      config = result.body;
      return config;
    };
    return () => {
      if (config) {
        return config;
      }
      pending ??= load();
      return pending;
    };
  });
  const config$ = computed(async (get) => {
    get(requests$);
    return await get(readConfig$)();
  });
  const accountChoice$ = computed(
    async (get): Promise<PickerAccountSelection> => {
      const temporary = get(temporaryDriveAccounts$);
      const [saved, preference] = await Promise.all([
        get(accounts$),
        get(pickerPreference$),
      ]);
      const accounts = saved?.accounts ?? null;
      const remembered = preference ? get(preference.get$) : null;
      const temporaryAccounts =
        temporary?.accounts.filter(usableTemporaryAuthorization) ?? [];
      const selectedTemporary = temporaryAccounts.find((account) => {
        return account.id === temporary?.selectedId;
      });
      // A matching email cannot identify which of two independent grants
      // the member wants. Keep temporary sessions distinct during rollout.
      const savedByEmail = new Map(
        saved?.workspaceEnabled
          ? []
          : accounts?.map((account) => {
              return [account.externalEmail.toLowerCase(), account] as const;
            }),
      );
      const savedForTemporary = selectedTemporary
        ? savedByEmail.get(selectedTemporary.email.toLowerCase())
        : undefined;
      const selectedSaved =
        accounts?.find((account) => {
          return account.connectionId === remembered;
        }) ?? (accounts?.length === 1 && !remembered ? accounts[0] : undefined);
      return {
        accounts,
        temporaryAccounts: temporaryAccounts.filter((account) => {
          return !savedByEmail.has(account.email.toLowerCase());
        }),
        selectedId:
          savedForTemporary?.connectionId ??
          selectedTemporary?.id ??
          selectedSaved?.connectionId,
      };
    },
  );
  const refresh$ = command(({ get, set }) => {
    const owner = get(authenticatedSessionKey$);
    const temporary = get(temporaryDriveSelection$);
    if (temporary?.owner === owner) {
      const accounts = temporary.accounts.filter(usableTemporaryAuthorization);
      if (accounts.length < temporary.accounts.length) {
        set(temporaryDriveSelection$, { ...temporary, accounts });
      }
    } else if (temporary) {
      set(temporaryDriveSelection$, null);
    }
    set(requests$, (requests) => {
      return requests + 1;
    });
  });
  return { pickerSdk$, identitySdk$, config$, accountChoice$, refresh$ };
}

function resolvePickerChoice(
  selection: PickerAccountSelection,
  id: string,
): PickerChoice | undefined {
  const temporary = selection.temporaryAccounts.find((account) => {
    return account.id === id && usableTemporaryAuthorization(account);
  });
  if (temporary) {
    return { kind: "temporary", account: temporary };
  }
  const saved = selection.accounts?.find((account) => {
    return account.connectionId === id;
  });
  return saved ? { kind: "saved", account: saved } : undefined;
}

export function createGoogleDrivePickerSignals(options: PickerOptions) {
  const uploadFiles$ = createUploadPickedDriveFiles(options);
  const data = createPickerData();
  const resetPicker$ = resetSignal();
  const selection$ = state<Promise<unknown> | null>(null);
  const open$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(selection$, null);
    set(data.refresh$);
    // Start what a selection waits for; the selection reports its failures.
    await Promise.allSettled([
      get(data.config$),
      get(data.pickerSdk$),
      get(data.identitySdk$),
    ]);
    signal.throwIfAborted();
  });
  const close$ = command(({ set }) => {
    set(resetPicker$);
    set(selection$, null);
  });
  // What a selection opens, or null when Google cannot open for it.
  const readySelection$ = command(
    async (
      { get },
      id: string | null,
      owner: string | null,
      signal: AbortSignal,
    ) => {
      const [selection, config, sdkLoaded] = await Promise.allSettled([
        id === null ? null : get(data.accountChoice$),
        get(data.config$),
        get(data.pickerSdk$),
      ]);
      signal.throwIfAborted();
      if (selection.status === "rejected") {
        throw selection.reason;
      }
      if (config.status === "rejected") {
        throw config.reason;
      }
      if (sdkLoaded.status === "rejected") {
        throw sdkLoaded.reason;
      }
      const choice =
        selection.value && id !== null
          ? resolvePickerChoice(selection.value, id)
          : ({ kind: "other" } as const);
      if (
        !sdkLoaded.value ||
        !choice ||
        !owner ||
        owner !== get(authenticatedSessionKey$)
      ) {
        return null;
      }
      if (choice.kind === "other") {
        const identity = await get(data.identitySdk$);
        signal.throwIfAborted();
        if (!identity || navigator.userActivation?.isActive === false) {
          return null;
        }
      }
      return { choice, config: config.value };
    },
  );
  const select$ = command(
    async ({ get, set }, id: string | null, parent: AbortSignal) => {
      const signal = set(resetPicker$, parent);
      const owner = get(authenticatedSessionKey$);
      const ready = await set(readySelection$, id, owner, signal);
      signal.throwIfAborted();
      if (!ready || !owner) {
        throw new Error("Google Drive Picker is not available");
      }
      const picked = await set(
        pickDriveFiles$,
        options,
        ready.choice,
        ready.config,
        signal,
      );
      signal.throwIfAborted();
      if (picked?.files.length && owner === get(authenticatedSessionKey$)) {
        return picked;
      }
      return null;
    },
  );
  const choose$ = command(
    async (
      { get, set },
      id: string | null,
      uploadSignal: AbortSignal,
      signal: AbortSignal,
    ) => {
      const selection = set(select$, id, signal);
      set(selection$, selection);
      const picked = await selection;
      signal.throwIfAborted();
      if (get(selection$) === selection) {
        set(selection$, null);
      }
      if (picked) {
        await set(
          uploadFiles$,
          picked.files,
          picked.accessToken,
          uploadSignal,
          signal,
        );
      }
    },
  );
  return {
    open$,
    close$,
    accountChoice$: data.accountChoice$,
    selection$: computed((get) => {
      return get(selection$);
    }),
    choose$,
  };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
