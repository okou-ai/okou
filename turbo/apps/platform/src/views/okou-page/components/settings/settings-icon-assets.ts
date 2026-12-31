import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { platformStaticAssetUrl } from "../../../../lib/static-assets.ts";

interface SettingsIconAssetDefinition {
  readonly path: string;
  readonly invertInDarkMode: boolean;
  readonly scale?: number;
}

const SETTINGS_ICON_ASSETS = {
  anthropic: {
    path: "views/zero-page/components/settings/icons/anthropic-3fcfdf761a69.svg",
    invertInDarkMode: false,
  },
  antigravity: {
    path: "views/okou-page/components/settings/icons/antigravity-517547e5a3fd.svg",
    invertInDarkMode: false,
  },
  gemini: {
    path: "views/zero-page/components/settings/icons/gemini-46bd52fb85d9.svg",
    invertInDarkMode: false,
  },
  github: {
    path: "views/zero-page/components/settings/icons/github-4a739019d805.svg",
    invertInDarkMode: true,
  },
  grok: {
    path: "views/okou-page/components/settings/icons/grok-3e365844ae7f.svg",
    invertInDarkMode: true,
  },
  imessage: {
    path: "views/zero-page/components/settings/icons/imessage-5275a5a9cb9a.svg",
    invertInDarkMode: false,
  },
  lark: {
    path: "views/zero-page/components/settings/icons/lark-f5fdfb27067a.svg",
    invertInDarkMode: false,
  },
  openai: {
    path: "views/zero-page/components/settings/icons/openai-df8a3d9c4274.svg",
    invertInDarkMode: true,
  },
  slack: {
    path: "views/zero-page/components/settings/icons/slack-198390069136.svg?v=568fa471",
    invertInDarkMode: false,
    // Compensate for the Slack artwork's transparent padding.
    scale: 2.2,
  },
  wechat: {
    path: "views/okou-page/components/settings/icons/wechat-86fe5e0aadfe.svg",
    invertInDarkMode: false,
  },
  teams: {
    path: "views/zero-page/components/settings/icons/teams-0dc3a5275d31.svg",
    invertInDarkMode: false,
  },
  telegram: {
    path: "views/zero-page/components/settings/icons/telegram-2d9ff5d01146.svg",
    invertInDarkMode: false,
  },
} as const satisfies Record<string, SettingsIconAssetDefinition>;

export type SettingsIconKey = keyof typeof SETTINGS_ICON_ASSETS;

export function settingsIcon(key: SettingsIconKey): PublicConnectorCatalogIcon {
  const asset = SETTINGS_ICON_ASSETS[key];
  return {
    url: platformStaticAssetUrl(asset.path),
    invertInDarkMode: asset.invertInDarkMode,
    ...("scale" in asset ? { scale: asset.scale } : {}),
  };
}
