import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { getClientConfig, handleError } from "../core/client-factory";
import type { HostedSiteDownloadQuery } from "@okouai/api-contracts/contracts/host";

export async function readArtifactDownload(
  reference: string,
  expected: HostedSiteDownloadQuery = {},
) {
  const client = initClient(artifactDownloadsContract, await getClientConfig());
  const response = await client.download({
    params: { reference },
    query: expected,
  });
  if (response.status !== 200) handleError(response, "Artifact unavailable");
  return response.body;
}

export async function readHostedArtifactFiles(
  reference: string,
  expected: HostedSiteDownloadQuery = {},
) {
  const client = initClient(artifactDownloadsContract, await getClientConfig());
  const response = await client.files({
    params: { reference },
    query: expected,
  });
  if (response.status !== 200) handleError(response, "Hosted site unavailable");
  return response.body;
}

export async function resolveOwnedArtifactReference(
  reference: string,
): Promise<string> {
  const client = initClient(
    artifactReferencesContract,
    await getClientConfig(),
  );
  const response = await client.resolve({
    params: { reference },
    query: { kind: "file" },
  });
  if (response.status !== 200)
    handleError(response, "Artifact is not available to its owner");
  return response.body.target.id;
}
