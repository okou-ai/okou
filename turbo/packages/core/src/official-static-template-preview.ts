import {
  isOfficialTemplatePreviewUrl,
  officialTemplatePreviewContentType,
} from "./official-template-preview";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "./presentation-template-items";

/** Public, static template publications have no author-owned database row. */
export function officialStaticTemplatePreview(url: URL) {
  if (
    url.origin !== "https://static.vm0.io" ||
    !isOfficialTemplatePreviewUrl(url.href)
  ) {
    return null;
  }
  const deck = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((item) => {
    return item.embedUrl === url.href;
  });
  return {
    filename: url.pathname.split("/").at(-1) ?? url.hostname,
    contentType: officialTemplatePreviewContentType(url.href),
    artifactKind: deck ? "presentation-html" : undefined,
    previewImageUrl: deck?.previewImage,
  };
}
