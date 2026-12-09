import { state } from "ccstate";

export const WEBSITE_EXAMPLE_CATEGORIES = [
  "all",
  "shop",
  "booking",
  "portfolio",
  "launch",
  "course",
  "tool",
] as const;

type WebsiteExampleCategory = (typeof WEBSITE_EXAMPLE_CATEGORIES)[number];

export const WEBSITE_EXAMPLES = [
  { id: "clay", category: "shop" },
  { id: "court", category: "booking" },
  { id: "alpine", category: "portfolio" },
  { id: "audio", category: "launch" },
  { id: "pack", category: "tool" },
  { id: "brew", category: "course" },
  { id: "hotel", category: "booking" },
  { id: "studio", category: "portfolio" },
] as const satisfies readonly {
  id: string;
  category: Exclude<WebsiteExampleCategory, "all">;
}[];

export function createWebsiteExampleFilters() {
  return { category$: state<WebsiteExampleCategory>("all"), query$: state("") };
}
