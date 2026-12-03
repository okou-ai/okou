import { artifactEditorAccess } from "./artifact-editor-access";
import { currentShareMember$ } from "./artifact-shares.service";
import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, exists, isNull, sql } from "drizzle-orm";
import { hostedSites, hostedDeployments } from "@okouai/db/runtime/hosted-site";
import { artifacts, presentationArtifacts } from "@okouai/db/schema/artifact";
import { db$, writeDb$ } from "../external/db";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { artifactPaywallApplies$ } from "./artifact-paywall.service";
import {
  hostedSiteDirectArtifact,
  hostedSiteDirectArtifactJoin,
  hostedSitePresentationArtifact,
  hostedSitePresentationArtifactJoin,
} from "./hosted-site-artifact.service";

type Owner = {
  readonly siteId: string;
  readonly userId: string;
  readonly orgId: string;
};

function ownedSite(owner: Owner) {
  return and(
    eq(hostedSites.id, owner.siteId),
    eq(hostedSites.userId, owner.userId),
    eq(hostedSites.orgId, owner.orgId),
    eq(hostedSites.linkLayoutSegment, "okou"),
    isNull(hostedSites.deletedAt),
  );
}

export const getHostedSiteBanner$ = command(
  async ({ get }, owner: Owner, signal: AbortSignal) => {
    const database = get(db$);
    const [site] = await database
      .select({
        siteId: hostedSites.id,
        showBanner: hostedSites.showBanner,
        revision: hostedSites.bannerRevision,
      })
      .from(hostedSites)
      .where(
        and(
          ownedSite(owner),
          exists(
            database
              .select({ id: hostedDeployments.id })
              .from(hostedDeployments)
              .where(
                and(
                  eq(hostedDeployments.id, hostedSites.activeDeploymentId),
                  eq(hostedDeployments.siteId, hostedSites.id),
                  eq(hostedDeployments.status, "ready"),
                  sql`NOT (${hostedDeployments.manifest} ? 'access')`,
                ),
              ),
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return site ?? null;
  },
);

export const updateHostedSiteBanner$ = command(
  async (
    { set },
    args: Owner & {
      readonly showBanner: boolean;
      readonly expectedRevision: string | null;
    },
    signal: AbortSignal,
  ) => {
    const current = await set(getHostedSiteBanner$, args, signal);
    if (!current) {
      return { status: "not_found" as const };
    }
    if (
      !args.showBanner &&
      (await set(artifactPaywallApplies$, args, signal))
    ) {
      return { status: "pro_required" as const };
    }
    const [updated] = await set(writeDb$)
      .update(hostedSites)
      .set({ showBanner: args.showBanner, bannerRevision: randomUUID() })
      .where(
        and(
          ownedSite(args),
          args.expectedRevision === null
            ? isNull(hostedSites.bannerRevision)
            : eq(hostedSites.bannerRevision, args.expectedRevision),
        ),
      )
      .returning({
        siteId: hostedSites.id,
        showBanner: hostedSites.showBanner,
        revision: hostedSites.bannerRevision,
      });
    signal.throwIfAborted();
    return updated
      ? { status: "ok" as const, body: updated }
      : { status: "conflict" as const };
  },
);

/** Call only after delivery authority and the current viewer have been checked. */
export const hostedSitePresentation$ = command(
  async (
    { get, set },
    siteId: string,
    live: { readonly alias: string; readonly viewerUserId?: string },
    signal: AbortSignal,
  ) => {
    const [site] = await get(db$)
      .select({
        orgId: hostedSites.orgId,
        userId: hostedSites.userId,
        publicSlug: hostedSites.publicSlug,
        slug: hostedSites.slug,
        showBanner: hostedSites.showBanner,
        directId: hostedSiteDirectArtifact.id,
        presentationId: hostedSitePresentationArtifact.id,
        directTitle: hostedSiteDirectArtifact.title,
        presentationTitle: hostedSitePresentationArtifact.title,
      })
      .from(hostedSites)
      .leftJoin(
        presentationArtifacts,
        eq(presentationArtifacts.hostedSiteId, hostedSites.id),
      )
      .leftJoin(
        hostedSiteDirectArtifact,
        hostedSiteDirectArtifactJoin({ matchAuthor: true }),
      )
      .leftJoin(
        hostedSitePresentationArtifact,
        hostedSitePresentationArtifactJoin({ matchAuthor: true }),
      )
      .where(
        and(
          eq(hostedSites.id, siteId),
          eq(hostedSites.linkLayoutSegment, "okou"),
          isNull(hostedSites.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!site) {
      return undefined;
    }
    // The owner's current plan decides, so a downgrade restores the banner and
    // withdraws downloads without rewriting the stored preference.
    const paywalled = await set(artifactPaywallApplies$, site, signal);
    const id = site.directId ?? site.presentationId;
    let editorArtifactId: string | undefined;
    if (id && live.alias === site.publicSlug) {
      const userId = live.viewerUserId;
      // A valid site session proves a user, not their workspace membership.
      const candidate = userId ? { userId } : null;
      const [editor] = await get(db$)
        .select({ id: artifacts.id })
        .from(artifacts)
        .where(and(eq(artifacts.id, id), artifactEditorAccess(candidate)));
      signal.throwIfAborted();
      if (editor) {
        editorArtifactId = editor.id;
      } else if (userId) {
        const [workspace] = await get(db$)
          .select({ id: artifacts.id })
          .from(artifacts)
          .where(
            and(
              eq(artifacts.id, id),
              artifactEditorAccess({ userId, orgId: site.orgId }),
            ),
          );
        signal.throwIfAborted();
        if (
          workspace &&
          (userId === site.userId ||
            (await set(currentShareMember$, site.orgId, userId, signal)))
        ) {
          editorArtifactId = workspace.id;
        }
      }
    }
    return {
      ...(editorArtifactId ? { editorArtifactId } : {}),
      showBanner: site.showBanner || paywalled,
      downloadAllowed: !paywalled,
      title: site.directTitle ?? site.presentationTitle ?? site.slug,
      siteUrl: `${hostedLinkOrigin("current", site.publicSlug)}/`,
    };
  },
);
