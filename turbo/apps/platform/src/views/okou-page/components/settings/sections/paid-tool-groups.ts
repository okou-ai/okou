interface PaidToolGroup {
  readonly id: "everyday" | "customers" | "marketing";
  readonly toolIds: readonly string[];
}

/** Settings files each tool under the job it does, in reading order. */
export const PAID_TOOL_GROUPS: readonly PaidToolGroup[] = [
  {
    id: "everyday",
    toolIds: [
      "image-generation",
      "web-search",
      "web-extraction",
      "places-weather",
    ],
  },
  {
    id: "customers",
    toolIds: [
      "company-contacts",
      "creators-partners",
      "product-research",
      "finance",
    ],
  },
  {
    id: "marketing",
    toolIds: ["social", "keywords-rankings", "ad-creatives", "website-traffic"],
  },
];

interface ToolPlatforms {
  /** Connector catalog slugs whose marks stand for the platforms. */
  readonly marks: readonly string[];
  readonly names: readonly string[];
}

const TOOL_PLATFORMS: Readonly<Record<string, ToolPlatforms | undefined>> = {
  social: {
    marks: ["linkedin", "x", "instagram", "tiktok", "youtube"],
    names: [
      "LinkedIn",
      "X",
      "Instagram",
      "TikTok",
      "YouTube",
      "Facebook",
      "Threads",
      "WeChat",
      "Xiaohongshu",
      "Douyin",
      "Weibo",
    ],
  },
  "keywords-rankings": { marks: ["google"], names: ["Google", "Bing"] },
  "creators-partners": { marks: ["instagram"], names: ["Instagram"] },
  "product-research": { marks: ["amazon"], names: ["Amazon", "Google Play"] },
};

/** Router family IDs are open-ended; a family without an entry shows no marks. */
export function getToolPlatforms(toolId: string): ToolPlatforms | undefined {
  return Object.hasOwn(TOOL_PLATFORMS, toolId)
    ? TOOL_PLATFORMS[toolId]
    : undefined;
}
