import { platformStaticAssetUrl } from "../../lib/static-assets.ts";

export function newYearAsset(file: string) {
  return platformStaticAssetUrl(
    `views/okou-page/assets/new-year-studio-9c4de4b80233/${file}`,
  );
}

const cards = [
  ["C29", "celebrate/index.html"],
  ["C30", "celebrate/index.html"],
  ["C31", "celebrate/index.html"],
  ["C26"],
  ["C24"],
  ["C25"],
  ["C32", "celebrate/index.html"],
  ["C33", "celebrate/index.html"],
  ["C34", "celebrate/index.html"],
  ["C23"],
  ["C27"],
  ["C28"],
  ["C35", "celebrate/index.html"],
  ["C36", "celebrate/index.html"],
  ["C37", "celebrate/index.html"],
  ["C01"],
  ["C02"],
  ["C03"],
  ["C38", "celebrate/index.html"],
  ["C39", "celebrate/index.html"],
  ["C40", "celebrate/index.html"],
  ["C07"],
  ["C13"],
  ["C05"],
  ["C41", "celebrate/index.html"],
  ["C42", "celebrate/index.html"],
  ["C43", "celebrate/index.html"],
  ["C04"],
  ["C06"],
  ["C12"],
  ["C44", "celebrate/index.html"],
  ["C10"],
  ["C08"],
  ["C21"],
  ["C09"],
  ["C15"],
  ["C18"],
  ["C17"],
  ["C19"],
  ["C22"],
  ["C11"],
  ["C14"],
] as const;

export const newYearCards = cards.map(([id, editor = "index.html"]) => {
  return {
    id,
    cover: newYearAsset(`${id}.webp`),
    height: 675,
    editor: newYearAsset(`${editor}#${id}`),
  };
});

const sites = ["fortune", "pinball", "maison"] as const;

export const newYearSites = sites.map((id) => {
  return {
    id,
    slug: `new-year-${id}`,
    previewUrl: newYearAsset(`${id}/index.html`),
    previewImageUrl: newYearAsset(`${id}.webp`),
    previewVideoUrl: newYearAsset(`${id}.mp4`),
    ...(id === "fortune" || id === "maison"
      ? { iframeAllow: "clipboard-write 'src'" }
      : {}),
    item: undefined,
  };
});

export const newYearWebsiteOrder = [
  "fortune",
  "fireworks",
  "train",
  "pinball",
  "maison",
  "together",
] as const;
