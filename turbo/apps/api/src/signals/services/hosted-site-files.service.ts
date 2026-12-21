import { createHash } from "node:crypto";
import { command } from "ccstate";
import type { HostedSiteFilesResponse } from "@okouai/api-contracts/contracts/host";
import type { HostedSiteManifest } from "@okouai/db/jsonb-contracts/hosted-site";
import { env } from "../../lib/env";
import { createHostedSiteDownloadGrant$ } from "./hosted-site-download.service";

/** Call only after authorizing this exact deployment or immutable share snapshot. */
export const signHostedSiteFiles$ = command(
  async (
    { set },
    args: {
      readonly metadata: Omit<
        HostedSiteFilesResponse,
        "files" | "fileCount" | "size" | "downloadExpiresAt" | "manifestHash"
      >;
      readonly manifest: HostedSiteManifest;
      readonly prefix: string;
      readonly viewerId?: string;
      readonly ownerDeployment?: boolean;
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
    const manifestHash = createHash("sha256")
      .update(
        JSON.stringify(
          manifestFiles.map((file) => {
            return [
              file.path,
              file.size,
              file.sha256,
              file.contentType,
              file.immutable ?? false,
            ];
          }),
        ),
      )
      .digest("hex");
    const grant = await set(
      createHostedSiteDownloadGrant$,
      {
        ...args,
        browserDownload: true,
        manifestHash,
      },
      signal,
    );
    if (!grant) {
      throw new Error("Hosted download grant was not issued");
    }
    const files = manifestFiles.map((file) => {
      const url = new URL(grant.url);
      url.searchParams.set("path", file.path);
      return { ...file, downloadUrl: url.href };
    });
    signal.throwIfAborted();
    return {
      ...args.metadata,
      downloadExpiresAt: grant.expiresAt,
      manifestHash,
      fileCount: files.length,
      size: files.reduce((sum, file) => {
        return sum + file.size;
      }, 0),
      files,
    };
  },
);
