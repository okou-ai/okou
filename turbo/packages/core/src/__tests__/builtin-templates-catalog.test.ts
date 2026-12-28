import { BRAND_GUIDES, findBrandGuide } from "../brand-guide-templates";
import {
  LEGACY_SOCIAL_DESIGNS,
  SOCIAL_DESIGNS,
  SOCIAL_FORMATS,
  findSocialImage,
  socialImageSelection,
} from "../social-image-templates";
import { builtinTemplatesResponseSchema } from "@okouai/api-contracts/contracts/builtin-templates";
import { describe, expect, it } from "vitest";
import { buildBuiltinTemplatesResponse } from "../builtin-templates-catalog";
import { DOCUMENT_TEMPLATE_ITEMS } from "../document-template-items";
import {
  ILLUSTRATION_TEMPLATE_ITEMS,
  POSTER_TEMPLATE_ITEMS,
  PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
  TECHNICAL_IMAGE_TEMPLATE_ITEMS,
} from "../illustration-template-items";
import { officialStaticTemplatePreview } from "../official-static-template-preview";
import { isOfficialTemplatePreviewUrl } from "../official-template-preview";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "../presentation-template-items";
import { WEBSITE_TEMPLATE_ITEMS } from "../website-template-items";
import { WORKFLOW_TEMPLATE_ITEMS } from "../workflow-template-items";

describe("builtin templates catalog", () => {
  it("projects the curated template catalogs into the API schema without server-only fields", () => {
    const payload = buildBuiltinTemplatesResponse();
    const parsed = builtinTemplatesResponseSchema.parse(payload);

    expect(parsed.presentations).toHaveLength(
      PRESENTATION_TEMPLATE_PICKER_ITEMS.length,
    );
    expect(
      parsed.presentations.find((item) => {
        return item.templateId === "template:html-ppt-chalkboard";
      })?.supportedFormats,
    ).toEqual(["html"]);
    expect(
      parsed.presentations.find((item) => {
        return item.templateId === "template:html-ppt-schoolhouse";
      })?.supportedFormats,
    ).toEqual(["html", "pptx"]);
    expect(parsed.documents).toHaveLength(DOCUMENT_TEMPLATE_ITEMS.length);
    expect(parsed.illustrations).toHaveLength(
      ILLUSTRATION_TEMPLATE_ITEMS.length,
    );
    expect(parsed.posters).toHaveLength(POSTER_TEMPLATE_ITEMS.length);
    expect(parsed.posters.at(-1)).toMatchObject({
      illustrationStyleId: "image-style:screen-print",
      width: 1122,
      height: 1402,
    });
    expect(parsed.technicalImages).toMatchObject(
      [
        "image-style:exploded-view",
        "image-style:technical-blueprint",
        "image-style:wireframe-3d",
        "image-style:cutaway-view",
        "image-style:flow-visualization",
        "image-style:point-cloud",
        "image-style:clay-render",
        "image-style:x-ray-view",
        "image-style:parametric-design",
        "image-style:low-poly",
        "image-style:voxel-art",
        "image-style:topographic-map",
      ].map((illustrationStyleId) => {
        return { illustrationStyleId, width: 1448, height: 1086 };
      }),
    );
    const voxelArt = parsed.technicalImages.find((item) => {
      return item.slug === "voxel-art";
    });
    expect(voxelArt?.previewImage).toContain("voxel-art-lunar.png");
    expect(voxelArt?.previewImage).not.toContain("ref-island.png");
    expect(voxelArt?.cardPreviewImage).toContain(
      "template-card-illustration-voxel-art-512.jpg",
    );
    expect(parsed.productMaterialImages).toMatchObject(
      [
        "image-style:precision-minimalism",
        "image-style:functional-design",
        "image-style:glassmorphism",
        "image-style:cyber-minimalism",
        "image-style:liquid-metal",
        "image-style:anodized-aluminium",
        "image-style:brushed-metal",
        "image-style:glazed-ceramic",
        "image-style:translucent-resin",
        "image-style:fluted-glass",
        "image-style:soft-textile",
        "image-style:carbon-fiber",
        "image-style:natural-wood",
        "image-style:grained-leather",
        "image-style:frosted-glass",
        "image-style:silk-satin",
        "image-style:pearlescent-finish",
        "image-style:embossed-paper",
      ].map((illustrationStyleId) => {
        return { illustrationStyleId, width: 1122, height: 1402 };
      }),
    );
    expect(parsed.websites).toHaveLength(WEBSITE_TEMPLATE_ITEMS.length);
    expect(parsed.workflows).toHaveLength(WORKFLOW_TEMPLATE_ITEMS.length);
    expect(payload.documents[0]).not.toHaveProperty("source");
    expect(payload.workflows[0]).not.toHaveProperty("promptGuidance");
  });

  it("delivers optional video previews alongside the website posters", () => {
    const { websites } = builtinTemplatesResponseSchema.parse(
      buildBuiltinTemplatesResponse(),
    );
    const clips = websites.filter((item) => {
      return item.previewVideoUrl !== undefined;
    });
    expect(clips.length).toBeGreaterThan(0);
    for (const item of clips) {
      expect(item.previewVideoUrl).toMatch(
        /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/website\/motion\/[a-z-]+-[a-f0-9]{12}\.mp4$/u,
      );
      expect(item.previewImageUrl).toBeTruthy();
    }
    expect(
      websites.some((item) => {
        return !item.previewVideoUrl;
      }),
    ).toBe(true);
  });

  it("preserves the original presentation cover for previously sent Ambient links", () => {
    const url = new URL(
      "https://static.vm0.io/vm0/artifact-templates/presentation/d50ccbf7-4245-5213-81a2-9bdd708ba85d/ambient-tide.html",
    );
    expect(officialStaticTemplatePreview(url)).toMatchObject({
      artifactKind: "presentation-html",
      previewImageUrl:
        "https://static.vm0.io/vm0/artifact-templates/presentation/cd3eacb0-807b-5d98-a1b4-2f249117cd4f/ambient-tide.png",
    });
    expect(
      officialStaticTemplatePreview(new URL("other.html", url)),
    ).toBeNull();
  });

  it("keeps official preview allowlist synchronized with presentation and illustration catalogs", () => {
    for (const item of PRESENTATION_TEMPLATE_PICKER_ITEMS) {
      expect(isOfficialTemplatePreviewUrl(item.embedUrl), item.slug).toBe(true);
      expect(officialStaticTemplatePreview(new URL(item.embedUrl))).toEqual({
        filename: `${item.slug}.html`,
        contentType: undefined,
        artifactKind: "presentation-html",
        previewImageUrl: item.previewImage,
      });
    }
    for (const item of [
      ...ILLUSTRATION_TEMPLATE_ITEMS,
      ...POSTER_TEMPLATE_ITEMS,
      ...TECHNICAL_IMAGE_TEMPLATE_ITEMS,
      ...PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
    ]) {
      for (const url of item.previewImages) {
        expect(isOfficialTemplatePreviewUrl(url), item.slug).toBe(true);
      }
    }
  });
});

