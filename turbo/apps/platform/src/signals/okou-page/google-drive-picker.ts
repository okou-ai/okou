import { googleDrivePickerContract } from "@okouai/api-contracts/client/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import {
  loadGoogleDrivePicker,
  pickGoogleDriveFiles,
  type GoogleDrivePickerConfig,
  type PickedGoogleDriveFile,
} from "../../lib/google-drive-picker.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { locale$ } from "../locale.ts";
import { resetSignal } from "../utils.ts";

export const googleDrivePickerEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.GoogleDrivePicker];
});

export function createGoogleDrivePickerSignals() {
  const files$ = state<readonly PickedGoogleDriveFile[]>([]);
  const prepared$ = state<Promise<GoogleDrivePickerConfig> | null>(null);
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
  const load$ = command(async ({ get }, signal: AbortSignal) => {
    const result = await accept(
      get(apiClient$)(googleDrivePickerContract).getConfig({
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    await loadGoogleDrivePicker(signal);
    signal.throwIfAborted();
    return result.body;
  });
  const prepare$ = command(({ set }, parent: AbortSignal) => {
    const signal = set(resetPreparation$, parent);
    const prepared = set(load$, signal);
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
    async (
      { get, set },
      config: GoogleDrivePickerConfig,
      parent: AbortSignal,
    ) => {
      const signal = set(resetPicker$, parent);
      const selection = pickGoogleDriveFiles(config, get(locale$), signal);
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
