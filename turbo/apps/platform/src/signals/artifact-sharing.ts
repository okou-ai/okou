import { timeout } from "signal-timers";
import {
  audienceOf,
  createAudienceChange,
  createSharePeopleSignals,
  type ArtifactAudienceChoice,
} from "./share-people.ts";
import { command, computed, state, type Computed } from "ccstate";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import type {
  ArtifactVisibilityResponse,
  ArtifactShareRole,
  ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import type { ArtifactShareTarget } from "@okouai/api-contracts/contracts/artifact-shares";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../i18n/index.ts";
import { accept } from "../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import type { ArtifactShareIdentity } from "./attachment-resource-url.ts";
import { authenticatedWebFile } from "../lib/message-url.ts";
import { createShareLinkCopy } from "./share-link-copy.ts";
import { resetSignal } from "./utils.ts";

// Hosted sites are public publications addressed by their own URL, so the
// viewer offers their link instead of an artifact permission control.
function artifactSharingTarget(url: string): ArtifactShareTarget | null {
  const file = authenticatedWebFile(url);
  return file ? { kind: "file", id: file.id } : null;
}

export function isShareableArtifactReference(url: string): boolean {
  return (
    parseArtifactReference(url, location.origin) !== null ||
    artifactSharingTarget(url) !== null
  );
}

export interface ArtifactShareSource {
  readonly url: string;
  readonly copyUrl?: string;
  /** Canonical artifact ID when already known (e.g. catalog detail). */
  readonly artifactId?: string;
  /** A catalog publication replacing its file needs a fresh permission read. */
  readonly fileId?: string;
  readonly artifactShareIdentity$?: Computed<
    Promise<ArtifactShareIdentity | null>
  >;
}
export interface ArtifactShareStatus {
  readonly audienceRole?: ArtifactShareRole;
  readonly ownerUrl: string;
  readonly shareId: string | null;
  readonly audience: ArtifactVisibilityValue;
  readonly organization: { readonly id: string; readonly name: string };
  readonly selectedTarget: ArtifactShareTarget | null;
  readonly url: string | null;
  readonly shortUrl: string | null;
}

function visibilityToShareStatus(
  target: ArtifactShareTarget,
  response: ArtifactVisibilityResponse,
): ArtifactShareStatus {
  return {
    ownerUrl: response.ownerUrl,
    shareId: null,
    audience: response.visibility,
    audienceRole: response.audienceRole,
    organization: response.organization,
    selectedTarget: response.visibility === "private" ? null : target,
    url: response.shareUrl,
    shortUrl: response.shortUrl,
  };
}

function ownedShareDetails(
  target: ArtifactShareTarget,
  artifactId: string,
  status: ArtifactShareStatus,
  fragment: string,
) {
  const copyUrl = new URL(status.ownerUrl, location.origin);
  copyUrl.hash = fragment;
  const audience =
    status.selectedTarget && status.selectedTarget.id !== target.id
      ? "private"
      : status.audience;
  return {
    target,
    artifactId,
    status,
    audience,
    copyUrl: copyUrl.href,
  } as const;
}

async function loadShareDetails(
  client: ApiClientFactory,
  source: ArtifactShareSource,
  identity: ArtifactShareIdentity | undefined,
) {
  const reference = parseArtifactReference(source.url, location.origin);
  const resolved =
    identity ??
    (reference
      ? (
          await accept(
            client(artifactReferencesContract).resolve({
              params: { reference: `${reference.hash}${reference.extension}` },
              fetchOptions: { cache: "no-store" },
            }),
            [200],
            undefined,
            { showErrorToast: false },
          )
        ).body
      : null);
  const target = resolved?.target ?? artifactSharingTarget(source.url);
  if (!target) {
    return null;
  }
  // A conversation snapshot is independent of its source resource, including
  // when its owner opens it in a normal thread's preview surface.
  if (resolved?.sharedThreadSnapshot) {
    return {
      target,
      artifactId: target.id,
      status: null,
      audience: undefined,
      copyUrl: new URL(source.copyUrl ?? source.url, location.origin).href,
    };
  }
  // Viewing access does not imply ownership. Only this endpoint authorizes the
  // permission controls; its 404 response identifies a read-only recipient.
  // Files without a canonical artifactId (e.g. user uploads) are not managed
  // artifacts and remain owner-only with link copy only.
  const queryArtifactId = source.artifactId ?? resolved?.artifactId;
  if (!queryArtifactId) {
    return {
      target,
      artifactId: target.id,
      status: null,
      audience: undefined,
      copyUrl: new URL(source.copyUrl ?? source.url, location.origin).href,
    };
  }
  const result = await accept(
    client(artifactAccessContract).getVisibility({
      params: { artifactId: queryArtifactId },
      fetchOptions: { cache: "no-store" },
    }),
    [200, 404],
    undefined,
    { showErrorToast: false },
  );
  if (result.status === 200) {
    return ownedShareDetails(
      target,
      result.body.artifactId,
      visibilityToShareStatus(target, result.body),
      reference?.fragment ?? "",
    );
  }
  return {
    target,
    artifactId: queryArtifactId,
    status: null,
    audience: undefined,
    copyUrl: new URL(source.copyUrl ?? source.url, location.origin).href,
  };
}
function createAudienceSignals(
  view$: Computed<{ source: ArtifactShareSource } | null>,
) {
  const saved$ = state<ReturnType<typeof ownedShareDetails> | null>(null);
  const details$ = computed(async (get) => {
    const source = get(view$)?.source;
    if (!source) {
      return null;
    }
    const identity = source.artifactShareIdentity$
      ? ((await get(source.artifactShareIdentity$)) ?? undefined)
      : undefined;
    const saved = get(saved$);
    if (
      saved &&
      (!identity ||
        (!identity.sharedThreadSnapshot &&
          identity.target.id === saved.target.id &&
          (source.artifactId ?? identity.artifactId) === saved.artifactId))
    ) {
      return saved;
    }
    return loadShareDetails(get(apiClient$), source, identity);
  });
  // Permission selection comes from server details, not submitted arguments.
  const persist$ = command(
    async (
      { get, set },
      choice: ArtifactAudienceChoice,
      signal: AbortSignal,
    ) => {
      const audience = audienceOf(choice);
      const role = typeof choice === "string" ? undefined : choice.role;
      const details = await get(details$);
      signal.throwIfAborted();
      if (!details?.status) {
        return;
      }
      if (
        (!role || role === details.status.audienceRole) &&
        details.audience === audience &&
        (audience === "private" ||
          details.status.selectedTarget?.id === details.target.id)
      ) {
        return;
      }
      const updated = await accept(
        get(apiClient$)(artifactAccessContract).updateVisibility({
          params: { artifactId: details.artifactId },
          body: {
            visibility: audience,
            ...(details.status.audienceRole
              ? { expectedVisibility: details.audience, audienceRole: role }
              : {}),
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(
        saved$,
        ownedShareDetails(
          details.target,
          updated.body.artifactId,
          visibilityToShareStatus(details.target, updated.body),
          new URL(details.copyUrl).hash,
        ),
      );
      toast.success(
        i18n.t(($) => {
          return $.artifacts.sharing.permissionsUpdated;
        }),
      );
    },
  );
  return {
    details$,
    persist$,
    clear$: command(({ set }) => {
      set(saved$, null);
    }),
  };
}

function sameSharedFile(url: string, source: string) {
  if (url === source) {
    return true;
  }
  const file = authenticatedWebFile(url);
  if (file) {
    return file.id === authenticatedWebFile(source)?.id;
  }
  const ref = parseArtifactReference(url, location.origin);
  return (
    !!ref && ref.hash === parseArtifactReference(source, location.origin)?.hash
  );
}

function createArtifactShareScope() {
  const requested$ = state<{ url: string; signal: AbortSignal } | null>(null);
  const selection$ = state<{
    readonly source: ArtifactShareSource;
    readonly signal: AbortSignal;
  } | null>(null);
  const view$ = computed((get) => {
    return get(selection$);
  });
  const { details$, persist$, clear$ } = createAudienceSignals(view$);
  const open$ = state(false);
  const peopleTarget$ = computed(async (get) => {
    const details = await get(details$);
    return details?.status &&
      details.target.kind === "file" &&
      !(details.status.audienceRole && details.audience === "public")
      ? { artifactId: details.artifactId, roles: !!details.status.audienceRole }
      : null;
  });
  const people = createSharePeopleSignals(peopleTarget$);
  const linkCopy = createShareLinkCopy();
  const close$ = command(({ set }) => {
    set(open$, false);
    set(people.setSearchOpen$, false);
    set(linkCopy.clear$);
  });
  const show$ = command(({ set }) => {
    set(people.reload$);
    set(open$, true);
  });
  const { pending$: pendingAudience$, change$ } = createAudienceChange(
    persist$,
    linkCopy.clear$,
  );
  const session = {
    details$,
    pendingAudience$,
    open$: computed((get) => {
      return get(open$);
    }),
    close$,
    show$,
    copy$: linkCopy.copy$,
    copiedUrl$: linkCopy.copiedUrl$,
    people,
    peopleInputId: `artifact-people-${crypto.randomUUID()}`,
    change$,
  };
  const resetSession$ = resetSignal();
  const select$ = command(
    (
      { get, set },
      source: ArtifactShareSource | null,
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      const signal = set(resetSession$, parentSignal);
      if (!source || !isShareableArtifactReference(source.url)) {
        return;
      }
      set(selection$, { source, signal });
      const requested = get(requested$);
      if (requested) {
        set(requested$, null);
        if (
          !requested.signal.aborted &&
          sameSharedFile(requested.url, source.url)
        ) {
          set(show$);
        }
      }
      signal.addEventListener(
        "abort",
        () => {
          set(selection$, null);
          set(clear$);
          set(close$);
          set(people.clear$);
          set(people.chooseInviteRole$, "viewer");
        },
        { once: true },
      );
    },
  );
  return {
    view$,
    session,
    requested$,
    select$,
  };
}

export type ArtifactShareSession = ReturnType<
  typeof createArtifactShareScope
>["session"];

// These are the singleton preview surfaces, not a URL cache.
const shareScopes = Object.freeze({
  dialog: createArtifactShareScope(),
  sidebar: createArtifactShareScope(),
  viewer: createArtifactShareScope(),
  "hover-card": createArtifactShareScope(),
});
export function getArtifactShareScope(surface: keyof typeof shareScopes) {
  return shareScopes[surface];
}

// A sidebar selection resolves its file asynchronously. Only that same
// file can consume the request, while the originating chat is still mounted.
export const showDesktopSharing$ = command(
  ({ get, set }, url: string, signal: AbortSignal) => {
    const sidebar = getArtifactShareScope("sidebar");
    set(sidebar.requested$, null);
    for (const scope of [getArtifactShareScope("dialog"), sidebar]) {
      const source = get(scope.view$)?.source;
      if (source && sameSharedFile(url, source.url)) {
        set(scope.session.show$);
        return;
      }
    }
    const request = { url, signal };
    set(sidebar.requested$, request);
    const clear = () => {
      if (get(sidebar.requested$) === request) {
        set(sidebar.requested$, null);
      }
    };
    signal.addEventListener("abort", clear, { once: true });
    timeout(
      () => {
        signal.removeEventListener("abort", clear);
        clear();
      },
      10_000,
      { signal },
    );
  },
);
