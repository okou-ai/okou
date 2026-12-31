import {
  array,
  object,
  string,
  url,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { initContract } from "./base";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const desktopUpgradeRequiredSchema = apiErrorSchema.extend({
  minimumSupportedVersion: string().regex(/^\d+\.\d+\.\d+$/u),
});

export const DESKTOP_UPDATE_LINE_OKOU = "ai-okou-desktop";

const desktopUpdateChannelSchema = zEnum(["stable"]);
const desktopUpdatePlatformSchema = zEnum(["darwin"]);
const desktopUpdateArchitectureSchema = zEnum(["arm64"]);
const desktopUpdateLineSchema = zEnum([DESKTOP_UPDATE_LINE_OKOU]);

export type DesktopUpdateChannel = zInfer<typeof desktopUpdateChannelSchema>;
export type DesktopUpdatePlatform = zInfer<typeof desktopUpdatePlatformSchema>;
export type DesktopUpdateArchitecture = zInfer<
  typeof desktopUpdateArchitectureSchema
>;
export type DesktopUpdateLine = zInfer<typeof desktopUpdateLineSchema>;

const squirrelMacReleaseSchema = object({
  version: string(),
  updateTo: object({
    name: string(),
    version: string(),
    pub_date: string(),
    url: url(),
    notes: string(),
  }),
});

const squirrelMacReleasesSchema = object({
  currentRelease: string(),
  releases: array(squirrelMacReleaseSchema),
});

export type SquirrelMacReleases = zInfer<typeof squirrelMacReleasesSchema>;

/**
 * Native appcast and release/download routes read the same upstream release-asset
 * manifest, so they share the same `503`: the manifest host was
 * unreachable, the API retried within its bound, and no manifest recent enough
 * to serve was cached. It is deliberately distinct from `404` ("this feed
 * resolves to no release") and from `500` ("the manifest is missing or
 * invalid"), which stay loud because they need a human. The frozen Squirrel
 * migration feed is independent of this mutable manifest.
 */
export const desktopUpdatesContract = c.router({
  compatibility: {
    method: "GET",
    path: "/api/desktop/compatibility",
    responses: {
      200: object({
        minimumSupportedVersion: string()
          .regex(/^\d+\.\d+\.\d+$/u)
          .nullable(),
      }),
    },
    summary:
      "Read the globally enforced Desktop version floor without signing in",
  },
  productAppcast: {
    method: "GET",
    path: "/api/desktop/updates/:product/:channel/:platform/:arch/appcast.xml",
    pathParams: object({
      product: desktopUpdateLineSchema,
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      200: c.otherResponse({
        contentType: "application/rss+xml",
        body: string(),
      }),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Get the native desktop Sparkle update feed",
  },
  releasePage: {
    method: "GET",
    path: "/api/desktop/updates/:channel/:platform/:arch/release",
    pathParams: object({
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      302: c.noBody(),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Redirect to the current desktop release page",
  },
  dmgDownload: {
    method: "GET",
    path: "/api/desktop/updates/:channel/:platform/:arch/dmg",
    pathParams: object({
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      302: c.noBody(),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Redirect to the current desktop DMG download",
  },
  productReleasePage: {
    method: "GET",
    path: "/api/desktop/updates/:product/:channel/:platform/:arch/release",
    pathParams: object({
      product: desktopUpdateLineSchema,
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      302: c.noBody(),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Redirect to an identity-specific desktop release page",
  },
  productDmgDownload: {
    method: "GET",
    path: "/api/desktop/updates/:product/:channel/:platform/:arch/dmg",
    pathParams: object({
      // The published Desktop binding still accepts both product names.
      product: zEnum(["okou", DESKTOP_UPDATE_LINE_OKOU]),
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      302: c.noBody(),
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Redirect to an identity-specific desktop DMG download",
  },
  productFeed: {
    method: "GET",
    path: "/api/desktop/updates/:product/:channel/:platform/:arch/RELEASES.json",
    pathParams: object({
      product: desktopUpdateLineSchema,
      channel: desktopUpdateChannelSchema,
      platform: desktopUpdatePlatformSchema,
      arch: desktopUpdateArchitectureSchema,
    }),
    responses: {
      200: squirrelMacReleasesSchema,
      400: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Get the fixed Electron-to-Native desktop migration feed",
  },
});
