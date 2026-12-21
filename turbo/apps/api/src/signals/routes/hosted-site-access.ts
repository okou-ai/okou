import { command } from "ccstate";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { welcomeThreadPreviewImageUrl } from "@okouai/core/welcome-thread-assets";
import { resolveHostedSitePreview$ } from "../services/hosted-site-preview.service";
import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import {
  checkHostedSiteAccess$,
  readHostedSitePolicy$,
} from "../services/hosted-site-access.service";
import { authorizeHostedSiteDownload$ } from "../services/hosted-site-download.service";
import {
  artifactPaywallApplies$,
  artifactPaywallRequired,
} from "../services/artifact-paywall.service";
import {
  getHostedSiteBanner$,
  updateHostedSiteBanner$,
} from "../services/hosted-site-banner.service";
import {
  authorizeHostedSiteSession$,
  exchangeHostedSiteSession$,
  hostedSiteSessionByOrigin$,
  hostedSiteSessionViewer$,
} from "../services/hosted-site-sessions.service";
import { setHostedSiteFavorite$ } from "../services/hosted-site-favorites.service";
import { readHostedSiteMailStatus$ } from "../services/hosted-site-mail-status.service";
import { conflict, notFound, resourceUnavailable } from "../../lib/error";
import type { RouteEntry } from "../route-entry";

const preview$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { hostname } = get(queryOf(hostContract.sitePreview));
  const body = await set(
    resolveHostedSitePreview$,
    {
      ...get(pathParamsOf(hostContract.sitePreview)),
      ...get(queryOf(hostContract.sitePreview)),
      userId: get(authContext$).userId,
    },
    signal,
  );
  if (!body) {
    return notFound("Website preview is unavailable");
  }
  const previewImageUrl =
    body.previewImageUrl ??
    welcomeThreadPreviewImageUrl(`https://${hostname}/`);
  return {
    status: 200 as const,
    body: { ...body, ...(previewImageUrl ? { previewImageUrl } : {}) },
  };
});

const access$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { siteId } = get(pathParamsOf(hostContract.siteAccess));
  let body = await set(checkHostedSiteAccess$, { siteId }, signal);
  if (body.decision === "authenticate") {
    const viewer = await set(
      hostedSiteSessionViewer$,
      { siteId, origin: get(queryOf(hostContract.siteAccess)).origin },
      signal,
    );
    signal.throwIfAborted();
    if (viewer) {
      body = await set(
        checkHostedSiteAccess$,
        { siteId, userId: viewer.userId },
        signal,
      );
    }
  }
  return { status: 200 as const, body };
});

const readBanner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const owner = {
    ...get(organizationAuthContext$),
    ...get(pathParamsOf(hostContract.siteBanner)),
  };
  const body = await set(getHostedSiteBanner$, owner, signal);
  if (!body) {
    return notFound("Published website not found");
  }
  // Report what visitors see: a free plan always shows the banner.
  const showBanner =
    body.showBanner || (await set(artifactPaywallApplies$, owner, signal));
  return { status: 200 as const, body: { ...body, showBanner } };
});

const updateBanner$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const input = await get(bodyResultOf(hostContract.updateSiteBanner));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const result = await set(
    updateHostedSiteBanner$,
    {
      ...get(organizationAuthContext$),
      ...get(pathParamsOf(hostContract.updateSiteBanner)),
      ...input.data,
    },
    signal,
  );
  if (result.status === "not_found") {
    return notFound("Published website not found");
  }
  if (result.status === "conflict") {
    return conflict("Website banner changed; reload before editing");
  }
  if (result.status === "pro_required") {
    return artifactPaywallRequired("Hiding the Okou banner");
  }
  return { status: 200 as const, body: result.body };
});

const download$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await set(
    authorizeHostedSiteDownload$,
    {
      ...get(pathParamsOf(hostContract.downloadAuthorization)),
      ...get(queryOf(hostContract.downloadAuthorization)),
    },
    signal,
  );
  return { status: 200 as const, body };
});

