import { command, computed, state } from "ccstate";
import { userExportContract } from "@okouai/api-contracts/client/user-export";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";

const statusReload$ = state(0);

export const userExportStatus$ = computed(async (get) => {
  get(statusReload$);
  const client = get(apiClient$)(userExportContract);
  const result = await accept(client.get(), [200]);
  return result.body;
});

export const reloadUserExport$ = command(({ set }) => {
  set(statusReload$, (version) => {
    return version + 1;
  });
});

export const startUserExport$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const client = get(apiClient$)(userExportContract);
    const result = await accept(
      client.post({
        body: undefined,
        fetchOptions: { signal },
      }),
      [202, 429],
      signal,
    );
    signal.throwIfAborted();

    set(reloadUserExport$);
    return result.status;
  },
);
