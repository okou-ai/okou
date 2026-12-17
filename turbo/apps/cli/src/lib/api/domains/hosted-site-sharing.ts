import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  artifactAccessContract,
  artifactUserShareEntrySchema,
  artifactEmailInvitationSchema,
  artifactVisibilityResponseSchema,
  type ArtifactUserShareEntry,
  type ArtifactEmailInvitation,
  type ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import {
  ApiRequestError,
  getClientConfig,
  handleError,
} from "../core/client-factory";

export type HostedSiteShare = ArtifactUserShareEntry | ArtifactEmailInvitation;

export interface HostedSiteVisibilityStatus {
  readonly siteId: string;
  readonly artifactId: string;
  readonly visibility: ArtifactVisibilityValue;
}

export async function getHostedSiteVisibility(
  publicSlug: string,
): Promise<HostedSiteVisibilityStatus> {
  const client = initClient(hostContract, await getClientConfig());
  const site = await client.siteUrl({
    params: { publicSlug },
    query: {},
    fetchOptions: { cache: "no-store" },
  });
  if (site.status !== 200) {
    handleError(site, "Published website not found");
  }
  const { siteId, artifactId } = site.body;
  if (!artifactId) {
    throw new ApiRequestError(
      "Website visibility is not available",
      "NOT_FOUND",
      404,
    );
  }
  const accessClient = initClient(
    artifactAccessContract,
    await getClientConfig(),
  );
  const response = await accessClient.getVisibility({
    params: { artifactId },
    fetchOptions: { cache: "no-store" },
  });
  if (response.status !== 200) {
    handleError(response, "Website visibility is not available");
  }
  const parsed = artifactVisibilityResponseSchema.parse(response.body);
  return {
    siteId,
    artifactId: parsed.artifactId,
    visibility: parsed.visibility,
  };
}

export async function updateHostedSiteVisibility(
  current: HostedSiteVisibilityStatus,
  visibility: ArtifactVisibilityValue,
): Promise<HostedSiteVisibilityStatus> {
  const accessClient = initClient(
    artifactAccessContract,
    await getClientConfig(),
  );
  const response = await accessClient.updateVisibility({
    params: { artifactId: current.artifactId },
    body: { visibility },
  });
  if (response.status !== 200) {
    handleError(response, "Could not update website visibility");
  }
  const parsed = artifactVisibilityResponseSchema.parse(response.body);
  if (parsed.visibility !== visibility) {
    throw new Error(
      "The API did not confirm the requested website visibility. No email invitations were requested.",
    );
  }
  return {
    siteId: current.siteId,
    artifactId: parsed.artifactId,
    visibility: parsed.visibility,
  };
}

export async function shareHostedSiteByEmail(
  artifactId: string,
  email: string,
): Promise<HostedSiteShare> {
  const accessClient = initClient(
    artifactAccessContract,
    await getClientConfig(),
  );
  const response = await accessClient.addShare({
    params: { artifactId },
    body: { email },
  });
  if (response.status !== 200 && response.status !== 202) {
    handleError(response, "Could not process the website sharing invitation");
  }
  const share =
    response.status === 202
      ? artifactEmailInvitationSchema.parse(response.body.invitation)
      : artifactUserShareEntrySchema.parse(response.body.share);
  if (share.email !== email) {
    throw new Error("The API did not confirm the requested invitation email");
  }
  return share;
}
