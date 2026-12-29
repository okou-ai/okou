import { describe, expect, it } from "vitest";
import {
  ILLUSTRATION_TEMPLATE_ITEMS,
  POSTER_TEMPLATE_ITEMS,
  PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
  TECHNICAL_IMAGE_TEMPLATE_ITEMS,
} from "../illustration-template-items";
import { resolvePrivateRegistryResourceArchive } from "../private-registry-resource-archives";
import { findImageStyle, listImageStyles } from "../resource-registry";

const items = [
  ...ILLUSTRATION_TEMPLATE_ITEMS,
  ...POSTER_TEMPLATE_ITEMS,
  ...TECHNICAL_IMAGE_TEMPLATE_ITEMS,
  ...PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
];

describe("illustration template items", () => {
  it("resolve every image style against the resource registry", () => {
    for (const item of items) {
      const style = findImageStyle(item.illustrationStyleId);

      expect(style, item.illustrationStyleId).toBeDefined();
    }
  });

  it("resolves the private package for each categorized image style", () => {
    for (const item of [
      ...POSTER_TEMPLATE_ITEMS,
      ...TECHNICAL_IMAGE_TEMPLATE_ITEMS,
      ...PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
    ]) {
      const style = findImageStyle(item.illustrationStyleId)!;
      const digest = style.source.archive!.sha256;
      expect(style.source.path).toBe(`illustration-template/${item.slug}`);
      expect(
        resolvePrivateRegistryResourceArchive(style.id, digest, digest)
          ?.versionId,
      ).toMatch(/^[a-f0-9]{64}$/u);
    }
  });

  it("registers the image style archives", () => {
    const imageStyles = listImageStyles();

    expect(imageStyles).toHaveLength(78);
    for (const imageStyle of imageStyles) {
      expect(imageStyle.source.archive, imageStyle.id).toBeDefined();
    }
  });

  it("defines preview image arrays", () => {
    for (const item of items) {
      expect(item.previewImage).toMatch(
        /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/illustration\/assets\/.+\.(?:jpg|png)$/u,
      );
      expect(item.cardPreviewImage).toMatch(
        /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/illustration\/card-previews\/.+\.jpg$/u,
      );
      expect(item.cardPreviewImage).not.toContain("/cdn-cgi/image/");
    }
  });

  it("provides reference images and intrinsic dimensions for each template", () => {
    for (const item of items) {
      expect(item.width).toBeGreaterThan(0);
      expect(item.height).toBeGreaterThan(0);
      for (const url of item.previewImages) {
        expect(url, item.slug).toMatch(
          /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/illustration\/assets\/.+\.(?:jpg|png)$/u,
        );
      }
    }
  });

  it("aligns previewImage with the curated cover artwork for styles whose cover matches their primary reference", () => {
    const bySlug = new Map(
      ILLUSTRATION_TEMPLATE_ITEMS.map((item) => {
        return [item.slug, item];
      }),
    );
    expect(bySlug.get("cozy-parlor")?.previewImage).toContain(
      "ref-frog-letters.jpg",
    );
    expect(bySlug.get("shadow-pop")?.previewImage).toContain(
      "ref-berry-record-l1.png",
    );
    expect(bySlug.get("jade-blockprint")?.previewImage).toContain(
      "ref-cobalt-ship-l2.png",
    );
  });
});
