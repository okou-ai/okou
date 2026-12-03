import { computed } from "ccstate";
import type { PresentationOutputFormat } from "@okouai/core/presentation-output-format";
import { userPreferences$ } from "./settings/user-preferences.ts";

export const presentationFormatPreference$ = computed(
  async (get): Promise<PresentationOutputFormat | null | undefined> => {
    return (await get(userPreferences$)).presentationFormat;
  },
);
