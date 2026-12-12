import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state, type Command } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import {
  authorizeGoogleDrive,
  downloadGoogleDriveAttachment,
  googleDriveAttachmentMetadata,
  hasGoogleDriveIdentity,
  loadGoogleDriveIdentity,
  loadGoogleDrivePicker,
  openGoogleDriveFilePicker,
  readGoogleDriveAccountEmail,
  type GoogleDriveAuthorization,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { locale$ } from "../locale.ts";
import { rootSignal$ } from "../root-signal.ts";
import { isAbortError, resetSignal } from "../utils.ts";
import type { DraftSignals } from "./chat-draft.ts";

interface PickerOptions {
  readonly uploadAttachment$: DraftSignals["uploadAttachment$"];
  readonly saveDraft$: Command<Promise<void>, [AbortSignal]>;
  readonly threadId?: string | undefined;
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
            return $.chat.attachments.googleDrivePicker.downloadFailed;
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

async function loadPickerAccounts(client: ApiClientFactory) {
  const result = await accept(
    client(chatConnectorAccessContract).memberOverviewTarget({
      query: { kind: "builtin", connectorSlug: "google-drive" },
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

const rememberTemporaryAccount$ = command(
  (
    { get, set },
    owner: string,
    email: string,
    authorization: GoogleDriveAuthorization,
  ) => {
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
);

const selectSavedAccount$ = command(
  (
    { get, set },
    preference: ReturnType<typeof localStorageSignals> | null,
    connectionId: string,
  ) => {
    if (preference) {
      set(preference.set$, connectionId);
    }
    const temporary = get(temporaryDriveAccounts$);
    if (temporary) {
      set(temporaryDriveSelection$, { ...temporary, selectedId: null });
    }
  },
);

const savedDriveToken$ = command(
  async (
    { get },
    account: PickerAccount,
    threadId: string | undefined,
    signal: AbortSignal,
  ) => {
    const response = await accept(
      get(apiClient$)(googleDrivePickerContract).getSession({
        body: {
          connectionId: account.connectionId,
          ...(threadId ? { chatThreadId: threadId } : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    const session = response.body;
    return session.kind === "ready" &&
      session.connectionId === account.connectionId
      ? session.accessToken
      : null;
  },
);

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
      const token = await set(
        savedDriveToken$,
        choice.account,
        options.threadId,
        signal,
      );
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
          set(selectSavedAccount$, preference, choice.account.connectionId);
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
        set(rememberTemporaryAccount$, owner, email, authorization);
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
 * A Google SDK is a page resource bound to the owner that loads it, so it
 * cannot be a computed. Opening the Add menu starts each load early enough for
 * a click to keep its user activation; a selection waits for the same load,
 * and a failed load starts over on the next request.
 */
function createSdkLoad(load: (signal: AbortSignal) => Promise<boolean>) {
  const pending$ = state<Promise<boolean> | null>(null);
  const reset$ = resetSignal();
  const run$ = command(async ({ set }, signal: AbortSignal) => {
    const loaded = await load(signal);
    signal.throwIfAborted();
    set(pending$, null);
    return loaded;
  });
  const load$ = command(({ get, set }, parent: AbortSignal) => {
    const pending = get(pending$);
    if (pending) {
      return pending;
    }
    const loading = set(run$, set(reset$, parent));
    set(pending$, loading);
    return loading;
  });
  const clear$ = command(({ set }) => {
    set(reset$);
    set(pending$, null);
  });
  return { load$, clear$ };
}

/**
 * Drive data loads when the Add menu asks for it, never when a composer
 * mounts. Each opening refreshes the accounts while the menu keeps the last
 * resolved list.
 */
function createPickerData() {
  const requests$ = state(0);
  const accounts$ = computed(async (get) => {
    if (get(requests$) === 0 || !get(authenticatedSessionKey$)) {
      return null;
    }
    return await loadPickerAccounts(get(apiClient$));
  });
  const configAttempt$ = state(0);
  const config$ = computed(async (get) => {
    get(configAttempt$);
    get(authenticatedSessionKey$);
    const result = await accept(
      get(apiClient$)(googleDrivePickerContract).getConfig({}),
      [200],
      undefined,
      { showErrorToast: false },
    );
    return result.body;
  });
  const accountChoice$ = computed(
    async (get): Promise<PickerAccountSelection> => {
      const temporary = get(temporaryDriveAccounts$);
      const [accounts, preference] = await Promise.all([
        get(accounts$),
        get(pickerPreference$),
      ]);
      const remembered = preference ? get(preference.get$) : null;
      const temporaryAccounts =
        temporary?.accounts.filter(usableTemporaryAuthorization) ?? [];
      const selectedTemporary = temporaryAccounts.find((account) => {
        return account.id === temporary?.selectedId;
      });
      // Both sources get their email from Google. Reuse the saved connection
      // once the same account appears there, keeping the user's selection.
      const savedByEmail = new Map(
        accounts?.map((account) => {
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
  // The configuration is read once per session; a failed read is retried by
  // the next request instead of being remembered.
  const readConfig$ = command(async ({ get, set }, signal: AbortSignal) => {
    const [config] = await Promise.allSettled([get(config$)]);
    signal.throwIfAborted();
    if (config.status === "rejected") {
      set(configAttempt$, (attempt) => {
        return attempt + 1;
      });
      throw config.reason;
    }
    return config.value;
  });
  return { readConfig$, accountChoice$, refresh$ };
}

function resolvePickerChoice(
  selection: PickerAccountSelection,
  requestedId: string | null | undefined,
): PickerChoice | undefined {
  const id = requestedId === undefined ? selection.selectedId : requestedId;
  if (id === null) {
    return { kind: "other" };
  }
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
  const pickerSdk = createSdkLoad(loadGoogleDrivePicker);
  const identitySdk = createSdkLoad(loadGoogleDriveIdentity);
  const resetPicker$ = resetSignal();
  const open$ = command(async ({ set }, signal: AbortSignal) => {
    set(data.refresh$);
    // Warm what a selection waits for; the selection reports its failures.
    await Promise.allSettled([
      set(data.readConfig$, signal),
      set(pickerSdk.load$, signal),
      set(identitySdk.load$, signal),
    ]);
  });
  const close$ = command(({ set }) => {
    set(resetPicker$);
    set(pickerSdk.clear$);
    set(identitySdk.clear$);
  });
  // What a selection opens, or null when Google cannot open for it.
  const readySelection$ = command(
    async (
      { get, set },
      id: string | null | undefined,
      owner: string | null,
      signal: AbortSignal,
    ) => {
      const [selection, config, sdkLoaded] = await Promise.allSettled([
        id === null ? null : get(data.accountChoice$),
        set(data.readConfig$, signal),
        set(pickerSdk.load$, signal),
      ]);
      signal.throwIfAborted();
      const choice =
        selection.status !== "fulfilled"
          ? undefined
          : selection.value
            ? resolvePickerChoice(selection.value, id)
            : ({ kind: "other" } as const);
      if (
        config.status !== "fulfilled" ||
        sdkLoaded.status !== "fulfilled" ||
        !sdkLoaded.value ||
        !choice ||
        !owner ||
        owner !== get(authenticatedSessionKey$)
      ) {
        return null;
      }
      if (choice.kind === "other") {
        const identity =
          hasGoogleDriveIdentity() || (await set(identitySdk.load$, signal));
        signal.throwIfAborted();
        if (!identity || navigator.userActivation?.isActive === false) {
          return null;
        }
      }
      return { choice, config: config.value };
    },
  );
  const choose$ = command(
    async (
      { get, set },
      id: string | null | undefined,
      parent: AbortSignal,
    ) => {
      const signal = set(resetPicker$, parent);
      const owner = get(authenticatedSessionKey$);
      const ready = await set(readySelection$, id, owner, parent);
      signal.throwIfAborted();
      if (!ready || !owner) {
        reportSelectionFailure();
        return;
      }
      const [picked] = await Promise.allSettled([
        set(pickDriveFiles$, options, ready.choice, ready.config, signal),
      ]);
      signal.throwIfAborted();
      if (picked.status === "rejected") {
        reportSelectionFailure();
        throw picked.reason;
      }
      if (
        picked.value?.files.length &&
        owner === get(authenticatedSessionKey$)
      ) {
        await set(
          uploadFiles$,
          picked.value.files,
          picked.value.accessToken,
          parent,
        );
      }
    },
  );
  return {
    open$,
    close$,
    accountChoice$: data.accountChoice$,
    choose$,
  };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
