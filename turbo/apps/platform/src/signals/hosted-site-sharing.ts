import { hostedSiteLabel } from "@okouai/core/hosted-site-preview";
import { debounceCommand, resetSignal, throttleCommand } from "./utils.ts";
import { createHostedSiteDomainSignals } from "./hosted-site-domains.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import type { infer as zInfer } from "zod";
import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import { hostContract } from "@okouai/api-contracts/client/host";
import { hostedSiteUrlSlugSchema } from "@okouai/api-contracts/validators/host";
import type { hostedSiteUrlSchema } from "@okouai/api-contracts/contracts/host";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../i18n/index.ts";
import { accept } from "../lib/accept.ts";
import { resolveEditableHostedSiteDomain } from "../lib/platform-host.ts";
import { copyAttachmentLinkToClipboard } from "../views/okou-page/attachment-url.ts";
import { apiClient$ } from "./api-client.ts";
import { isHostedSiteUrl } from "./chat-page/parse-body-blocks.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
  recordHostedSiteUrlChange$,
} from "./hosted-site-url-changes.ts";
import { createShareLinkCopy } from "./share-link-copy.ts";
import { createHostedSiteBannerSignals } from "./hosted-site-banner.ts";
import { passArtifactPaywall$ } from "./okou-page/artifact-paywall.ts";
import {
  audienceOf,
  createAudienceChange,
  createSharePeopleSignals,
  type ArtifactAudienceChoice,
} from "./share-people.ts";

type SiteUrl = zInfer<typeof hostedSiteUrlSchema>;
type Validation = "unchanged" | "invalid" | "available" | "taken";