const ownerAuth = {
  requiredCapability: "host:write",
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

function sessionUnauthorized() {
  return {
    status: 401 as const,
    body: {
      error: { code: "UNAUTHORIZED", message: "Website sign-in is required" },
    },
  };
}

const authorizeSession$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  set(setResHeader$, "Referrer-Policy", "no-referrer");
  const input = await get(bodyResultOf(hostContract.authorizeSiteSession));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const result = await set(
    authorizeHostedSiteSession$,
    {
      ...get(pathParamsOf(hostContract.authorizeSiteSession)),
      ...input.data,
    },
    signal,
  );
  if (result.status === "unauthenticated") {
    return sessionUnauthorized();
  }
  if (result.status === "denied") {
    return resourceUnavailable("Website access is unavailable");
  }
  return { status: 200 as const, body: { callbackUrl: result.callbackUrl } };
});

const exchangeSession$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const input = await get(bodyResultOf(hostContract.exchangeSiteSession));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const body = await set(
    exchangeHostedSiteSession$,
    {
      ...get(pathParamsOf(hostContract.exchangeSiteSession)),
      ...input.data,
    },
    signal,
  );
  return body ? { status: 200 as const, body } : sessionUnauthorized();
});

/** Only the site's banner calls this, through its same-origin Worker endpoint. */
const favorite$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const input = await get(bodyResultOf(hostContract.siteFavorite));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const { siteId } = get(pathParamsOf(hostContract.siteFavorite));
  const viewer = await set(
    hostedSiteSessionViewer$,
    { siteId, origin: get(queryOf(hostContract.siteFavorite)).origin },
    signal,
  );
  signal.throwIfAborted();
  if (!viewer) {
    return sessionUnauthorized();
  }
  // The current sharing picks the collecting workspace. Adding re-checks the
  // site's current authority; removing is always allowed.
  const policy = await set(readHostedSitePolicy$, siteId, signal);
  if (!policy) {
    return notFound("Published website not found");
  }
  const result = await set(
    setHostedSiteFavorite$,
    { viewer, policy, favorited: input.data.favorited },
    signal,
  );
  if (result.status === "unavailable") {
    return resourceUnavailable("Favorites are not available");
  }
  if (result.status === "not_found") {
    return notFound("Published website not found");
  }
  return { status: 200 as const, body: { favorited: result.favorited } };
});

/** Only the site's same-origin Worker endpoint calls this for the site owner. */
const mailStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const input = await get(bodyResultOf(hostContract.siteMailStatus));
  signal.throwIfAborted();
  if (!input.ok) {
    return input.response;
  }
  const session = await set(
    hostedSiteSessionByOrigin$,
    { origin: get(queryOf(hostContract.siteMailStatus)).origin },
    signal,
  );
  signal.throwIfAborted();
  if (!session) {
    return sessionUnauthorized();
  }
  const policy = await set(readHostedSitePolicy$, session.siteId, signal);
  if (!policy) {
    return notFound("Published website not found");
  }
  const result = await set(
    readHostedSiteMailStatus$,
    {
      viewer: { userId: session.userId, orgId: session.orgId },
      policy,
      mailDraftIds: input.data.mailDraftIds,
    },
    signal,
  );
  if (result.status === "unavailable") {
    return resourceUnavailable("Hosted site mail status is not available");
  }
  return { status: 200 as const, body: { statuses: result.statuses } };
});

export const hostedSiteAccessRoutes: readonly RouteEntry[] = [
  {
    route: hostContract.siteBanner,
    handler: authRoute(ownerAuth, readBanner$),
  },
  {
    route: hostContract.updateSiteBanner,
    handler: authRoute(ownerAuth, updateBanner$),
  },
  {
    route: hostContract.sitePreview,
    handler: authRoute({ requiredCapability: "host:read" }, preview$),
  },
  { route: hostContract.authorizeSiteSession, handler: authorizeSession$ },
  { route: hostContract.exchangeSiteSession, handler: exchangeSession$ },
  { route: hostContract.siteAccess, handler: access$ },
  { route: hostContract.siteFavorite, handler: favorite$ },
  { route: hostContract.siteMailStatus, handler: mailStatus$ },
  { route: hostContract.downloadAuthorization, handler: download$ },
];
