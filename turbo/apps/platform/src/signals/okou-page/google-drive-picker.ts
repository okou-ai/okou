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

export function createGoogleDrivePickerSignals(options: PickerOptions) {
  const preparation$ = state<Promise<GoogleDrivePickerConfig | null> | null>(
    null,
  );
  const config$ = state<GoogleDrivePickerConfig | null>(null);
  const resetPreparation$ = resetSignal();
  const resetPicker$ = resetSignal();

  const ready$ = computed((get) => {
    return get(preparation$);
  });
  const prepare$ = command(({ get, set }, parent: AbortSignal) => {
    const cached = get(config$);
    if (cached) {
      return Promise.resolve(cached);
    }
    const signal = set(resetPreparation$, parent);
    const preparation = set(load$, signal);
    set(preparation$, preparation);
    return preparation;
  });
  const load$ = command(async ({ get, set }, signal: AbortSignal) => {
    const config = await accept(
      get(apiClient$)(googleDrivePickerContract).getConfig({
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const available = await loadGoogleDrivePicker(signal);
    signal.throwIfAborted();
    if (!available) {
      return null;
    }
    set(config$, config.body);
    return config.body;
  });
  const close$ = command(({ set }) => {
    set(resetPreparation$);
    set(resetPicker$);
    set(preparation$, null);
    set(config$, null);
  });
  const choose$ = command(async ({ get, set }, parent: AbortSignal) => {
    const signal = set(resetPicker$, parent);
    // The cached path calls GIS synchronously while the menu click owns user activation.
    const config =
      get(config$) ?? (await (get(preparation$) ?? set(prepare$, parent)));
    signal.throwIfAborted();
    if (!config || navigator.userActivation?.isActive === false) {
      reportSelectionFailure();
      return;
    }
    const locale = get(locale$);
    const [selection] = await Promise.allSettled([
      pickGoogleDriveFiles(config, locale, signal),
    ]);
    signal.throwIfAborted();
    if (selection.status === "rejected") {
      reportSelectionFailure();
      throw selection.reason;
    }
    if (!selection.value?.files.length) {
      return;
    }
    const { files, accessToken } = selection.value;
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
