import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { locale$ } from "../locale.ts";
import { rootSignal$ } from "../root-signal.ts";
import { detach, isAbortError, Reason, resetSignal } from "../utils.ts";
import type { DraftSignals } from "./chat-draft.ts";

export const googleDrivePickerEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GoogleDrivePicker];
});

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

const loadPickerAccounts$ = command(async ({ get }, signal: AbortSignal) => {
  const result = await accept(
    get(apiClient$)(chatConnectorAccessContract).memberOverviewTarget({
      query: { kind: "builtin", connectorSlug: "google-drive" },
      fetchOptions: { signal },
    }),
    [200],
    signal,
    { showErrorToast: false },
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
    { showErrorToast: false },
  );
  return (await loadGoogleDrivePicker(signal)) ? config.body : null;
});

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

function createPickerPreparation() {
  const accounts$ = state<readonly PickerAccount[] | null>(null);
  const preference$ = state<ReturnType<typeof localStorageSignals> | null>(
    null,
  );
  const config$ = state<GoogleDrivePickerConfig | null | undefined>(undefined);
  const owner$ = state<string | null>(null);
  const pending$ = state<Promise<void> | null>(null);
  const resetPreparation$ = resetSignal();
  const resetIdentity$ = resetSignal();
  const identityPending$ = state<Promise<boolean> | null>(null);
  const loadIdentity$ = command(async ({ set }, signal: AbortSignal) => {
    const loaded = await loadGoogleDriveIdentity(signal);
    if (!signal.aborted) {
      set(identityPending$, null);
    }
    return loaded;
  });
  const prepareIdentity$ = command(({ get, set }, signal: AbortSignal) => {
    const pending = get(identityPending$);
    if (pending) {
      return pending;
    }
    const loading = set(loadIdentity$, set(resetIdentity$, signal));
    set(identityPending$, loading);
    return loading;
  });
  const loadAccounts$ = command(async ({ get, set }, signal: AbortSignal) => {
    const [accounts, preference] = await Promise.all([
      set(loadPickerAccounts$, signal),
      get(pickerPreference$),
    ]);
    signal.throwIfAborted();
    set(accounts$, accounts);
    set(preference$, preference);
  });
  const loadConfig$ = command(async ({ set }, signal: AbortSignal) => {
    const [config] = await Promise.allSettled([set(loadPickerConfig$, signal)]);
    signal.throwIfAborted();
    set(config$, config.status === "fulfilled" ? config.value : null);
  });
  const load$ = command(async ({ get, set }, signal: AbortSignal) => {
    await Promise.allSettled([
      set(loadAccounts$, signal),
      get(config$) ?? set(loadConfig$, signal),
    ]);
    signal.throwIfAborted();
    set(pending$, null);
  });
  const clear$ = command(({ set }) => {
    set(resetPreparation$);
    set(resetIdentity$);
    set(identityPending$, null);
    set(pending$, null);
    set(accounts$, null);
    set(preference$, null);
    set(config$, undefined);
    set(owner$, null);
  });
  const prepare$ = command(({ get, set }, parent: AbortSignal) => {
    const owner = get(authenticatedSessionKey$);
    const temporary = get(temporaryDriveSelection$);
    if (temporary?.owner === owner && temporary) {
      const accounts = temporary.accounts.filter(usableTemporaryAuthorization);
      if (accounts.length < temporary.accounts.length) {
        set(temporaryDriveSelection$, { ...temporary, accounts });
      }
    } else if (temporary) {
      set(temporaryDriveSelection$, null);
    }
    if (get(owner$) !== owner) {
      set(clear$);
      set(owner$, owner);
    }
    const pending = get(pending$);
    if (pending) {
      return pending;
    }
    const signal = set(resetPreparation$, parent);
    const preparation = set(load$, signal);
    set(pending$, preparation);
    return preparation;
  });
  const accountChoice$ = computed((get): PickerAccountSelection => {
    const ownerMatches = get(owner$) === get(authenticatedSessionKey$);
    const accounts = ownerMatches ? get(accounts$) : null;
    const preference = ownerMatches ? get(preference$) : null;
    const remembered = preference ? get(preference.get$) : null;
    const temporary = get(temporaryDriveAccounts$);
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
  });
  return {
    prepare$,
    prepareIdentity$,
    clear$,
    config$,
    pending$,
    accountChoice$,
  };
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
  const preparation = createPickerPreparation();
  const resetPicker$ = resetSignal();
  const preload$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (await get(googleDrivePickerEnabled$)) {
      signal.throwIfAborted();
      const ready = set(preparation.prepare$, signal);
      if (!hasGoogleDriveIdentity()) {
        detach(set(preparation.prepareIdentity$, signal), Reason.DomCallback);
      }
      await ready;
    }
  });
  const close$ = command(({ set }) => {
    set(resetPicker$);
    set(preparation.clear$);
  });
  const choose$ = command(
    async (
      { get, set },
      id: string | null | undefined,
      parent: AbortSignal,
    ) => {
      const signal = set(resetPicker$, parent);
      const owner = get(authenticatedSessionKey$);
      if (get(preparation.config$) === undefined) {
        await (get(preparation.pending$) ?? set(preparation.prepare$, parent));
      }
      signal.throwIfAborted();
      const config = get(preparation.config$);
      const choice = resolvePickerChoice(get(preparation.accountChoice$), id);
      if (
        !config ||
        !choice ||
        !owner ||
        owner !== get(authenticatedSessionKey$) ||
        (choice.kind === "other" &&
          navigator.userActivation?.isActive === false)
      ) {
        reportSelectionFailure();
        return;
      }
      if (choice.kind === "other" && !hasGoogleDriveIdentity()) {
        const loaded = await set(preparation.prepareIdentity$, parent);
        signal.throwIfAborted();
        if (!loaded || navigator.userActivation?.isActive === false) {
          reportSelectionFailure();
          return;
        }
      }
      const [selection] = await Promise.allSettled([
        set(pickDriveFiles$, options, choice, config, signal),
      ]);
      signal.throwIfAborted();
      if (selection.status === "rejected") {
        reportSelectionFailure();
        throw selection.reason;
      }
      if (
        selection.value?.files.length &&
        owner === get(authenticatedSessionKey$)
      ) {
        await set(
          uploadFiles$,
          selection.value.files,
          selection.value.accessToken,
          parent,
        );
      }
    },
  );
  return {
    preload$,
    prepare$: preparation.prepare$,
    close$,
    accountChoice$: preparation.accountChoice$,
    choose$,
  };
}

export type GoogleDrivePickerSignals = ReturnType<
  typeof createGoogleDrivePickerSignals
>;
