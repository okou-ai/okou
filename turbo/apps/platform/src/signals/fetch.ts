import { computed } from "ccstate";
import { resolveApiBase } from "./api-base.ts";

export const oauthBaseForNavigation$ = computed(resolveApiBase);
