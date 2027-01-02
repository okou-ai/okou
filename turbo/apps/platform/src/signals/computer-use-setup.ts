import { command, computed } from "ccstate";
import { beginDeviceSetup$ } from "./device-setup.ts";
import { searchParams$, updateSearchParams$ } from "./route.ts";

export function createComputerUseGuideSignals(owner: string) {
  const computerUseDownloadDialogOpen$ = computed((get) => {
    return get(searchParams$).get("computerUseGuide") === owner;
  });
  const setComputerUseDownloadDialogOpen$ = command(
    ({ get, set }, open: boolean) => {
      const params = new URLSearchParams(get(searchParams$));
      if (open) {
        set(beginDeviceSetup$);
        params.set("computerUseGuide", owner);
      } else if (params.get("computerUseGuide") === owner) {
        params.delete("computerUseGuide");
      }
      set(updateSearchParams$, params);
    },
  );
  return { computerUseDownloadDialogOpen$, setComputerUseDownloadDialogOpen$ };
}
