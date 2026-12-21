import { HOSTED_SITE_VIEWER_HEADER } from "@okouai/api-contracts/contracts/hosted-site-access";
import { checkHostedSitePolicyAccess$ } from "../services/hosted-site-access.service";
import { hostedSiteDomainRoutes } from "./hosted-site-domains";
import { resolveHostedCustomDomain$ } from "../services/hosted-site-domains.service";
import { hostedSiteAccessRoutes } from "./hosted-site-access";
import {
  hostedSiteSessionViewer$,
  type HostedSiteViewer,
} from "../services/hosted-site-sessions.service";
import { hostedSitePresentation$ } from "../services/hosted-site-banner.service";
import { hostedSiteFavoriteState$ } from "../services/hosted-site-favorites.service";
import {
  appDownloadPaywalled$,
  artifactPaywallRequired,
} from "../services/artifact-paywall.service";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { command } from "ccstate";
import {
  hostContract,
  matchesHostedSiteDownload,
} from "@okouai/api-contracts/contracts/host";

import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import {
  readHostedSiteDeliveryPolicy$,
  deleteHostedSite$,
  getHostedSiteDeployments$,
  getHostedSiteFiles$,
} from "../services/host.service";
import {
  completeHostedPublication$,
  prepareHostedPublication$,
} from "../services/hosted-site-editor.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import {
  artifactVisibilityUnavailable,
  badRequestMessage,
  conflict,
  insufficientCredits,
  notFound,
} from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { hostedSiteUrlRoutes } from "./hosted-site-url";
import { hostedSiteTitleRoutes } from "./hosted-site-title";

function internalError(message: string) {
  return {
    status: 500 as const,
    body: {
      error: { message, code: "INTERNAL_SERVER_ERROR" },
    },
  };
}

type HostServiceResult<T> =
  | { readonly status: "ok"; readonly body: T }
  | { readonly status: "suspended" }
  | { readonly status: "rate_limited" }
  | { readonly status: "forbidden" }
  | { readonly status: "bad_request"; readonly message: string }
  | { readonly status: "conflict"; readonly message: string }
  | { readonly status: "not_found"; readonly message: string }
  | { readonly status: "config_error"; readonly message: string };

function hostServiceResponse<T>(
  result: HostServiceResult<T>,
  notFoundOverride?: string,
) {
  switch (result.status) {
    case "ok": {
      return { status: 200 as const, body: result.body };
    }
    case "suspended": {
      return insufficientCredits();
    }
    case "rate_limited": {
      return {
        status: 429 as const,
        body: {
          error: {
            code: "RATE_LIMIT_EXCEEDED",
            message: "Too many publications. Try again later.",
          },
        },
      };
    }
    case "forbidden": {
      return artifactVisibilityUnavailable();
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
    case "not_found": {
      return notFound(notFoundOverride ?? result.message);
    }
    case "config_error": {
      return internalError(result.message);
    }
  }
}

function orgHostAuth(requiredCapability: "host:read" | "host:write") {
  return {
    requiredCapability,
    requireOrganization: true,
    missingOrganizationStatus: 401 as const,
  };
}

const prepareBody$ = bodyResultOf(hostContract.prepare);
const prepareInner$ = command(
  async (
    { get, set },
    requirePrivateArtifact: boolean,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);

    const bodyResult = await get(prepareBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const suspended = await set(rejectSuspendedOrg$, auth.orgId, signal);
    if (suspended) {
      return suspended;
    }

    const result = await set(
      prepareHostedPublication$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runId: "runId" in auth ? auth.runId : undefined,
      },
      {
        ...bodyResult.data,
        requirePrivateArtifact:
          requirePrivateArtifact || bodyResult.data.requirePrivateArtifact,
      },
      signal,
    );
    signal.throwIfAborted();

    return hostServiceResponse(result);
  },
);

