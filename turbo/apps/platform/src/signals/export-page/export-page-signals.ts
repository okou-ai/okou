import { command, computed, state } from "ccstate";
import { userExportContract } from "@okouai/api-contracts/client/user-export";
import { userExportChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { timeout } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { i18n } from "../../i18n/index.ts";
import { apiClient$ } from "../api-client.ts";
import { logger } from "../log.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { resetSignal } from "../utils.ts";

const L = logger("UserExport");
const statusRevision$ = state(0);
const exportStartError$ = state<string | null>(null);
const resetRecovery$ = resetSignal();

export const userExportStartError$ = computed((get) => {
  return get(exportStartError$);
});

// A terminal response for the current read is the only reason to skip the
// one-shot recovery. A rejected or still-pending read cannot establish that
// the job has finished, and remains observable by the page's Loadable.
const currentRead$ = computed((get) => {
  get(statusRevision$);
  const client = get(apiClient$)(userExportContract);
  let terminal = false;
  const read = async () => {
    const response = await accept(client.get(), [200]);
    const status = response.body.job?.status;
    terminal = status !== "pending" && status !== "running";
    return response.body;
  };
  return {
    request: read(),
    needsRecovery: () => {
      return !terminal;
    },
  };
});
export const userExportStatus$ = computed((get) => {
  return get(currentRead$).request;
});

const refreshUserExportStatus$ = command(({ get, set }) => {
  set(statusRevision$, get(statusRevision$) + 1);
});

const readUserExport$ = command(({ get, set }, signal: AbortSignal) => {
  set(refreshUserExportStatus$);
  // Allow one full ten-minute worker schedule plus execution time for a
  // missed terminal notification. This check never schedules another check.
  const recovery = set(resetRecovery$, signal);
  timeout(
    () => {
      if (!recovery.aborted && get(currentRead$).needsRecovery()) {
        set(refreshUserExportStatus$);
      }
    },
    11 * 60_000,
    { signal: recovery },
  );
});

export const initializeUserExport$ = command(
  ({ set }, signal: AbortSignal): void => {
    signal.throwIfAborted();
    set(exportStartError$, null);
    set(
      setAblyInvalidationLoop$,
      {
        scope: "user",
        topic: userExportChangedTopic,
        invalidations: [refreshUserExportStatus$],
        reconcile: true,
        options: {
          onError: (error) => {
            L.warn("User export subscription unavailable", error);
          },
        },
      },
      signal,
    );
    set(readUserExport$, signal);
  },
);

export const startUserExport$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    set(exportStartError$, null);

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

    if (result.status === 429) {
      set(
        exportStartError$,
        i18n.t(($) => {
          return $.settings.export.errors.rateLimited;
        }),
      );
    }
    set(readUserExport$, signal);
  },
);
