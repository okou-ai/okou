import type {
  HostedArtifactKind,
  HostedSiteCompleteResponse,
} from "@okouai/api-contracts/contracts/host";
import { completeHostedSite, prepareHostedSite } from "../api/domains/host";
import { ApiRequestError } from "../api/core/client-factory";
import { readStaticSiteFile, scanStaticSite } from "./static-site";
import { bundleFingerprint, readHostedPreview } from "./preview";
import {
  hostedSiteAudiences,
  acknowledgeHostedSiteVisibility,
  type HostedSiteCliVisibility,
  hostedSiteEmailRecipients,
  shareHostedSitePrivately,
} from "./visibility";
import type { HostedSiteShare } from "../api/domains/hosted-site-sharing";

interface PublishStaticSiteProgress {
  readonly phase: "preparing" | "uploading";
  readonly fileCount?: number;
  readonly path?: string;
}

interface PublishStaticSiteResult {
  readonly visibility: HostedSiteCliVisibility;
  readonly shares?: readonly HostedSiteShare[];
  readonly title: string;
  readonly siteId: string;
  readonly deploymentId: string;
  readonly publicSlug: string;
  readonly url: string;
  readonly deploymentVersion?: number;
  readonly artifactUrl?: string;
  readonly aliasUrl?: string;
  readonly isActive?: boolean;
  readonly activeDeploymentVersion?: number;
  readonly fileCount: number;
  readonly size: number;
  readonly previewImageUrl?: string;
}

interface PublishStaticSiteOptions {
  readonly visibility?: HostedSiteCliVisibility;
  readonly emails?: readonly string[];
  readonly dir: string;
  readonly site: string;
  readonly title?: string;
  readonly slugSuffix?: string;
  readonly baseDeploymentId?: string;
  readonly artifactKind?: HostedArtifactKind;
  readonly spaFallback?: boolean;
  readonly preview?: string;
  readonly onProgress?: (progress: PublishStaticSiteProgress) => void;
}

async function uploadHostedFile(
  uploadUrl: string,
  contentType: string,
  bytes: Uint8Array,
  label: string,
  headers?: Readonly<Record<string, string>>,
): Promise<void> {
  const response = await fetch(uploadUrl, {
    method: "PUT",
    headers: headers ?? { "Content-Type": contentType },
    body: new Uint8Array(bytes),
  });
  if (!response.ok) {
    throw new Error(`Failed to upload ${label} (HTTP ${response.status})`);
  }
}

async function applyEmailVisibility(
  visibility: HostedSiteCliVisibility | undefined,
  site: { readonly siteId: string; readonly publicSlug: string },
  emails: readonly string[],
): Promise<{ readonly shares?: readonly HostedSiteShare[] }> {
  if (visibility !== "email") {
    return {};
  }
  const sharing = await shareHostedSitePrivately(
    site.publicSlug,
    emails,
    site.siteId,
  );
  return { shares: sharing.shares };
}

async function prepareStaticSitePublication(options: PublishStaticSiteOptions) {
  if (
    options.baseDeploymentId &&
    (options.visibility !== undefined ||
      options.emails?.length ||
      options.slugSuffix !== undefined)
  ) {
    throw new Error(
      "Publish a cloned revision without visibility, email, or slug suffix options.",
    );
  }
  const emails = hostedSiteEmailRecipients(options.visibility, options.emails);
  const artifactKind = options.artifactKind ?? "hosted-site";
  const scan = await scanStaticSite(
    options.dir,
    artifactKind === "hosted-site" && !options.baseDeploymentId
      ? { defaultRobots: "disallow-all" }
      : {},
  );
  const preview = options.preview
    ? await readHostedPreview(
        options.preview,
        bundleFingerprint(scan.files),
        scan.root,
      )
    : undefined;

  options.onProgress?.({
    phase: "preparing",
    fileCount: scan.files.length,
  });

  const prepared = await prepareHostedSite({
    site: options.site,
    ...(options.baseDeploymentId && {
      baseDeploymentId: options.baseDeploymentId,
    }),
    title: options.title,
    ...(options.visibility === undefined
      ? {}
      : { visibility: hostedSiteAudiences[options.visibility] }),
    ...(options.slugSuffix !== undefined && { slugSuffix: options.slugSuffix }),
    artifactKind,
    spaFallback: Boolean(options.spaFallback),
    ...(preview ? { preview: preview.metadata } : {}),
    files: scan.files.map((file) => {
      return {
        path: file.path,
        size: file.size,
        sha256: file.sha256,
        contentType: file.contentType,
        immutable: file.immutable,
      };
    }),
  });

  if (
    options.baseDeploymentId &&
    prepared.baseDeploymentId !== options.baseDeploymentId
  ) {
    throw new Error(
      "The API did not confirm the source deployment. The site was not published.",
    );
  }
  if (preview && prepared.preview?.sha256 !== preview.metadata.sha256) {
    throw new Error(
      "The API did not acknowledge the supplied preview; no files were uploaded or activated",
    );
  }

  const visibility = acknowledgeHostedSiteVisibility(
    options.visibility,
    prepared.visibility,
  );

  return { scan, preview, prepared, visibility, emails };
}

