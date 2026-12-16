import { command, computed } from "ccstate";
import { featureGuidesContract } from "@okouai/api-contracts/contracts/feature-guides";
import { getAllFeatureStates } from "@okouai/core/feature-switch";
import { isStaffOrg } from "@okouai/core/staff-org";
import { resourceUnavailable, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  acknowledgeableFeatureGuideRevision,
  currentFeatureGuide,
  featureGuideReceipt,
  featureGuideRevision,
  importFeatureGuide$,
  markFeatureGuideSeen$,
  publishFeatureGuide$,
} from "../services/feature-guides.service";

const viewer$ = computed((get) => {
  return get(organizationAuthContext$);
});
const switchContext$ = createUserFeatureSwitchContext(viewer$);
const currentFeatureGuide$ = currentFeatureGuide(viewer$);
const deliverableEdition$ = computed(async (get) => {
  const edition = await get(currentFeatureGuide$);
  if (!edition) {
    return null;
  }
  const switches: Readonly<Record<string, boolean | undefined>> =
    getAllFeatureStates(await get(switchContext$));
  const items = edition.content.items.filter((item) => {
    // Remove this binding once no deliverable or republishable revision uses it.
    // Published revisions keep their original content and receipt identity.
    return (
      !item.featureSwitch ||
      item.featureSwitch === "singleAgent" ||
      switches[item.featureSwitch] === true
    );
  });
  return items.length > 0
    ? { ...edition, content: { ...edition.content, items } }
    : null;
});
const receipt$ = featureGuideReceipt(
  computed(async (get) => {
    const { userId } = get(organizationAuthContext$);
    const edition = await get(deliverableEdition$);
    return edition ? { userId, editionId: edition.id } : null;
  }),
);
export const currentFeatureGuideResponse$ = computed(async (get) => {
  const edition = await get(deliverableEdition$);
  const receipt = edition ? await get(receipt$) : null;
  return { edition: receipt ? null : edition };
});
const current$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(currentFeatureGuideResponse$);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});
const seenBody$ = bodyResultOf(featureGuidesContract.seen);
const seenParams$ = pathParamsOf(featureGuidesContract.seen);
const seenRevision$ = acknowledgeableFeatureGuideRevision(
  computed(async (get) => {
    const body = await get(seenBody$);
    return body.ok
      ? {
          ...get(seenParams$),
          ...get(viewer$),
          revisionId: body.data.revisionId,
        }
      : null;
  }),
);
const seen$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(seenBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { editionId } = get(seenParams$);
  // A visible edition can be acknowledged even when another edition or a
  // corrected revision was published while the user was reading it.
  const revision = await get(seenRevision$);
  signal.throwIfAborted();
  if (!revision) {
    return notFound("Published feature guide not found");
  }
  await set(
    markFeatureGuideSeen$,
    get(organizationAuthContext$).userId,
    editionId,
    body.data.revisionId,
    signal,
  );
  return { status: 200 as const, body: { seen: true as const } };
});
const importBody$ = bodyResultOf(featureGuidesContract.import);
const import$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable("Only staff can prepare feature guides");
  }
  const body = await get(importBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return {
    status: 200 as const,
    body: await set(importFeatureGuide$, body.data, userId, signal),
  };
});
const publishBody$ = bodyResultOf(featureGuidesContract.publish);
const publishParams$ = pathParamsOf(featureGuidesContract.publish);
const publishRevision$ = featureGuideRevision(
  computed(async (get) => {
    const body = await get(publishBody$);
    return body.ok && body.data.revisionId
      ? { ...get(publishParams$), revisionId: body.data.revisionId }
      : null;
  }),
);
const publish$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { orgId, userId } = get(organizationAuthContext$);
  if (!isStaffOrg(orgId)) {
    return resourceUnavailable("Only staff can publish feature guides");
  }
  const body = await get(publishBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const { editionId } = get(publishParams$);
  if (body.data.revisionId) {
    const revision = await get(publishRevision$);
    signal.throwIfAborted();
    if (!revision) {
      return notFound("Feature guide revision not found");
    }
  }
  const updated = await set(
    publishFeatureGuide$,
    editionId,
    body.data.revisionId,
    userId,
    signal,
  );
  return updated
    ? {
        status: 200 as const,
        body: { published: body.data.revisionId !== null },
      }
    : notFound("Feature guide edition not found");
});
const auth = {
  accept: ["session"],
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;
export const featureGuidesRoutes: readonly RouteEntry[] = [
  { route: featureGuidesContract.current, handler: authRoute(auth, current$) },
  { route: featureGuidesContract.seen, handler: authRoute(auth, seen$) },
  { route: featureGuidesContract.import, handler: authRoute(auth, import$) },
  { route: featureGuidesContract.publish, handler: authRoute(auth, publish$) },
];
