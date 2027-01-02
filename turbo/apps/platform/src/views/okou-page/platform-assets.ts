import { AVATAR_COMPOSER_ASSET_VERSION } from "@okouai/core/agent-avatar";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";

function pageAssetUrl(path: string): string {
  return platformStaticAssetUrl(`views/zero-page/${path.replace(/^\/+/u, "")}`);
}

export function avatarSvgAssetUrl(filename: string): string {
  return pageAssetUrl(`assets/avatar-svg/${filename}`);
}

export function avatarComposerAssetUrl(path: string): string {
  return pageAssetUrl(
    `assets/avatar-svg-v2/${AVATAR_COMPOSER_ASSET_VERSION}/${path}`,
  );
}

export const thinkingBrandMotionImg = pageAssetUrl(
  "assets/okou-thinking-mark-textured-dd139799c2a2.svg",
);
export const deviceConnectedImg = pageAssetUrl(
  "assets/device-connected-plug-93b47ee52a6e.webp",
);

export const mcpHeroDemoVideo = platformStaticAssetUrl(
  "views/okou-page/assets/mcp/hero-demo-507346f61220.mp4",
);
export const mcpHeroDemoPoster = platformStaticAssetUrl(
  "views/okou-page/assets/mcp/hero-demo-poster-88d106dfbf31.png",
);
