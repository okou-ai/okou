import { writeToClipboard } from "./okou-page/clipboard.ts";
import { i18n } from "../i18n/index.ts";
import { command, computed, state, type Computed, type State } from "ccstate";
import type { infer as zInfer } from "zod";
import { hostContract } from "@okouai/api-contracts/client/host";
import type { hostedSiteUrlSchema } from "@okouai/api-contracts/contracts/host";
import type { hostedDomainSettingsSchema } from "@okouai/api-contracts/contracts/hosted-site-domains";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { openSettingsBillingPlansDialog$ } from "./okou-page/settings/settings-dialog.ts";
import { detach, Reason, resetSignal } from "./utils.ts";
import { domainVerificationDeadline } from "../lib/hosted-site-domains.ts";
import { timeout } from "signal-timers";
import { now } from "../lib/time.ts";
import { setAblyLoop$ } from "./realtime.ts";

type Settings = zInfer<typeof hostedDomainSettingsSchema>;
type SiteSignal = Computed<Promise<zInfer<typeof hostedSiteUrlSchema> | null>>;
interface DomainState {
  readonly saved$: State<Settings | null>;
  readonly open$: State<boolean>;
  readonly addressMode$: State<"platform" | "custom">;
  readonly selectedDomainId$: State<string | null>;
  readonly managedDomainId$: State<string | null>;
  readonly hostname$: State<string>;
  readonly notice$: State<string | null>;
  readonly removalConfirmation$: State<boolean>;
  readonly resetVerificationSignal$: ReturnType<typeof resetSignal>;
  readonly settings$: Computed<Promise<Settings | null>>;
}

function readDomainField<T>(field$: State<T>) {
  return computed((get) => {
    return get(field$);
  });
}

