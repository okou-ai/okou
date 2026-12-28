import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import type { DriveUploadAnswer } from "@okouai/api-contracts/contracts/artifact-google-drive";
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
  googleWorkspaceExport,
  openGoogleDriveFilePicker,
  readGoogleDriveAccountEmail,
  readGoogleSdkBootstrap,
  type GoogleDriveAuthorization,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { googleRemediationSwitch } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { requestDriveReview$ } from "../chat-page/drive-review.ts";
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

// Bound base64 expansion for binary Picker downloads. Larger files use
// the existing streaming transfer with the explicitly selected OAuth account.
const PICKER_INLINE_MAX_BYTES = 4 * 1024 * 1024;

interface PickerAccess {
  readonly accessToken: string;
  readonly connectionId?: string;
}

// The SDK and resource-key downloads require the regular Picker grant. An
// MCP refusal or failed read never authorizes a second download via REST.
const loadPickedFile$ = command(
  async (
    { get, set },
    file: PickedGoogleDriveFile,
    access: PickerAccess,
    threadId: string | undefined,
    signal: AbortSignal,
  ): Promise<File | null> => {
    const { connectionId, accessToken } = access;
    const format = googleWorkspaceExport(file.mimeType);
    if (
      !connectionId ||
      !threadId ||
      file.resourceKey ||
      (!format &&
        (file.sizeBytes === undefined ||
          file.sizeBytes > PICKER_INLINE_MAX_BYTES))
    ) {
      return loadDriveFile(file, accessToken, signal);
    }
    const client = get(apiClient$)(googleDrivePickerContract);
    const { name, type } = googleDriveAttachmentMetadata(file);
    const send = (answer?: DriveUploadAnswer) => {
      return accept(
        client.download({
          body: {
            chatThreadId: threadId,
            connectionId,
            fileId: file.id,
            exportMimeType: format?.mimeType,
            answer,
          },
          fetchOptions: { signal },
        }),
        [200, 403],
        signal,
        { showErrorToast: false },
      );
    };
    let response = await send();
    signal.throwIfAborted();
    while (response.status === 403) {
      const approval = response.body.approval;
      if (!approval || approval.toolName !== "download_file_content") {
        throw new Error("Drive download refused");
      }
      const choice = await set(
        requestDriveReview$,
        { approval, filename: name },
        signal,
      );
      signal.throwIfAborted();
      if (!choice) {
        return null;
      }
      response = await send({ requestId: approval.requestId, choice });
      signal.throwIfAborted();
      if (choice === "DENY_ONCE") {
        return null;
      }
      if (response.status === 200 && response.body.kind === "picker") {
        throw new Error("Drive account changed");
      }
    }
    if (response.body.kind === "picker") {
      return loadDriveFile(file, accessToken, signal);
    }
    const binary = atob(response.body.content);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return new File([bytes], name, { type });
  },
);

function createUploadPickedDriveFiles(options: PickerOptions) {
  return command(
    async (
      { set },
      files: readonly PickedGoogleDriveFile[],
      access: PickerAccess,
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
                const bytes = await set(
                  loadPickedFile$,
                  file,
                  access,
                  options.threadId,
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

const connectorRequired$ = computed(async (get) => {
  return (await get(featureSwitches$))[googleRemediationSwitch("google-drive")];
});
const pickerSession$ = command(
  async (
    { get },
    options: PickerOptions,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const response = await accept(
      get(apiClient$)(googleDrivePickerContract).getSession({
        body: {
          connectionId,
          ...(options.threadId ? { chatThreadId: options.threadId } : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    return response.body;
  },
);

const pickConnectedFiles$ = command(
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
    const connectorRequired = await get(connectorRequired$);
    signal.throwIfAborted();

    if (choice.kind === "temporary") {
      return null;
    }
    const connectionId =
      choice.kind === "saved"
        ? choice.account.connectionId
        : await set(
            requestDriveReview$,
            { oauth: { action: "connect", email: "" } },
            signal,
          );
    signal.throwIfAborted();
    if (!connectionId || owner !== get(authenticatedSessionKey$)) {
      return null;
    }
    let session = await set(pickerSession$, options, connectionId, signal);
    if (
      connectorRequired &&
      choice.kind === "saved" &&
      session.kind === "authorize" &&
      session.connectionId === connectionId
    ) {
      const reconnected = await set(
        requestDriveReview$,
        {
          oauth: {
            action: "reconnect",
            email: choice.account.externalEmail,
            connectionId,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      if (
        reconnected !== connectionId ||
        owner !== get(authenticatedSessionKey$)
      ) {
        return null;
      }
      session = await set(pickerSession$, options, connectionId, signal);
    }
    const token =
      session.kind === "ready" && session.connectionId === connectionId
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
          set(preference.set$, connectionId);
        }
        const temporary = get(temporaryDriveAccounts$);
        if (temporary) {
          set(temporaryDriveSelection$, { ...temporary, selectedId: null });
        }
      },
      signal,
    );
    return files
      ? {
          files,
          accessToken: token,
          ...(connectorRequired ? { connectionId } : {}),
        }
      : null;
  },
);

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
    const connectorRequired = await get(connectorRequired$);
    signal.throwIfAborted();
    if (choice.kind === "saved" || connectorRequired) {
      return set(pickConnectedFiles$, options, choice, config, signal);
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
    return await loadPickerAccounts(get(apiClient$));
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
      const temporary = (await get(connectorRequired$))
        ? null
        : get(temporaryDriveAccounts$);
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
      if (choice.kind === "other" && !(await get(connectorRequired$))) {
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
        await set(uploadFiles$, picked.files, picked, uploadSignal, signal);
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
