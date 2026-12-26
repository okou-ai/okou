import { command, computed, state } from "ccstate";
import { userExportContract } from "@okouai/api-contracts/client/user-export";
import { userExportChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { timeout } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { i18n } from "../../i18n/index.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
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
function statusReader(signal: AbortSignal) {
  return (client: ApiClientFactory) => {
    let terminal = false;
    const read = async () => {
      signal.throwIfAborted();
      const response = await accept(
        client(userExportContract).get({ fetchOptions: { signal } }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      const status = response.body.job?.status;
      terminal = status !== "pending" && status !== "running";
      return response.body;
    };
    return {
      request: read(),
      needsRecovery() {
        return !terminal;
      },
    };
  };
}

const reader$ = state<ReturnType<typeof statusReader> | null>(null);
const currentRead$ = computed((get) => {
  get(statusRevision$);
  return get(reader$)?.(get(apiClient$));
});

export const userExportStatus$ = computed((get) => {
  const read = get(currentRead$);
  if (!read) {
    throw new Error("Export page has not been initialized");
  }
  return read.request;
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
      if (!recovery.aborted && get(currentRead$)?.needsRecovery()) {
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
    set(reader$, () => {
      return statusReader(signal);
    });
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
