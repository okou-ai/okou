import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { ROUTES, type RoutePath } from "../route-paths.ts";
import type { NavigateToOptions } from "../route.ts";

export const channelDetailKeys = ["channelProvider", "channelBot"] as const;

export function clearChannelDetail(params: URLSearchParams) {
  for (const key of channelDetailKeys) {
    params.delete(key);
  }
}

export function channelSettingsParams(
  current: URLSearchParams,
  platform?: FeishuPlatform,
  bot?: string,
) {
  const params = new URLSearchParams(current);
  clearChannelDetail(params);
  params.set("settings", "channels");
  if (platform) {
    params.set("channelProvider", platform);
    if (bot) {
      params.set("channelBot", bot);
    }
  }
  return params;
}

// The same links are used on standalone pages. Only translate navigation
// inside Channels, keeping the workspace underneath the dialog intact.
export function channelDetailLink(
  current: URLSearchParams,
  template: RoutePath,
  options: NavigateToOptions,
) {
  if (options.searchParams?.has("connect")) {
    return null;
  }
  switch (template) {
    case ROUTES.works: {
      return current.has("channelProvider")
        ? channelSettingsParams(current)
        : null;
    }
    case ROUTES.settingsFeishu:
    case ROUTES.settingsLark: {
      return channelSettingsParams(
        current,
        template === ROUTES.settingsLark ? "lark" : "feishu",
      );
    }
    case ROUTES.settingsFeishuSetup:
    case ROUTES.settingsLarkSetup:
    case ROUTES.settingsFeishuSetupBot:
    case ROUTES.settingsLarkSetupBot: {
      return channelSettingsParams(
        current,
        template === ROUTES.settingsLarkSetup ||
          template === ROUTES.settingsLarkSetupBot
          ? "lark"
          : "feishu",
        options.pathParams && "installationId" in options.pathParams
          ? options.pathParams.installationId
          : (options.searchParams?.get("appId") ?? "new"),
      );
    }
    default: {
      return null;
    }
  }
}
