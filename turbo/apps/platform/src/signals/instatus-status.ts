import {
  serviceStatusChangedTopic,
  serviceStatusSnapshotSchema,
  serviceStatusSummarySchema,
  serviceStatusSummaryUrl,
} from "@okouai/api-contracts/validators/service-status";
import { command, computed, state } from "ccstate";
import { isNetworkRequestError } from "../lib/network-error.ts";
import { resolvePlatformServiceStatusConfig } from "../lib/platform-host.ts";
import { fetchStartupResource } from "../lib/resource-fetch.ts";
import { captureSentryLogError } from "../lib/sentry.ts";
import { now } from "../lib/time.ts";
import { refreshChatListLayout$ } from "./chat-page/chat-list-layout.ts";
import { localStorageSignals } from "./external/local-storage.ts";
import { logger } from "./log.ts";
import { setAblyLoop$ } from "./realtime.ts";
import {
  jsonParseOr,
  onDomEventFn,
  requestWithDeadline,
  createDeferredPromise,
  throttleCommand,
  waitLoopUntil,
} from "./utils.ts";

const L = logger("ServiceStatus");
const { get$: dismissedIssueIdsRaw$, set$: setDismissedIssueIdsRaw$ } =
  localStorageSignals("closedFrames");

export interface InstatusIssue {
  readonly id: string;
  readonly status: string;
  readonly title: string;
  readonly type: "incident" | "maintenance";
}

const activeInstatusIssues$ = state<readonly InstatusIssue[]>([]);
const networkFailures$ = state(0);

function parseDismissedIssueIds(value: string | null): Set<string> {
  if (value === null) {
    return new Set();
  }

  const parsed = jsonParseOr<unknown>(value, []);
  return new Set(
    Array.isArray(parsed)
      ? parsed.filter((item): item is string => {
          return typeof item === "string";
        })
      : [],
  );
}

const dismissedIssueIds$ = computed((get) => {
  return parseDismissedIssueIds(get(dismissedIssueIdsRaw$));
});

export const visibleInstatusIssues$ = computed((get) => {
  const issues = get(activeInstatusIssues$);
  const dismissedIssueIds = get(dismissedIssueIds$);
  return issues.filter((issue) => {
    return !dismissedIssueIds.has(issue.id);
  });
});

export const dismissInstatusIssue$ = command(
  async ({ get, set }, issueId: string, signal: AbortSignal) => {
    const nextDismissedIssueIds = new Set(get(dismissedIssueIds$));
    nextDismissedIssueIds.add(issueId);
    set(
      setDismissedIssueIdsRaw$,
      JSON.stringify(Array.from(nextDismissedIssueIds)),
    );
    // Mobile notices sit above the chat list.
    await set(refreshChatListLayout$, signal);
  },
);

async function readSummary(url: string, signal: AbortSignal) {
  const read = { resource: "service_status", operation: "issues" } as const;
  const cached = await fetchStartupResource(url, read, signal);
  if (cached.ok) {
    const data: unknown = await cached.json();
    const snapshot = serviceStatusSnapshotSchema.parse(data);
    if (now() - snapshot.checkedAt < 10 * 60_000) {
      return snapshot.summary;
    }
  } else if (cached.status !== 404 && cached.status < 500) {
    throw new Error(`Service status cache returned ${cached.status}`);
  }
  // The new app can see 404 before the first write. Revisit once all live
  // and rollback APIs maintain the snapshot. An outage of the API or static
  // host still requires the independent status page.
  const current = await fetchStartupResource(
    serviceStatusSummaryUrl,
    read,
    signal,
  );
  if (!current.ok) {
    throw new Error(`Instatus summary returned ${current.status}`);
  }
  return serviceStatusSummarySchema.parse(await current.json());
}