export async function publishStaticSite(
  options: PublishStaticSiteOptions,
): Promise<PublishStaticSiteResult> {
  const { scan, preview, prepared, visibility, emails } =
    await prepareStaticSitePublication(options);
  const totalSize = scan.files.reduce((sum, file) => {
    return sum + file.size;
  }, 0);
  const uploadByPath = new Map(
    prepared.uploads.map((upload) => {
      return [upload.path, upload];
    }),
  );

  for (const file of scan.files) {
    const upload = uploadByPath.get(file.path);
    if (!upload) {
      throw new Error(`Missing upload URL for ${file.path}`);
    }
    options.onProgress?.({ phase: "uploading", path: file.path });
    const bytes = await readStaticSiteFile(file);
    await uploadHostedFile(
      upload.uploadUrl,
      file.contentType,
      bytes,
      file.path,
      upload.headers,
    );
  }

  if (preview && prepared.preview) {
    options.onProgress?.({ phase: "uploading", path: "artifact preview" });
    await uploadHostedFile(
      prepared.preview.uploadUrl,
      preview.metadata.contentType,
      preview.bytes,
      "artifact preview",
    );
  }

  const completed = await completeHostedSite(prepared.deploymentId).catch(
    (error: unknown) => {
      if (error instanceof ApiRequestError && error.status < 500) {
        throw error;
      }
      throw new Error(
        `Deployment ${prepared.deploymentId} could not be confirmed. Retry completion with: okou host complete ${prepared.deploymentId}`,
        { cause: error },
      );
    },
  );
  if (preview && !completed.previewImageUrl) {
    throw new Error(
      `API did not confirm the preview for deployment ${prepared.deploymentId}. Retry completion with: okou host complete ${prepared.deploymentId}`,
    );
  }

  const sharing = await applyEmailVisibility(
    options.visibility,
    prepared,
    emails,
  ).catch((cause: unknown) => {
    throw new Error(
      `The website was published at ${completed.url}, but email sharing was not completed. Update its sharing settings without publishing again.`,
      { cause },
    );
  });

  return {
    ...publicationResult(completed, scan.files.length, totalSize),
    title: prepared.title,
    ...visibility,
    ...sharing,
  };
}

function publicationResult(
  completed: HostedSiteCompleteResponse,
  fileCount: number,
  size: number,
): Omit<PublishStaticSiteResult, "title" | "visibility"> {
  return {
    siteId: completed.siteId,
    deploymentId: completed.deploymentId,
    publicSlug: completed.publicSlug,
    url: completed.url,
    ...(completed.deploymentVersion === undefined
      ? {}
      : { deploymentVersion: completed.deploymentVersion }),
    ...(completed.artifactUrl === undefined
      ? {}
      : { artifactUrl: completed.artifactUrl }),
    ...(completed.aliasUrl === undefined
      ? {}
      : { aliasUrl: completed.aliasUrl }),
    ...(completed.isActive === undefined
      ? {}
      : { isActive: completed.isActive }),
    ...(completed.activeDeploymentVersion === undefined
      ? {}
      : { activeDeploymentVersion: completed.activeDeploymentVersion }),
    fileCount,
    size,
    ...(completed.previewImageUrl
      ? { previewImageUrl: completed.previewImageUrl }
      : {}),
  };
}
