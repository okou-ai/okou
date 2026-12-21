import { randomBytes } from "node:crypto";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  hostedDeployments,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import {
  HOSTED_SITE_OWNER_DOWNLOAD_LIFETIME_MS,
  hostedSiteDownloadGrantSchema,
  isHostedSiteDownloadPath,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import type { HostedSiteManifest } from "@okouai/db/jsonb-contracts/hosted-site";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { env } from "../../lib/env";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { nowDate } from "../../lib/time";
import {
  isS3NotFoundError,
  putHostedSitesS3Object,
  readArtifactSharePolicyObject,
} from "../external/s3";
import { settle } from "../utils";
import { db$ } from "../external/db";
import {
  checkHostedSitePolicyAccess$,
  readHostedSitePolicy$,
  type SitePolicy,
} from "./hosted-site-access.service";

const HOSTED_SITE_DOWNLOAD_LIFETIME_MS = 5 * 60 * 1000;

function bucket() {
  const value = env("R2_HOSTED_SITES_BUCKET_NAME");
  if (!value) {
    throw new Error("Hosted site download storage is not configured");
  }
  return value;
}

/** Issue only after the caller has authorized the exact publication or snapshot. */
export const createHostedSiteDownloadGrant$ = command(
  async (
    { get, set },
    args: {
      readonly manifest: HostedSiteManifest;
      readonly prefix: string;
      readonly viewerId?: string;
      readonly browserDownload?: boolean;
      readonly manifestHash?: string;
      /** Set only for a ready, immutable deployment read from the database. */
      readonly ownerDeployment?: boolean;
      readonly authorizedPolicy?: NonNullable<SitePolicy>;
    },
    signal: AbortSignal,
  ) => {
    const policy =
      args.authorizedPolicy ??
      (await set(readHostedSitePolicy$, args.manifest.siteId, signal));
    if (!policy) {
      throw new Error("Hosted site is no longer available");
    }
    // Provider-only reads of unmanaged public sites may use direct storage.
    // Browser transfers always need original, CORS-readable delivery. Explicit
    // policies retain controlled delivery independently of visibility settings.
    if (policy.revision === null && !args.browserDownload) {
      return null;
    }
    if (!args.authorizedPolicy) {
      const access = await set(
        checkHostedSitePolicyAccess$,
        policy,
        args.viewerId,
        signal,
      );
      if (!access.allowed) {
        throw new Error("Hosted site download is no longer authorized");
      }
    }
    if (
      args.ownerDeployment &&
      (args.viewerId !== policy.site.userId ||
        !args.manifest.immutableContent ||
        !args.manifestHash ||
        args.prefix.startsWith("shared-artifacts/"))
    ) {
      throw new Error("Owner download requires an immutable owned deployment");
    }
    const issuedAt = nowDate();
    const expiresAt = new Date(
      issuedAt.getTime() +
        (args.ownerDeployment
          ? HOSTED_SITE_OWNER_DOWNLOAD_LIFETIME_MS
          : HOSTED_SITE_DOWNLOAD_LIFETIME_MS),
    ).toISOString();
    const token = randomBytes(24).toString("hex");
    const grant = hostedSiteDownloadGrantSchema.parse({
      version: 1,
      ...(args.ownerDeployment
        ? {
            mode: "owner-deployment",
            issuedAt: issuedAt.toISOString(),
            manifestHash: args.manifestHash,
            publicBrand: args.manifest.publicBrand ?? "vm0",
          }
        : {}),
      siteId: args.manifest.siteId,
      deploymentId: args.manifest.deploymentId,
      viewerId: args.viewerId ?? null,
      revision: policy.revision,
      expiresAt,
      prefix: args.prefix,
      files: args.manifest.files,
    });
    await get(
      putHostedSitesS3Object(
        bucket(),
        `site-downloads/${token}.json`,
        JSON.stringify(grant),
        "application/json",
        signal,
      ),
    );
    signal.throwIfAborted();
    const url = new URL(
      `/.okou/download/${token}`,
      hostedLinkOrigin(
        linkLayoutFromSegment(args.manifest.publicBrand ?? "vm0"),
        `dpl-${args.manifest.deploymentId}`,
      ),
    ).href;
    return { url, expiresAt };
  },
);

export const hasReadyHostedDeployment$ = command(
  async (
    { get },
    siteId: string,
    deploymentId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const database = get(db$);
    const [deployment] = await database
      .select({ id: hostedDeployments.id })
      .from(hostedDeployments)
      .where(
        and(
          eq(hostedDeployments.id, deploymentId),
          eq(hostedDeployments.siteId, siteId),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .unionAll(
        database
          .select({ id: privateHostedDeployments.id })
          .from(privateHostedDeployments)
          .where(
            and(
              eq(privateHostedDeployments.id, deploymentId),
              eq(privateHostedDeployments.siteId, siteId),
              eq(privateHostedDeployments.status, "ready"),
            ),
          ),
      )
      .limit(1);
    signal.throwIfAborted();
    return Boolean(deployment);
  },
);

export const authorizeHostedSiteDownload$ = command(
  async (
    { get, set },
    args: {
      readonly token: string;
      readonly deploymentId: string;
      readonly path: string;
    },
    signal: AbortSignal,
  ) => {
    const stored = await settle(
      get(
        readArtifactSharePolicyObject(
          bucket(),
          `site-downloads/${args.token}.json`,
          signal,
        ),
      ),
      signal,
    );
    if (!stored.ok) {
      if (isS3NotFoundError(stored.error)) {
        return { file: null };
      }
      throw stored.error;
    }
    const grant = hostedSiteDownloadGrantSchema.parse(
      JSON.parse(stored.value.buffer.toString("utf8")),
    );
    if (
      grant.deploymentId !== args.deploymentId ||
      Date.parse(grant.expiresAt) <= nowDate().getTime()
    ) {
      return { file: null };
    }
    const file = Object.hasOwn(grant.files, args.path)
      ? grant.files[args.path]
      : undefined;
    if (!file || !isHostedSiteDownloadPath(args.path)) {
      return { file: null };
    }
    // Site deletion retires deployments while retaining the Site for redeploy.
    // Copied thread/share snapshots keep their separate snapshot authority.
    if (
      !grant.prefix.startsWith("shared-artifacts/") &&
      !(await set(
        hasReadyHostedDeployment$,
        grant.siteId,
        grant.deploymentId,
        signal,
      ))
    ) {
      return { file: null };
    }
    const policy = await set(readHostedSitePolicy$, grant.siteId, signal);
    if (!policy || policy.revision !== grant.revision) {
      return { file: null };
    }
    const access = await set(
      checkHostedSitePolicyAccess$,
      policy,
      grant.viewerId ?? undefined,
      signal,
    );
    if (!access.allowed || Date.parse(grant.expiresAt) <= nowDate().getTime()) {
      return { file: null };
    }
    return {
      file: {
        key: `${grant.prefix}${args.path}`,
        contentType: file.contentType,
        size: file.size,
      },
    };
  },
);
