import { createHash } from "node:crypto";
import { mkdir, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, relative, resolve, sep } from "node:path";

import type {
  HostedSiteDownloadQuery,
  HostedSiteFilesResponse,
} from "@okouai/api-contracts/contracts/host";
import { parseArtifactReference } from "@okouai/api-contracts/contracts/artifact-references";
import { readHostedArtifactFiles } from "../api/domains/artifact-references";
import { privateHostedDeploymentId } from "@okouai/core/private-hosted-artifact";
import { getPlatformOrigin } from "../platform-url";
import { getBaseUrl } from "../api/core/client-factory";
import { getHostedSiteFiles } from "../api/domains/host";
import { checkDirectoryStatus } from "../utils/file-utils";

interface CloneHostedSiteProgress {
  readonly phase: "checking" | "creating" | "downloading";
  readonly fileCount?: number;
  readonly path?: string;
}

interface CloneHostedSiteResult {
  readonly siteId: string;
  readonly deploymentId: string;
  readonly publicSlug: string;
  readonly url: string;
  readonly deploymentVersion?: number;
  readonly artifactUrl?: string;
  readonly destination: string;
  readonly fileCount: number;
  readonly size: number;
}

interface CloneHostedSiteOptions {
  readonly site: string;
  readonly destination?: string;
  readonly version?: number;
  readonly onProgress?: (progress: CloneHostedSiteProgress) => void;
}

async function publicSlugFromSite(value: string): Promise<string> {
  const trimmed = value.trim();
  if (URL.canParse(trimmed)) {
    const deploymentId = privateHostedDeploymentId(trimmed, await getBaseUrl());
    if (deploymentId) {
      return `dpl-${deploymentId}`;
    }
    const url = new URL(trimmed);
    return url.hostname.split(".")[0] ?? trimmed;
  }
  if (trimmed.includes(".")) {
    return trimmed.split(".")[0] ?? trimmed;
  }
  return trimmed;
}

async function siteFilesFromSource(
  options: CloneHostedSiteOptions,
  expected: HostedSiteDownloadQuery = {},
) {
  const source = options.site.trim();
  const reference = parseArtifactReference(source, await getPlatformOrigin());
  if (!reference) {
    return getHostedSiteFiles(
      await publicSlugFromSite(source),
      options.version,
      URL.canParse(source)
        ? new URL(source).hostname
        : source.includes(".")
          ? source
          : undefined,
      expected,
    );
  }
  const site = await readHostedArtifactFiles(
    `${reference.hash}${reference.extension}`,
    expected,
  );
  if (
    options.version !== undefined &&
    site.deploymentVersion !== options.version
  ) {
    throw new Error(`Hosted deployment version not found: ${options.version}`);
  }
  return site;
}

function isInsideDirectory(parent: string, target: string): boolean {
  const relativePath = relative(parent, target);
  return (
    relativePath === "" ||
    (!relativePath.startsWith(`..${sep}`) &&
      relativePath !== ".." &&
      !isAbsolute(relativePath))
  );
}

function outputPathForHostedFile(
  destination: string,
  hostedPath: string,
): string {
  if (
    !hostedPath.startsWith("/") ||
    hostedPath.startsWith("//") ||
    hostedPath.includes("\\") ||
    hostedPath.includes("\0")
  ) {
    throw new Error(`Invalid hosted-site path: ${hostedPath}`);
  }

  const segments = hostedPath.split("/").filter((segment) => {
    return segment.length > 0;
  });
  if (
    segments.length === 0 ||
    segments.some((segment) => {
      return segment === "." || segment === "..";
    })
  ) {
    throw new Error(`Invalid hosted-site path: ${hostedPath}`);
  }

  const destinationRoot = resolve(destination);
  const outputPath = resolve(destinationRoot, ...segments);
  if (!isInsideDirectory(destinationRoot, outputPath)) {
    throw new Error(`Invalid hosted-site path: ${hostedPath}`);
  }

  return outputPath;
}

function sha256(bytes: Buffer): string {
  return createHash("sha256").update(bytes).digest("hex");
}

async function downloadHostedFile(
  file: HostedSiteFilesResponse["files"][number],
  destination: string,
  response: Response,
): Promise<void> {
  if (!response.ok) {
    throw new Error(
      `Failed to download ${file.path} (HTTP ${response.status})`,
    );
  }

  const bytes = Buffer.from(await response.arrayBuffer());
  if (bytes.byteLength !== file.size) {
    throw new Error(`Downloaded size mismatch for ${file.path}`);
  }
  if (sha256(bytes) !== file.sha256) {
    throw new Error(`Downloaded hash mismatch for ${file.path}`);
  }

  const outputPath = outputPathForHostedFile(destination, file.path);
  await mkdir(dirname(outputPath), { recursive: true });
  await writeFile(outputPath, bytes);
}

