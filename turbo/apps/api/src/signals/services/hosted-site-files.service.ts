import { command } from "ccstate";
import type { HostedSiteFilesResponse } from "@okouai/api-contracts/contracts/host";
import type { HostedSiteManifest } from "@okouai/db/jsonb-contracts/hosted-site";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import {
  createHostedSiteDownloadGrant$,
  HOSTED_SITE_DOWNLOAD_LIFETIME_MS,
} from "./hosted-site-download.service";

/** Call only after authorizing this exact deployment or immutable share snapshot. */
export const signHostedSiteFiles$ = command(
  async (
    { set },
    args: {
      readonly metadata: Omit<
        HostedSiteFilesResponse,
        "files" | "fileCount" | "size" | "downloadExpiresAt"
      >;
      readonly manifest: HostedSiteManifest;
      readonly prefix: string;
      readonly viewerId?: string;
    },
    signal: AbortSignal,
  ): Promise<HostedSiteFilesResponse> => {
    const bucket = env("R2_HOSTED_SITES_BUCKET_NAME");
    if (
      !bucket ||
      !env("R2_HOSTED_SITES_ACCESS_KEY_ID") ||
      !env("R2_HOSTED_SITES_SECRET_ACCESS_KEY")
    ) {
      throw new Error("Hosted site download storage is not configured");
    }
    const manifestFiles = Object.values(args.manifest.files).sort((a, b) => {
      return a.path.localeCompare(b.path);
    });
    const downloadExpiresAt = new Date(
      nowDate().getTime() + HOSTED_SITE_DOWNLOAD_LIFETIME_MS,
    ).toISOString();
    const grant = await set(
      createHostedSiteDownloadGrant$,
      {
        ...args,
        browserDownload: true,
        expiresAt: downloadExpiresAt,
      },
      signal,
    );
    if (!grant) {
      throw new Error("Hosted download grant was not issued");
    }
    const files = manifestFiles.map((file) => {
      const url = new URL(grant);
      url.searchParams.set("path", file.path);
      return { ...file, downloadUrl: url.href };
    });
    signal.throwIfAborted();
    return {
      ...args.metadata,
      downloadExpiresAt,
      fileCount: files.length,
      size: files.reduce((sum, file) => {
        return sum + file.size;
      }, 0),
      files,
    };
  },
);