it("resolves each social design to one official cover without a placement", () => {
  for (const design of SOCIAL_DESIGNS) {
    const cover = socialImageSelection(design);
    expect(cover.id).toBe(`social-image:${design.slug}`);
    expect(findSocialImage(cover.id)).toStrictEqual(cover);
    expect(isOfficialTemplatePreviewUrl(cover.url)).toBe(true);
  }
});

it("preserves official references and unique IDs for legacy social placements", () => {
  expect(LEGACY_SOCIAL_DESIGNS).toHaveLength(16);
  expect(
    new Set(
      SOCIAL_FORMATS.map((format) => {
        return format.platform;
      }),
    ).size,
  ).toBe(8);
  const ids = new Set<string>();
  for (const design of LEGACY_SOCIAL_DESIGNS) {
    for (const format of SOCIAL_FORMATS) {
      const selection = socialImageSelection(design, format);
      expect(findSocialImage(selection.id)).toStrictEqual(selection);
      expect(isOfficialTemplatePreviewUrl(selection.url)).toBe(true);
      ids.add(selection.id);
    }
  }
  expect(ids.size).toBe(16 * 37);
});

it("resolves unique brand guides and their six official page references", () => {
  const urls = new Set<string>();
  expect(BRAND_GUIDES).toHaveLength(28);
  for (const guide of BRAND_GUIDES) {
    expect(findBrandGuide(guide.id)).toStrictEqual(guide);
    expect(guide.pages).toHaveLength(6);
    for (const url of [guide.cover, ...guide.pages]) {
      expect(isOfficialTemplatePreviewUrl(url)).toBe(true);
      urls.add(url);
    }
  }
  expect(urls.size).toBe(28 * 7);
  expect(findBrandGuide("brand-guide:folio/other")).toBeUndefined();
});