function manifestIdentity(site: HostedSiteFilesResponse): string {
  return JSON.stringify(
    [...site.files]
      .sort((left, right) => {
        return left.path.localeCompare(right.path);
      })
      .map((file) => {
        return [
          file.path,
          file.size,
          file.sha256,
          file.contentType,
          file.immutable,
        ];
      }),
  );
}

function requireEmptyDirectory(destination: string): void {
  const dirStatus = checkDirectoryStatus(destination);
  if (dirStatus.exists && !dirStatus.empty) {
    throw new Error(`Directory "${destination}" is not empty`);
  }
}

export async function downloadHostedSiteFiles(
  hostedSite: HostedSiteFilesResponse,
  destination: string,
  onProgress?: (progress: CloneHostedSiteProgress) => void,
  renew?: (
    expected: HostedSiteDownloadQuery,
  ) => Promise<HostedSiteFilesResponse>,
): Promise<void> {
  requireEmptyDirectory(destination);
  for (const file of hostedSite.files) {
    outputPathForHostedFile(destination, file.path);
  }
  onProgress?.({
    phase: "creating",
    fileCount: hostedSite.fileCount,
  });
  await mkdir(destination, { recursive: true });

  let current = hostedSite;
  let files = new Map(
    current.files.map((file) => {
      return [file.path, file];
    }),
  );
  const identity = manifestIdentity(hostedSite);
  const renewDownload = async () => {
    if (!renew)
      throw new Error("Download authorization expired; request a new download");
    const renewed = await renew({
      expectedDeploymentId: hostedSite.deploymentId,
      expectedManifestHash: hostedSite.manifestHash,
    });
    if (
      renewed.siteId !== hostedSite.siteId ||
      renewed.deploymentId !== hostedSite.deploymentId ||
      (hostedSite.manifestHash !== undefined &&
        renewed.manifestHash !== undefined &&
        renewed.manifestHash !== hostedSite.manifestHash) ||
      manifestIdentity(renewed) !== identity
    )
      throw new Error(
        "Hosted deployment or file manifest changed during download",
      );
    if (Date.parse(renewed.downloadExpiresAt) <= Date.now()) {
      throw new Error("Renewed download authorization has expired");
    }
    current = renewed;
    files = new Map(
      renewed.files.map((file) => {
        return [file.path, file];
      }),
    );
  };
  for (const original of hostedSite.files) {
    if (Date.parse(current.downloadExpiresAt) <= Date.now() + 30_000) {
      await renewDownload();
    }
    let file = files.get(original.path);
    if (!file) throw new Error("Hosted file is missing from renewed download");
    onProgress?.({ phase: "downloading", path: file.path });
    let response = await fetch(file.downloadUrl);
    if (!response.ok && Date.parse(current.downloadExpiresAt) <= Date.now()) {
      await response.body?.cancel();
      await renewDownload();
      file = files.get(original.path);
      if (!file)
        throw new Error("Hosted file is missing from renewed download");
      response = await fetch(file.downloadUrl);
    }
    await downloadHostedFile(file, destination, response);
  }
}

export async function cloneHostedSite(
  options: CloneHostedSiteOptions,
): Promise<CloneHostedSiteResult> {
  if (options.destination !== undefined) {
    requireEmptyDirectory(options.destination);
  }
  options.onProgress?.({ phase: "checking" });
  const hostedSite = await siteFilesFromSource(options);
  const destination = options.destination ?? hostedSite.publicSlug;
  await downloadHostedSiteFiles(
    hostedSite,
    destination,
    options.onProgress,
    (expected) => {
      return siteFilesFromSource(options, expected);
    },
  );

  return {
    siteId: hostedSite.siteId,
    deploymentId: hostedSite.deploymentId,
    publicSlug: hostedSite.publicSlug,
    url: hostedSite.url,
    ...(hostedSite.deploymentVersion === undefined
      ? {}
      : { deploymentVersion: hostedSite.deploymentVersion }),
    ...(hostedSite.artifactUrl === undefined
      ? {}
      : { artifactUrl: hostedSite.artifactUrl }),
    destination,
    fileCount: hostedSite.fileCount,
    size: hostedSite.size,
  };
}