const completeParams$ = pathParamsOf(hostContract.complete);
const deliveryParams$ = pathParamsOf(hostContract.deliveryAuthorization);
const deliveryQuery$ = queryOf(hostContract.deliveryAuthorization);
const deliveryAuthorization$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    set(setResHeader$, HOSTED_SITE_VIEWER_HEADER, "anonymous");
    const args = { ...get(deliveryParams$), ...get(deliveryQuery$) };
    if (args.hostname) {
      const binding = await set(
        resolveHostedCustomDomain$,
        args.hostname,
        signal,
      );
      if (
        !binding ||
        binding.siteId !== args.siteId ||
        binding.revision !== args.bindingRevision ||
        binding.publicSlug !== args.alias
      ) {
        return {
          status: 200 as const,
          body: { allowed: false as const, decision: "deny" as const },
        };
      }
    } else if (args.bindingRevision) {
      return {
        status: 200 as const,
        body: { allowed: false as const, decision: "deny" as const },
      };
    }
    const policy = await set(readHostedSiteDeliveryPolicy$, args, signal);
    let viewer: HostedSiteViewer | undefined;
    if (policy && policy.visibility !== "public") {
      viewer = await set(
        hostedSiteSessionViewer$,
        {
          siteId: args.siteId,
          origin: args.hostname
            ? `https://${args.hostname}`
            : hostedLinkOrigin(
                linkLayoutFromSegment(args.publicBrand),
                args.alias,
              ),
        },
        signal,
      );
      signal.throwIfAborted();
      if (viewer) {
        set(setResHeader$, HOSTED_SITE_VIEWER_HEADER, "session");
      }
    }
    const body = await set(
      checkHostedSitePolicyAccess$,
      policy,
      viewer?.userId,
      signal,
    );
    if (body.allowed && policy && args.presentation === "banner") {
      const presentation = await set(hostedSitePresentation$, policy, signal);
      if (!presentation) {
        return { status: 200 as const, body };
      }
      // Anonymous visitors have no collection, so only a verified site
      // session can favorite in place.
      const favorite =
        presentation.showBanner && viewer
          ? await set(hostedSiteFavoriteState$, { viewer, policy }, signal)
          : null;
      return {
        status: 200 as const,
        body: {
          ...body,
          presentation: favorite ? { ...presentation, favorite } : presentation,
        },
      };
    }
    return { status: 200 as const, body };
  },
);
const filesParams$ = pathParamsOf(hostContract.files);
const filesQuery$ = queryOf(hostContract.files);
const deploymentsParams$ = pathParamsOf(hostContract.deployments);
const completeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);

  const params = get(completeParams$);
  const suspended = await set(rejectSuspendedOrg$, auth.orgId, signal);
  if (suspended) {
    return suspended;
  }

  const result = await set(
    completeHostedPublication$,
    auth,
    params.deploymentId,
    signal,
  );
  signal.throwIfAborted();

  return hostServiceResponse(result);
});

const filesInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  if (await set(appDownloadPaywalled$, signal)) {
    return artifactPaywallRequired("Downloading artifacts");
  }
  const auth = get(authContext$);
  const params = get(filesParams$);
  const query = get(filesQuery$);

  const result = await set(
    getHostedSiteFiles$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      publicSlug: params.publicSlug,
      version: query.version,
      hostname: query.hostname,
    },
    signal,
  );
  signal.throwIfAborted();

  if (
    result.status === "ok" &&
    !matchesHostedSiteDownload(result.body, query)
  ) {
    return conflict(
      "Hosted deployment or file manifest changed during download",
    );
  }
  return hostServiceResponse(result);
});

const deploymentsInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(deploymentsParams$);
  const result = await set(
    getHostedSiteDeployments$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      site: params.site,
    },
    signal,
  );
  signal.throwIfAborted();

  return hostServiceResponse(result);
});

const deleteSiteParams$ = pathParamsOf(hostContract.deleteSite);
const deleteSiteInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(deleteSiteParams$);
  const result = await set(
    deleteHostedSite$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      publicSlug: params.publicSlug,
    },
    signal,
  );
  signal.throwIfAborted();

  return hostServiceResponse(result);
});

export const hostRoutes: readonly RouteEntry[] = [
  ...hostedSiteTitleRoutes,
  ...hostedSiteUrlRoutes,
  ...hostedSiteDomainRoutes,
  ...hostedSiteAccessRoutes,
  {
    route: hostContract.deliveryAuthorization,
    handler: deliveryAuthorization$,
  },
  {
    route: hostContract.preparePrivate,
    handler: authRoute(
      orgHostAuth("host:write"),
      command(({ set }, signal: AbortSignal) => {
        return set(prepareInner$, true, signal);
      }),
    ),
  },
  {
    route: hostContract.prepare,
    handler: authRoute(
      orgHostAuth("host:write"),
      command(({ set }, signal: AbortSignal) => {
        return set(prepareInner$, false, signal);
      }),
    ),
  },
  {
    route: hostContract.complete,
    handler: authRoute(orgHostAuth("host:write"), completeInner$),
  },
  {
    route: hostContract.publicFiles,
    handler: command(async ({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      const result = await set(
        getHostedSiteFiles$,
        {
          ...get(pathParamsOf(hostContract.publicFiles)),
          ...get(queryOf(hostContract.publicFiles)),
        },
        signal,
      );
      return hostServiceResponse(result, "Hosted site not found");
    }),
  },
  {
    route: hostContract.files,
    handler: authRoute({ requiredCapability: "host:read" }, filesInner$),
  },
  {
    route: hostContract.deployments,
    handler: authRoute(orgHostAuth("host:read"), deploymentsInner$),
  },
  {
    route: hostContract.deleteSite,
    handler: authRoute(orgHostAuth("host:write"), deleteSiteInner$),
  },
];