export function createHostedSiteDomainSignals(site$: SiteSignal) {
  const saved$ = state<Settings | null>(null);
  const open$ = state(false);
  const addressMode$ = state<"platform" | "custom">("platform");
  const selectedDomainId$ = state<string | null>(null);
  const managedDomainId$ = state<string | null>(null);
  const hostname$ = state("");
  const notice$ = state<string | null>(null);
  const removalConfirmation$ = state(false);
  const resetVerificationSignal$ = resetSignal();
  const settings$ = computed(async (get) => {
    const site = await get(site$);
    if (!site?.isActive) {
      return null;
    }
    const saved = get(saved$);
    if (saved) {
      return saved;
    }
    const result = await accept(
      get(apiClient$)(hostContract).siteDomains({
        params: { siteId: site.siteId },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 403, 404],
    );
    return result.status === 200 ? result.body : null;
  });
  const setup$ = computed(async (get) => {
    const settings = await get(settings$);
    if (!get(open$) || !get(managedDomainId$) || !settings?.allowed) {
      return null;
    }
    const domain = settings.domains.find((item) => {
      return item.id === get(managedDomainId$);
    });
    if (!domain || domain.removing) {
      return null;
    }
    const response = await accept(
      get(apiClient$)(hostContract).siteDomainSetup({
        params: { siteId: settings.siteId, domainId: domain.id },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 402, 404],
    );
    return response.status === 200 ? response.body : null;
  });
  const effectiveUrl$ = computed((get) => {
    return get(saved$)?.effectiveUrl ?? null;
  });
  const scope: DomainState = {
    saved$,
    open$,
    addressMode$,
    selectedDomainId$,
    managedDomainId$,
    hostname$,
    notice$,
    removalConfirmation$,
    resetVerificationSignal$,
    settings$,
  };
  const updates = createDomainUpdates(scope, site$);
  return {
    open$: readDomainField(open$),
    addressMode$: readDomainField(addressMode$),
    selectedDomainId$: readDomainField(selectedDomainId$),
    managedDomainId$: readDomainField(managedDomainId$),
    hostname$: readDomainField(hostname$),
    notice$: readDomainField(notice$),
    removalConfirmation$: readDomainField(removalConfirmation$),
    settings$,
    setup$,
    effectiveUrl$,
    ...createDomainNavigation(scope, updates),
    ...createDomainMutations(scope, updates),
    expiredThrough$: updates.expiredThrough$,
    ...createDomainSelection(scope, site$, updates),
  };
}

function createDomainUpdates(scope: DomainState, site$: SiteSignal) {
  const { saved$ } = scope;
  const expiredThrough$ = state(0);
  const resetDeadlines$ = resetSignal();
  const latestRead$ = state(0);
  const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
    const read = get(latestRead$) + 1;
    set(latestRead$, read);
    const previous = get(saved$);

    const site = await get(site$);
    signal.throwIfAborted();
    if (site?.isActive) {
      const response = await accept(
        get(apiClient$)(hostContract).siteDomains({
          params: { siteId: site.siteId },
          fetchOptions: { cache: "no-store", signal },
        }),
        [200, 403, 404],
        signal,
      );
      const fresh = response.status === 200 ? response.body : null;
      signal.throwIfAborted();
      // An older read must not overwrite a later read or mutation.
      if (get(latestRead$) === read && previous === get(saved$)) {
        set(save$, fresh);
      }
    }
    return false;
  });
  // The list and detail share one deadline. A backgrounded tab may wake
  // after several attempts expired; one site read reconciles all of them.
  const schedule$ = command(({ get, set }, settings: Settings | null) => {
    const signal = set(resetDeadlines$);
    if (!settings?.allowed || get(scope.addressMode$) !== "custom") {
      return;
    }
    const deadlines = settings.domains
      .flatMap((domain) => {
        const expiresAt = domainVerificationDeadline(domain);
        return expiresAt ? [Date.parse(expiresAt)] : [];
      })
      .sort((a, b) => {
        return a - b;
      });
    const scheduleNext = () => {
      const through = get(expiredThrough$);
      const deadline = deadlines.find((time) => {
        return time > through;
      });
      if (deadline === undefined) {
        return;
      }
      timeout(
        () => {
          if (signal.aborted || deadline <= get(expiredThrough$)) {
            return;
          }
          set(expiredThrough$, Math.max(deadline, now()));
          // Keep later deadlines live even if this read stalls or fails.
          scheduleNext();
          detach(
            set(refresh$, signal),
            Reason.Deferred,
            "reconcile domain verification",
          );
        },
        Math.max(0, deadline - now()),
        { signal },
      );
    };
    scheduleNext();
  });
  const save$ = command(({ set }, settings: Settings | null) => {
    set(saved$, settings);
    set(schedule$, settings);
  });
  const resetTab$ = resetSignal();
  const watchTab$ = command(
    async ({ get, set }, settings: Settings | null, parent: AbortSignal) => {
      const signal = set(resetTab$, parent);
      signal.addEventListener(
        "abort",
        () => {
          set(resetDeadlines$);
        },
        { once: true },
      );
      const site = await get(site$);
      signal.throwIfAborted();
      if (!site?.isActive) {
        return;
      }
      set(schedule$, settings);
      // The subscription and offline entry read must be able to recover independently.
      set(
        setAblyLoop$,
        {
          scope: "member",
          topic: `hostedSiteDomainsChanged:${site.siteId}`,
          loopCommand$: refresh$,
        },
        signal,
      );
      await set(refresh$, signal);
    },
  );
  return {
    watchTab$,
    resetTab$,
    save$,
    expiredThrough$: readDomainField(expiredThrough$),
  };
}
type DomainAction = "create" | "verify" | "remove";
function createDomainCopy(notice$: DomainState["notice$"]) {
  return command(async ({ set }, value: string, signal: AbortSignal) => {
    const copied = await writeToClipboard(value);
    signal.throwIfAborted();
    const message = copied
      ? null
      : i18n.t(($) => {
          return $.artifacts.customDomain.copyFailed;
        });
    set(notice$, message);
    return copied;
  });
}

