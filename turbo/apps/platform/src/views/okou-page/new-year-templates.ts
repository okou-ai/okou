import { platformStaticAssetUrl } from "../../lib/static-assets.ts";

export function newYearAsset(file: string) {
  return platformStaticAssetUrl(
    `views/okou-page/assets/new-year-studio-9c4de4b80233/${file}`,
  );
}

const cards = [
  ["C29", "Fortune cookie", "celebrate/index.html"],
  ["C30", "Group chat awards", "celebrate/index.html"],
  ["C31", "La vuelta con la maleta", "celebrate/index.html"],
  ["C26", "A Team Bouquet"],
  ["C24", "Very Good Year"],
  ["C25", "The Sequel"],
  ["C32", "Shooting star", "celebrate/index.html"],
  ["C33", "Best fishes", "celebrate/index.html"],
  ["C34", "Incoming call", "celebrate/index.html"],
  ["C23", "Special Delivery"],
  ["C27", "Midnight Club"],
  ["C28", "Wings of Luck"],
  ["C35", "Starter pack", "celebrate/index.html"],
  ["C36", "On repeat", "celebrate/index.html"],
  ["C37", "Cherry besties", "celebrate/index.html"],
  ["C01", "The Twelfth Hour"],
  ["C02", "Nine Lives"],
  ["C03", "The Good Times"],
  ["C38", "Group chat IRL", "celebrate/index.html"],
  ["C39", "Doce deseos", "celebrate/index.html"],
  ["C40", "Lucky charm", "celebrate/index.html"],
  ["C07", "People of the Year"],
  ["C13", "Packed at Midnight"],
  ["C05", "Las doce uvas"],
  ["C41", "Midnight Club · Cat DJ", "celebrate/index.html"],
  ["C42", "Player Two · Pixel Cats", "celebrate/index.html"],
  ["C43", "Side quest bingo", "celebrate/index.html"],
  ["C04", "Mirrorball"],
  ["C06", "To the Two of Us"],
  ["C12", "Nonstop to 2027"],
  ["C44", "Big mood", "celebrate/index.html"],
  ["C10", "First Cup"],
  ["C08", "Hogmanay"],
  ["C21", "Postmarked January"],
  ["C09", "Another Spin"],
  ["C15", "Midnight Kiss"],
  ["C18", "An Olive Branch"],
  ["C17", "A Clean Page"],
  ["C19", "Table for 2027"],
  ["C22", "Good Fortune"],
  ["C11", "First Light"],
  ["C14", "Player Two"],
] as const;

export const newYearCards = cards.map(([id, title, editor = "index.html"]) => {
  return {
    id,
    title,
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
