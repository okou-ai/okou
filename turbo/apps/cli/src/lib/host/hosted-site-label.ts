import {
  hostedSiteLabel,
  hostedPreviewRef,
} from "@okouai/core/hosted-site-preview";
import { okouApiPreviewJobRef } from "@okouai/core/platform-service-origin";
import { getBaseUrl } from "../api/core/client-factory";

/** Mutations take a bare slug. Never apply a preview URL to another API. */
export async function siteLabelForApi(hostname: string) {
  const ref = hostedPreviewRef(hostname);
  if (ref) {
    const api = new URL(await getBaseUrl());
    if (api.protocol !== "https:" || ref !== okouApiPreviewJobRef(api.host)) {
      throw new Error(
        "The hosted site URL belongs to another preview environment.",
      );
    }
  }
  return hostedSiteLabel(hostname);
}