function createSiteVisibilitySignals(
  site$: Computed<Promise<SiteUrl | null>>,
  knownArtifactId?: string,
) {
  const reload$ = state(0);
  const details$ = computed(async (get) => {
    const site = await get(site$);
    if (
      !site ||
      !new URL(site.url).hostname.endsWith(
        `.${resolveEditableHostedSiteDomain()}`,
      )
    ) {
      return null;
    }
    const artifactId = knownArtifactId ?? site.artifactId;
    if (!artifactId) {
      return null;
    }
    get(reload$);
    const result = await accept(
      get(apiClient$)(artifactAccessContract).getVisibility({
        params: { artifactId },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    return result.status === 200
      ? {
          siteId: site.siteId,
          artifactId: result.body.artifactId,
          visibility: result.body.visibility,
          audienceRole: result.body.audienceRole,
        }
      : null;
  });
  const persist$ = command(
    async (
      { get, set },
      choice: ArtifactAudienceChoice,
      signal: AbortSignal,
    ) => {
      const visibility = audienceOf(choice);
      const role = typeof choice === "string" ? undefined : choice.role;
      const details = await get(details$);
      signal.throwIfAborted();
      if (
        !details ||
        (details.visibility === visibility &&
          (!role || role === details.audienceRole))
      ) {
        return false;
      }
      await accept(
        get(apiClient$)(artifactAccessContract).updateVisibility({
          params: { artifactId: details.artifactId },
          body: {
            visibility,
            ...(details.audienceRole
              ? { expectedVisibility: details.visibility, audienceRole: role }
              : {}),
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(reload$, (value) => {
        return value + 1;
      });
      await get(details$);
      signal.throwIfAborted();
      return true;
    },
  );
  const change$ = command(
    async ({ set }, choice: ArtifactAudienceChoice, signal: AbortSignal) => {
      const updated = await set(persist$, choice, signal);
      signal.throwIfAborted();
      if (updated) {
        toast.success(
          i18n.t(($) => {
            return $.artifacts.sharing.permissionsUpdated;
          }),
        );
      }
    },
  );
  return {
    visibility$: details$,
    changeVisibility$: change$,
  };
}

function createSiteUrlCheck(validation$: State<Validation>) {
  return debounceCommand(
    command(
      async (
        { get, set },
        siteId: string,
        publicSlug: string,
        checkSignal: AbortSignal,
      ) => {
        const result = await accept(
          get(apiClient$)(hostContract).siteUrlAvailability({
            params: { siteId },
            query: { publicSlug },
            fetchOptions: { signal: checkSignal },
          }),
          [200],
          checkSignal,
        );
        checkSignal.throwIfAborted();
        set(validation$, result.body.available ? "available" : "taken");
      },
    ),
    300,
  );
}

function createSiteUrlEditorSignals(
  details$: Computed<Promise<SiteUrl | null>>,
  saved$: State<SiteUrl | null>,
) {
  const draft$ = state<string | null>(null);
  const editing$ = computed((get) => {
    return get(draft$) !== null;
  });
  const validation$ = state<Validation>("unchanged");
  const saveConflict$ = state(false);
  const returnFocus$ = state(false);
  const resetCheck$ = resetSignal();
  const cancel$ = command(({ get, set }, restoreFocus = true) => {
    set(returnFocus$, restoreFocus && get(draft$) !== null);
    set(resetCheck$);
    set(draft$, null);
    set(saveConflict$, false);
  });
  const edit$ = command(async ({ get, set }, signal: AbortSignal) => {
    const details = await get(details$);
    signal.throwIfAborted();
    if (
      !details?.isActive ||
      !(await set(passArtifactPaywall$, "hosted_site_url", signal))
    ) {
      return;
    }
    set(draft$, details.publicSlug);
    set(validation$, "unchanged");
    set(saveConflict$, false);
  });
  const check$ = createSiteUrlCheck(validation$);
  const change$ = command(
    async ({ get, set }, value: string, signal: AbortSignal) => {
      const checkSignal = set(resetCheck$, signal);
      set(draft$, value);
      set(saveConflict$, false);
      if (!hostedSiteUrlSlugSchema.safeParse(value).success) {
        set(validation$, "invalid");
        return;
      }
      set(validation$, "unchanged");
      const details = await get(details$);
      signal.throwIfAborted();
      checkSignal.throwIfAborted();
      if (!details) {
        return;
      }
      if (details.publicSlug === value) {
        set(validation$, "unchanged");
        return;
      }
      await set(check$, details.siteId, value, checkSignal);
    },
  );
  const persist$ = command(async ({ get, set }, signal: AbortSignal) => {
    const details = await get(details$);
    signal.throwIfAborted();
    const draft = get(draft$);
    if (
      !details?.isActive ||
      draft === null ||
      get(validation$) !== "available"
    ) {
      return;
    }
    const result = await accept(
      get(apiClient$)(hostContract).updateSiteUrl({
        params: { siteId: details.siteId },
        body: { publicSlug: draft, expectedPublicSlug: details.publicSlug },
        fetchOptions: { signal },
      }),
      [200, 409],
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 409) {
      set(saveConflict$, true);
      return;
    }
    set(saved$, result.body);
    set(recordHostedSiteUrlChange$, details.url, result.body.url, signal);
    set(cancel$);
    toast.success(
      i18n.t(($) => {
        return $.artifacts.siteUrl.updated;
      }),
    );
  });
  return {
    draft$: computed((get) => {
      return get(draft$);
    }),
    editing$,
    validation$: computed((get) => {
      return get(validation$);
    }),
    saveConflict$: computed((get) => {
      return get(saveConflict$);
    }),
    returnFocus$: computed((get) => {
      return get(returnFocus$);
    }),
    edit$,
    change$,
    cancel$,
    save$: persist$,
  };
}

function createSiteUrlSignals(
  sourceUrl: string,
  saved$: State<SiteUrl | null>,
) {
  const currentUrl$ = computed((get) => {
    return currentHostedSiteUrl(
      get(saved$)?.url ?? sourceUrl,
      get(hostedSiteUrlChanges$),
    );
  });
  const details$ = computed(async (get) => {
    const saved = get(saved$);
    const currentUrl = get(currentUrl$);
    if (saved) {
      return {
        ...saved,
        url: currentUrl,
        publicSlug: hostedSiteLabel(new URL(currentUrl).hostname),
      };
    }
    const url = new URL(currentUrl);
    const result = await accept(
      get(apiClient$)(hostContract).siteUrl({
        params: { publicSlug: hostedSiteLabel(url.hostname) },
        query: { hostname: url.hostname },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 403, 404],
    );
    return result.status === 200 ? result.body : null;
  });
  const copyUrl$ = computed(async (get) => {
    const details = await get(details$);
    return details?.isActive
      ? (details.effectiveUrl ?? details.url)
      : currentHostedSiteUrl(sourceUrl, get(hostedSiteUrlChanges$));
  });
  return { details$, copyUrl$ };
}

function createSiteSharingSettings(
  details$: Computed<Promise<SiteUrl | null>>,
  knownArtifactId?: string,
) {
  const visibility = createSiteVisibilitySignals(details$, knownArtifactId);
  const peopleTarget$ = computed(async (get) => {
    const site = await get(visibility.visibility$);
    return site && !(site.audienceRole && site.visibility === "public")
      ? { artifactId: site.artifactId, roles: !!site.audienceRole }
      : null;
  });
  const people = createSharePeopleSignals(peopleTarget$);
  const banner = createHostedSiteBannerSignals(visibility.visibility$);
  const hasSettings$ = computed(async (get) => {
    const [details, permissions] = await Promise.all([
      get(details$),
      get(visibility.visibility$),
    ]);
    return (
      permissions !== null ||
      (details?.isActive === true &&
        new URL(details.url).hostname.endsWith(
          `.${resolveEditableHostedSiteDomain()}`,
        ))
    );
  });
  return { visibility, people, banner, hasSettings$ };
}

function createHostedSiteSaveCommand(args: {
  readonly details$: Computed<Promise<SiteUrl | null>>;
  readonly saved$: State<SiteUrl | null>;
  readonly editor: ReturnType<typeof createSiteUrlEditorSignals>;
  readonly domains: ReturnType<typeof createHostedSiteDomainSignals>;
  readonly cancel$: Command<void, []>;
  readonly linkCopy: ReturnType<typeof createShareLinkCopy>;
}) {
  const { details$, saved$, editor, domains, cancel$, linkCopy } = args;
  return throttleCommand(
    command(
      async (
        { get, set },
        domainId: string | undefined,
        signal: AbortSignal,
      ) => {
        signal.throwIfAborted();
        if (domainId !== undefined) {
          set(domains.choose$, domainId);
        }
        set(linkCopy.clear$);
        const configuration = await get(domains.settings$);
        signal.throwIfAborted();
        if (!configuration) {
          return set(editor.save$, signal);
        }
        const details = await get(details$);
        signal.throwIfAborted();
        const draft = get(editor.draft$);
        if (!details || draft === null) {
          return;
        }
        const result = await set(domains.persist$, draft, signal);
        signal.throwIfAborted();
        if (!result) {
          return;
        }
        const url = result.defaultUrl;
        if (url !== details.url) {
          set(recordHostedSiteUrlChange$, details.url, url, signal);
        }
        set(saved$, {
          ...details,
          url,
          publicSlug: hostedSiteLabel(new URL(url).hostname),
          effectiveUrl: result.effectiveUrl,
        });
        set(cancel$);
        toast.success(
          i18n.t(($) => {
            return $.artifacts.siteUrl.updated;
          }),
        );
      },
    ),
    0,
  );
}

function createHostedSiteShareSession(sourceUrl: string, artifactId?: string) {
  const saved$ = state<SiteUrl | null>(null);
  const { details$, copyUrl$: platformCopyUrl$ } = createSiteUrlSignals(
    sourceUrl,
    saved$,
  );
  const open$ = state(false);
  const editor = createSiteUrlEditorSignals(details$, saved$);
  const domains = createHostedSiteDomainSignals(details$);
  const edit$ = command(async ({ get, set }, signal: AbortSignal) => {
    await set(editor.edit$, signal);
    if (get(editor.editing$)) {
      await set(domains.begin$, signal);
    }
  });
  const cancel$ = command(({ get, set }) => {
    set(domains.stop$);
    set(editor.cancel$, get(open$));
  });
  const { visibility, people, banner, hasSettings$ } =
    createSiteSharingSettings(details$, artifactId);
  const copyUrl$ = computed(async (get) => {
    return get(domains.effectiveUrl$) ?? (await get(platformCopyUrl$));
  });
  const resetOpenSignal$ = resetSignal();
  const linkCopy = createShareLinkCopy();
  const setOpen$ = command(({ set }, open: boolean) => {
    set(open$, open);
    if (!open) {
      set(people.clear$);
      set(resetOpenSignal$);
      set(cancel$);
      set(linkCopy.clear$);
    }
  });
  const show$ = command(async ({ get, set }, parentSignal: AbortSignal) => {
    const signal = set(resetOpenSignal$, parentSignal);
    set(people.reload$);
    set(open$, true);
    const hasSettings = await get(hasSettings$);
    signal.throwIfAborted();
    if (!hasSettings) {
      set(open$, false);
      const url = await get(copyUrl$);
      signal.throwIfAborted();
      await copyAttachmentLinkToClipboard(url, signal);
    }
  });
  const copy$ = command(
    async ({ set }, address: string, signal: AbortSignal) => {
      await set(linkCopy.copy$, address, signal);
    },
  );
  const { pending$: pendingVisibility$, change$: changeVisibility$ } =
    createAudienceChange(visibility.changeVisibility$, linkCopy.clear$);
  const save$ = createHostedSiteSaveCommand({
    details$,
    saved$,
    editor,
    domains,
    cancel$,
    linkCopy,
  });
  return {
    sourceUrl,
    details$,
    copyUrl$,
    hasSettings$,
    visibility$: visibility.visibility$,
    pendingVisibility$,
    people,
    ...banner,
    changeVisibility$,
    open$: computed((get) => {
      return get(open$);
    }),
    ...editor,
    domains,
    edit$,
    cancel$,
    save$,
    inputId: `hosted-site-url-${crypto.randomUUID()}`,
    peopleInputId: `hosted-site-people-${crypto.randomUUID()}`,
    setOpen$,
    show$,
    copy$,
    copiedUrl$: linkCopy.copiedUrl$,
  };
}

export type HostedSiteShareSession = ReturnType<
  typeof createHostedSiteShareSession
>;

function createHostedSiteShareScope() {
  const source$ = state<{
    readonly url: string;
    readonly artifactId?: string;
    readonly signal: AbortSignal;
  } | null>(null);
  const view$ = computed((get) => {
    const source = get(source$);
    return (
      source && {
        ...source,
        session: createHostedSiteShareSession(source.url, source.artifactId),
      }
    );
  });
  const session$ = computed((get) => {
    return get(view$)?.session ?? null;
  });
  const resetSession$ = resetSignal();
  const select$ = command(
    (
      { get, set },
      selection: { readonly url: string; readonly artifactId?: string },
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      const signal = set(resetSession$, parentSignal);
      if (!isHostedSiteUrl(selection.url)) {
        set(source$, null);
        return;
      }
      const source = {
        url: selection.url,
        signal,
        ...(selection.artifactId ? { artifactId: selection.artifactId } : {}),
      };
      set(source$, source);

      signal.addEventListener(
        "abort",
        () => {
          if (get(source$) === source) {
            set(source$, null);
          }
        },
        { once: true },
      );
    },
  );
  return {
    view$,
    session$,
    select$,
  };
}

const scopes = Object.freeze({
  dialog: createHostedSiteShareScope(),
  sidebar: createHostedSiteShareScope(),
  "hover-card": createHostedSiteShareScope(),
});
export function getHostedSiteShareScope(surface: keyof typeof scopes) {
  return scopes[surface];
}
