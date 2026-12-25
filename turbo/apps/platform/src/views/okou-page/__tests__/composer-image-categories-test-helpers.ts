import { screen, waitFor } from "@testing-library/react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { createTemplateGalleryHelpers } from "./chat-composer-template-gallery-test-helpers.ts";

export const technicalStyles = [
  { title: "Exploded View", slug: "exploded-view" },
  { title: "Technical Blueprint", slug: "technical-blueprint" },
  { title: "Wireframe 3D", slug: "wireframe-3d" },
  { title: "Cutaway View", slug: "cutaway-view" },
  { title: "Flow Visualization", slug: "flow-visualization" },
  { title: "Point Cloud", slug: "point-cloud" },
  { title: "Clay Render", slug: "clay-render" },
  { title: "X-Ray View", slug: "x-ray-view" },
  { title: "Parametric Design", slug: "parametric-design" },
  { title: "Low Poly", slug: "low-poly" },
  { title: "Voxel Art", slug: "voxel-art" },
  { title: "Topographic Map", slug: "topographic-map" },
] as const;

export function createImageCategoryHelpers(context: TestContext) {
  const { mockTemplateChat } = createTemplateGalleryHelpers(context);

  async function setupImagePage(image = true, path = "/") {
    const chat = mockTemplateChat();
    await setupPage({
      context,
      path,
      featureSwitches: {
        [FeatureSwitchKey.ComposerImageCategories]: image,
      },
    });
    return chat;
  }

  return { setupImagePage };
}

export async function useImage(card: HTMLElement) {
  click(card);
  const dialog = await screen.findByRole("dialog");
  click(await findAction("button", "Use this template", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
}
