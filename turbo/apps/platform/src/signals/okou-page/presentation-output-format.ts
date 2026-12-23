import { computed } from "ccstate";
import { userPreferences$ } from "./settings/user-preferences.ts";

export const presentationFormatPreference$ = computed(async (get) => {
  return (await get(userPreferences$)).presentationFormat;
});