function createDomainNavigation(
  scope: DomainState,
  updates: ReturnType<typeof createDomainUpdates>,
) {
  const {
    open$,
    addressMode$,
    selectedDomainId$,
    managedDomainId$,
    hostname$,
    notice$,
    removalConfirmation$,
    settings$,
  } = scope;
  const begin$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(scope.resetVerificationSignal$);
    const settings = await get(settings$);
    signal.throwIfAborted();
    set(open$, false);
    set(notice$, null);
    const selected =
      settings?.allowed &&
      settings.domains.some((domain) => {
        return domain.id === settings.selectedDomainId && domain.ready;
      })
        ? settings.selectedDomainId
        : null;
    set(selectedDomainId$, selected);
    set(addressMode$, selected ? "custom" : "platform");
    if (selected) {
      await set(updates.watchTab$, settings, signal);
    } else {
      set(updates.resetTab$);
    }
  });
  const show$ = command(async ({ get, set }, signal: AbortSignal) => {
    set(scope.resetVerificationSignal$);
    const settings = await get(settings$);
    signal.throwIfAborted();
    if (!settings?.allowed) {
      await set(openSettingsBillingPlansDialog$, "hosted_site_domain", signal);
      signal.throwIfAborted();
      return;
    }
    set(managedDomainId$, null);
    set(hostname$, "");
    set(notice$, null);
    set(open$, true);
  });
  const back$ = command(({ set }) => {
    set(scope.resetVerificationSignal$);
    set(open$, false);
    set(notice$, null);
  });
  const stop$ = command(({ set }) => {
    set(updates.resetTab$);
    set(back$);
  });
  const choose$ = command(({ set }, id: string | null) => {
    set(selectedDomainId$, id);
    set(notice$, null);
  });
  const changeMode$ = command(
    async ({ get, set }, mode: "platform" | "custom", signal: AbortSignal) => {
      set(scope.resetVerificationSignal$);
      const settings = await get(settings$);
      signal.throwIfAborted();
      set(addressMode$, mode);
      set(open$, false);
      set(notice$, null);
      if (mode === "platform") {
        set(updates.resetTab$);
        set(selectedDomainId$, null);
        return;
      }
      if (!settings?.allowed) {
        set(selectedDomainId$, null);
        return;
      }
      const selected = settings?.domains.find((domain) => {
        return domain.id === get(selectedDomainId$) && domain.ready;
      });
      set(selectedDomainId$, selected?.id ?? null);
      if (settings?.allowed && settings.domains.length === 0) {
        set(managedDomainId$, null);
        set(hostname$, "");
        set(open$, true);
      }
      await set(updates.watchTab$, settings, signal);
    },
  );
  const manage$ = command(({ set }, id: string | null) => {
    set(scope.resetVerificationSignal$);
    set(managedDomainId$, id);
    set(notice$, null);
    set(open$, true);
  });
  const requestRemoval$ = command(({ set }, id: string) => {
    set(scope.resetVerificationSignal$);
    set(managedDomainId$, id);
    set(removalConfirmation$, true);
    set(notice$, null);
  });
  const editHostname$ = command(({ set }, value: string) => {
    set(hostname$, value);
    set(notice$, null);
  });
  const confirmRemoval$ = command(({ set }, open: boolean) => {
    return set(removalConfirmation$, open);
  });
  return {
    begin$,
    show$,
    changeMode$,
    back$,
    stop$,
    choose$,
    manage$,
    requestRemoval$,
    editHostname$,
    confirmRemoval$,
    copy$: createDomainCopy(notice$),
  };
}
const applyDomainSettings$ = command(
  (
    { get, set },
    args: {
      readonly scope: DomainState;
      readonly settings: Settings;
      readonly action: DomainAction;
      readonly domainId?: string;
    },
  ) => {
    const { scope, settings, action, domainId } = args;
    const { selectedDomainId$, notice$, managedDomainId$, hostname$, open$ } =
      scope;
    if (
      get(selectedDomainId$) &&
      !settings.domains.some((domain) => {
        return domain.id === get(selectedDomainId$) && domain.ready;
      })
    ) {
      set(selectedDomainId$, null);
    }
    set(notice$, null);
    if (action === "create") {
      set(
        managedDomainId$,
        settings.domains.find((item) => {
          return (
            item.hostname ===
            new URL(`https://${get(hostname$).trim()}`).hostname
              .toLowerCase()
              .replace(/\.$/u, "")
          );
        })?.id ?? null,
      );
    }
    if (action === "remove") {
      set(managedDomainId$, null);
      set(open$, false);
      if (get(selectedDomainId$) === domainId) {
        set(selectedDomainId$, null);
      }
    }
  },
);
function createDomainMutations(
  scope: DomainState,
  updates: ReturnType<typeof createDomainUpdates>,
) {
  const {
    settings$,
    managedDomainId$,
    hostname$,
    removalConfirmation$,
    selectedDomainId$,
    notice$,
  } = scope;
  const mutate$ = command(
    async ({ get, set }, action: DomainAction, signal: AbortSignal) => {
      const settings = await get(settings$);
      signal.throwIfAborted();
      if (!settings) {
        return;
      }
      if (action !== "remove" && !settings.allowed) {
        await set(
          openSettingsBillingPlansDialog$,
          "hosted_site_domain",
          signal,
        );
        signal.throwIfAborted();
        return;
      }
      const domain = settings.domains.find((item) => {
        return item.id === get(managedDomainId$);
      });
      if (action !== "create" && !domain) {
        return;
      }
      const api = get(apiClient$)(hostContract);
      const params = { siteId: settings.siteId, domainId: domain?.id ?? "" };
      const body = { expectedRevision: domain?.revision ?? "" };
      const response = await accept(
        action === "create"
          ? api.addSiteDomain({
              params: { siteId: settings.siteId },
              body: { hostname: get(hostname$) },
              fetchOptions: { signal },
            })
          : action === "verify"
            ? api.verifySiteDomain({ params, body, fetchOptions: { signal } })
            : api.removeSiteDomain({ params, body, fetchOptions: { signal } }),
        [200, 400, 402, 409, 503],
        signal,
      );
      signal.throwIfAborted();
      if (response.status !== 200) {
        if (action === "remove" && response.status === 503) {
          const current = await accept(
            api.siteDomains({
              params: { siteId: settings.siteId },
              fetchOptions: { signal, cache: "no-store" },
            }),
            [200],
            signal,
          );
          signal.throwIfAborted();
          set(updates.save$, current.body);
          if (get(selectedDomainId$) === domain?.id) {
            set(selectedDomainId$, null);
          }
        }
        if (response.status === 402) {
          await set(
            openSettingsBillingPlansDialog$,
            "hosted_site_domain",
            signal,
          );
          signal.throwIfAborted();
        } else {
          set(notice$, response.body.error.message);
        }
        return;
      }
      set(updates.save$, response.body);
      set(applyDomainSettings$, {
        scope,
        settings: response.body,
        action,
        domainId: domain?.id,
      });
    },
  );
  const create$ = command(({ set }, signal: AbortSignal) => {
    return set(mutate$, "create", signal);
  });
  const verify$ = command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const verificationSignal = set(scope.resetVerificationSignal$, signal);
    set(scope.notice$, null);
    await set(mutate$, "verify", verificationSignal);
    signal.throwIfAborted();
    verificationSignal.throwIfAborted();
  });
  const remove$ = command(async ({ set }, signal: AbortSignal) => {
    await set(mutate$, "remove", signal);
    signal.throwIfAborted();
    set(removalConfirmation$, false);
  });
  return { create$, verify$, remove$ };
}
function createDomainSelection(
  scope: DomainState,
  site$: SiteSignal,
  updates: ReturnType<typeof createDomainUpdates>,
) {
  const { settings$, selectedDomainId$, notice$ } = scope;
  const persist$ = command(
    async ({ get, set }, publicSlug: string, signal: AbortSignal) => {
      const settings = await get(settings$);
      signal.throwIfAborted();
      const site = await get(site$);
      signal.throwIfAborted();
      if (!settings || !site) {
        return null;
      }
      const response = await accept(
        get(apiClient$)(hostContract).selectSiteDomain({
          params: { siteId: site.siteId },
          body: {
            domainId: get(selectedDomainId$),
            expectedRevision: settings.revision,
            publicSlug: get(selectedDomainId$) ? site.publicSlug : publicSlug,
            expectedPublicSlug: site.publicSlug,
          },
          fetchOptions: { signal },
        }),
        [200, 402, 409],
        signal,
      );
      signal.throwIfAborted();
      if (response.status !== 200) {
        if (response.status === 402) {
          await set(
            openSettingsBillingPlansDialog$,
            "hosted_site_domain",
            signal,
          );
          signal.throwIfAborted();
        } else {
          set(notice$, response.body.error.message);
        }
        return null;
      }
      set(updates.save$, response.body);
      set(notice$, null);
      return response.body;
    },
  );
  return { persist$ };
}
