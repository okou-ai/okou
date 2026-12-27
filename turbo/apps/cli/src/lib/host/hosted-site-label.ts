import {
  hostedSiteLabel,
  hostedPreviewRef,
} from "@okouai/core/hosted-site-preview";
import { okouApiWorkerPreviewJobRef } from "@okouai/core/platform-service-origin";
import { getBaseUrl } from "../api/core/client-factory";

/** Mutations take a bare slug. Never apply a preview URL to another API. */
export async function siteLabelForApi(hostname: string) {
  const ref = hostedPreviewRef(hostname);
  if (
    ref &&
    ref !== okouApiWorkerPreviewJobRef(new URL(await getBaseUrl()).hostname)
  ) {
    throw new Error(
      "The hosted site URL belongs to another preview environment.",
    );
  }
  return hostedSiteLabel(hostname);
}
