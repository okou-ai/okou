import { computed } from "ccstate";
import { cloudflareAccessConfigs$ } from "../../cloudflare-access.ts";

export const customConnectorCloudflareChoices$ = computed(async (get) => {
  const configs = await get(cloudflareAccessConfigs$);
  return (
    configs?.filter((config) => {
      return config.scope === "organization";
    }) ?? null
  );
});
