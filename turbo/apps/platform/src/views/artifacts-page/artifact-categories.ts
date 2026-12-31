import { useTranslation } from "react-i18next";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";

export function useCategoryOptions() {
  const { t } = useTranslation();
  return [
    {
      value: "all",
      label: t(($) => {
        return $.artifacts.library.categories.all;
      }),
    },
    {
      value: "document",
      label: t(($) => {
        return $.artifacts.library.categories.document;
      }),
    },
    {
      value: "presentation",
      label: t(($) => {
        return $.artifacts.library.categories.presentation;
      }),
    },
    {
      value: "website",
      label: t(($) => {
        return $.artifacts.library.categories.website;
      }),
    },
    {
      value: "spreadsheet",
      label: t(($) => {
        return $.artifacts.library.categories.spreadsheet;
      }),
    },
    {
      value: "image",
      label: t(($) => {
        return $.artifacts.library.categories.image;
      }),
    },
    {
      value: "video",
      label: t(($) => {
        return $.artifacts.library.categories.video;
      }),
    },
    {
      value: "audio",
      label: t(($) => {
        return $.artifacts.library.categories.audio;
      }),
    },
    {
      value: "other",
      label: t(($) => {
        return $.artifacts.library.categories.other;
      }),
    },
  ] satisfies { value: ArtifactCatalogCategory | "all"; label: string }[];
}
