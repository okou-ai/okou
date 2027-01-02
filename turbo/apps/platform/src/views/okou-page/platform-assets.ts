import { AVATAR_COMPOSER_ASSET_VERSION } from "@okouai/core/agent-avatar";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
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

export const emptyArtifactImg = pageAssetUrl(
  "assets/empty-artifact-scene-55d26a9e0f32.webp",
);
export const emptyChatImg = pageAssetUrl(
  "assets/empty-chat-scene-6b28dd5d6a92.webp",
);
export const emptyMailImg = pageAssetUrl(
  "assets/empty-mail-scene-50b72de72f9a.webp",
);
export const emptyAutomationsImg = pageAssetUrl(
  "assets/empty-automations-scene-97f91ef9b25a.webp",
);
export const emptyWorkflowImg = pageAssetUrl(
  "assets/empty-workflow-scene-c6297274f5f1.webp",
);
export const emptyUsageImg = pageAssetUrl(
  "assets/empty-usage-scene-f1dfa3406da6.webp",
);
export const emptySearchImg = pageAssetUrl(
  "assets/empty-search-scene-8550feac8ee3.webp",
);
export const thinkingBrandMotionImg = pageAssetUrl(
  "assets/okou-thinking-mark-textured-dd139799c2a2.svg",
);
export const computerUseInstallIllustrationImg = pageAssetUrl(
  "assets/computer-use-install-sign-in-fc9dc6a4897f.webp",
);
export const deviceConnectedImg = pageAssetUrl(
  "assets/device-connected-plug-93b47ee52a6e.webp",
);
export const deviceOfflineImg = pageAssetUrl(
  "assets/device-offline-scene-9350aa22da01.webp",
);
export const browserNotLiveImg = pageAssetUrl(
  "assets/browser-not-live-scene-4cddb65939a5.webp",
);
export const browserBlankImg = pageAssetUrl(
  "assets/browser-blank-scene-59bc9bde820b.webp",
);
export const browserDisconnectedImg = pageAssetUrl(
  "assets/browser-disconnected-scene-5b4b61c64aa0.webp",
);
export const agentConnectEverythingImg = pageAssetUrl(
  "assets/agent-connect-everything-scene-81b450a04e4f.webp",
);
export const agentSessionUnavailableImg = pageAssetUrl(
  "assets/agent-session-unavailable-scene-d5bc4b791688.webp",
);
export const noConnectorImg = pageAssetUrl(
  "assets/empty-connector-scene-84a9bc8692bb.webp",
);
export const planProImg = r2ImageTransformUrl(
  pageAssetUrl("components/org-manage/assets/plan-pro-88d6099c4bdc.webp"),
  { width: 168, height: 168 },
);
export const planTeamImg = r2ImageTransformUrl(
  pageAssetUrl("components/org-manage/assets/plan-team-a3bf7044f0ff.webp"),
  { width: 168, height: 168 },
);
export const planEnterpriseImg = r2ImageTransformUrl(
  pageAssetUrl(
    "components/org-manage/assets/plan-enterprise-96b0aa2fa60d.webp",
  ),
  { width: 168, height: 168 },
);

export const mcpHeroDemoVideo = platformStaticAssetUrl(
  "views/okou-page/assets/mcp/hero-demo-507346f61220.mp4",
);
export const mcpHeroDemoPoster = platformStaticAssetUrl(
  "views/okou-page/assets/mcp/hero-demo-poster-88d106dfbf31.png",
);