const readServiceStatus$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<boolean> => {
    const config = resolvePlatformServiceStatusConfig(window.location.hostname);
    if (!config) {
      return false;
    }
    await waitLoopUntil(
      async (round) => {
        const [result] = await Promise.allSettled([
          requestWithDeadline(
            (requestSignal) => {
              return readSummary(config.issuesUrl, requestSignal);
            },
            8000,
            round,
          ),
        ]);
        round.throwIfAborted();
        if (result.status === "rejected") {
          const error: unknown = result.reason;
          if (
            !isNetworkRequestError(error) &&
            !(error instanceof DOMException && error.name === "TimeoutError")
          ) {
            captureSentryLogError("ServiceStatus", [
              "Invalid service status response",
              error,
            ]);
            return true;
          }
          const failures = get(networkFailures$) + 1;
          set(networkFailures$, failures);
          if (failures === 1) {
            L.warn("Service status temporarily unavailable");
          }
          if (failures === 3) {
            captureSentryLogError("ServiceStatus", [
              "Service status remains unavailable",
              error,
            ]);
          }
          return failures >= 3 ? true : { nextIntervalMs: failures * 2000 };
        }
        set(networkFailures$, 0);
        const { activeIncidents, activeMaintenances } = result.value;
        set(activeInstatusIssues$, [
          ...activeIncidents.map(({ id, name, status }): InstatusIssue => {
            return { id, title: name, status, type: "incident" };
          }),
          ...activeMaintenances.map(({ id, name, status }): InstatusIssue => {
            return { id, title: name, status, type: "maintenance" };
          }),
        ]);
        await set(refreshChatListLayout$, round);
        return true;
      },
      0,
      signal,
    );
    signal.throwIfAborted();
    return false;
  },
);

// Browser lifecycle events and Ably invalidations share one ordered reader.
const refreshServiceStatus$ = throttleCommand(readServiceStatus$, 250);

const subscribeServiceStatus$ = command(
  async ({ set }, initialization: Promise<boolean>, signal: AbortSignal) => {
    const [auth] = await Promise.allSettled([initialization]);
    signal.throwIfAborted();
    if (auth.status === "rejected" || !auth.value) {
      return false;
    }
    const attached = createDeferredPromise<boolean>(signal);
    set(
      setAblyLoop$,
      {
        scope: "service-status",
        topic: serviceStatusChangedTopic,
        loopCommand$: refreshServiceStatus$,
        options: {
          onSubscribed: () => {
            attached.resolve(true);
          },
          onError: (error) => {
            L.warn("Service status subscription unavailable", error);
            if (!attached.settled()) {
              attached.resolve(false);
            }
          },
        },
      },
      signal,
    );
    return attached.promise;
  },
);

export const setupServiceStatus$ = command(
  async ({ set }, initialization: Promise<boolean>, signal: AbortSignal) => {
    if (!resolvePlatformServiceStatusConfig(window.location.hostname)) {
      return;
    }
    const refresh = onDomEventFn(async () => {
      await set(refreshServiceStatus$, signal);
    });
    window.addEventListener("online", refresh, { signal });
    window.addEventListener(
      "pageshow",
      (event) => {
        if (event.persisted) {
          refresh(event);
        }
      },
      { signal },
    );
    document.addEventListener(
      "visibilitychange",
      (event) => {
        if (document.visibilityState === "visible") {
          refresh(event);
        }
      },
      { signal },
    );
    // Subscribe before reading to close the startup gap. A slow or unavailable
    // API must not prevent the independent public notice from appearing.
    const subscription = set(subscribeServiceStatus$, initialization, signal);
    const [startup] = await Promise.allSettled([
      requestWithDeadline(
        () => {
          return subscription;
        },
        1500,
        signal,
      ),
    ]);
    signal.throwIfAborted();
    await set(refreshServiceStatus$, signal);
    signal.throwIfAborted();
    if (startup.status === "rejected" && (await subscription)) {
      signal.throwIfAborted();
      await set(refreshServiceStatus$, signal);
    }
  },
);
