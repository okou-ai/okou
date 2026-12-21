import { attachmentRedirect, resumeAttachment } from "./attachment-redirect";
import { command } from "ccstate";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { matchesHostedSiteDownload } from "@okouai/api-contracts/contracts/host";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { resolveArtifactDownload$ } from "../services/artifact-downloads.service";
import {
  appDownloadPaywalled$,
  artifactPaywallRequired,
} from "../services/artifact-paywall.service";

const download$ = authRoute(
  { requiredCapability: "artifact:read" },
  command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    if (await set(appDownloadPaywalled$, signal)) {
      return artifactPaywallRequired("Downloading artifacts");
    }
    const { reference } = get(pathParamsOf(artifactDownloadsContract.download));
    const result = await set(
      resolveArtifactDownload$,
      { reference, userId: auth.userId, orgId: auth.orgId },
      signal,
    );
    if (
      result?.kind === "html" &&
      !matchesHostedSiteDownload(
        result.site,
        get(queryOf(artifactDownloadsContract.download)),
      )
    ) {
      return badRequestMessage(
        "Hosted deployment or file manifest changed during download",
      );
    }
    return result
      ? { status: 200 as const, body: result }
      : notFound("Artifact unavailable");
  }),
);

const files$ = authRoute(
  { requiredCapability: "host:read" },
  command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    if (await set(appDownloadPaywalled$, signal)) {
      return artifactPaywallRequired("Downloading artifacts");
    }
    const { reference } = get(pathParamsOf(artifactDownloadsContract.files));
    const result = await set(
      resolveArtifactDownload$,
      {
        reference,
        userId: auth.userId,
        orgId: auth.orgId,
        expectedKind: "html",
      },
      signal,
    );
    if (
      result?.kind === "html" &&
      !matchesHostedSiteDownload(
        result.site,
        get(queryOf(artifactDownloadsContract.files)),
      )
    ) {
      return conflict(
        "Hosted deployment or file manifest changed during download",
      );
    }
    return result?.kind === "html"
      ? { status: 200 as const, body: result.site }
      : notFound("Artifact unavailable");
  }),
);

export const artifactDownloadRoutes: readonly RouteEntry[] = [
  {
    route: artifactDownloadsContract.attachment,
    handler: command(async ({ get, set }, signal: AbortSignal) => {
      const result = await set(download$, signal);
      if (result.status === 401) {
        const { reference } = get(
          pathParamsOf(artifactDownloadsContract.attachment),
        );
        return resumeAttachment("artifact", reference);
      }
      if (result.status !== 200) {
        return result;
      }
      return result.body.kind === "file"
        ? attachmentRedirect(result.body.url)
        : notFound("Artifact unavailable");
    }),
  },
  {
    route: artifactDownloadsContract.files,
    handler: command(async ({ set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      return await set(files$, signal);
    }),
  },
  {
    route: artifactDownloadsContract.download,
    handler: command(async ({ set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      return await set(download$, signal);
    }),
  },
];
