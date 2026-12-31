import { describe, expect, it } from "vitest";
import {
  WEBSITE_TEMPLATE_ITEMS,
  findWebsiteTemplateItem,
} from "../website-template-items";
import { resolvePrivateRegistryResourceArchive } from "../private-registry-resource-archives";
import {
  findWebsiteTemplatePackage,
  findWebsiteTemplateResource,
  listTemplates,
} from "../resource-registry";

const EXPECTED_WEBSITE_TEMPLATE_IDS = [
  "website-template:beauty-pleat",
  "website-template:consumer-penumbra",
  "website-template:creator-overprint",
  "website-template:health-cadence",
  "website-template:hotel-nocturne",
  "website-template:realestate-loomlight",
  "website-template:realestate-sunprint",
  "website-template:restaurant-tideglass",
  "website-template:saas-beamline",
  "website-template:saas-sounding",
  "website-template:beauty-mistgallery",
  "website-template:consumer-limelight",
  "website-template:creative-driftwall",
  "website-template:creative-tearline",
  "website-template:creator-posterfield",
  "website-template:culture-stillwater",
  "website-template:culture-understory",
  "website-template:events-bigtop",
  "website-template:events-frieze",
  "website-template:health-nimbus",
  "website-template:professional-casefile",
  "website-template:professional-tessera",
  "website-template:restaurant-stacker",
  "website-template:events-cobalt",
  "website-template:culture-stickerbomb",
  "website-template:hotel-daylight",
  "website-template:hotel-cumulus",
  "website-template:restaurant-roundel",
  "website-template:beauty-riot",
  "website-template:health-monochrome",
  "website-template:professional-halftone",
  "website-template:realestate-axon",
  "website-template:creative-orbit",
  "website-template:creator-signature",
  "website-template:consumer-ember",
  "website-template:saas-glassline",
  "website-template:black-slabs",
  "website-template:blueprint-grid",
  "website-template:coastal-hotel",
  "website-template:dot-matrix",
  "website-template:frame-stack",
  "website-template:frosted-scatter",
  "website-template:gallery-wall",
  "website-template:glass-bloom",
  "website-template:serif-stack",
  "website-template:sticker-pop",
  "website-template:warm-cards",
] as const;

const EXPECTED_OPEN_DESIGN_WEBSITE_TEMPLATE_IDS = [
  "template:web-prototype-taste-editorial",
  "template:blog-post",
  "template:critique",
  "template:dating-web",
  "template:digital-eguide",
  "template:email-marketing",
  "template:gamified-app",
  "template:kami-landing",
  "template:live-artifact",
  "template:open-design-landing",
  "template:pricing-page",
  "template:saas-landing",
  "template:tweaks",
  "template:waitlist-page",
  "template:web-prototype",
  "template:web-prototype-taste-brutalist",
  "template:web-prototype-taste-soft",
  "template:wireframe-sketch",
] as const;

const EXPECTED_WEBSITE_TEMPLATE_SHA256: Record<string, string> = {
  "black-slabs":
    "a2ba4a18fe6be58a05a99fcf755f696629c7cbfe295ec9e4f7685bef1eebff79",
  "blueprint-grid":
    "b0312334dd8ad42f2e8b219cc0522bd11b0de1d246d133b34d9b832352286468",
  "coastal-hotel":
    "4df5f2099cee35c286af6af9e3413f496a6b45b9423d7308336ad8372468efa3",
  "dot-matrix":
    "5d9f69b7f9625681b5b6183623cbece78c4f40dc6fe585ca799212d05e589623",
  "frame-stack":
    "b00cbbe2a39486545d695986b6d2be2def28916d4d21fc80591c64d326ddaa5a",
  "frosted-scatter":
    "d64ee407ac534d0486b4c7199435d6ceb4d7ed6b5505b53d46c73278b1d38b04",
  "gallery-wall":
    "41941dd3c92814efc30a36ec8c4929aecda48335619c8684c2e0d3c3d0cbd1fa",
  "glass-bloom":
    "455acd8f36c55a30b3a58654f3f2d5d20b58fcef379b99a28c52aac54246eaf6",
  "serif-stack":
    "f6eb7b64155f25e9361fbe4f6ea3eb5e7ed626445472e38d15af52b99204036a",
  "sticker-pop":
    "3f7fb7f11dcf6524eec1aa2f94fb3df145ae78fc21b7797c23fdfd2ec5ec481a",
  "warm-cards":
    "52f5f9670b3d0fba697635d35784bc021a2150f1c84cc73af87c6fd049ed8234",
  "culture-stickerbomb":
    "b999e5fa171b223da5145f314fbab744b81daa3498273ef79918176494565ef5",
  "hotel-daylight":
    "015663b86b58e71278ad9b49ecdf4973bf7c598e8c82dacc3b344d148d6df4dc",
  "hotel-cumulus":
    "17f38e2b8e1212e8496c90423a89c5f973153304256ce49abb84806bfc105570",
  "restaurant-roundel":
    "1baeb0c790906b3c37d6d057f403dc4ba787985d5a4beb6943e49ebd5b28ed82",
  "beauty-riot":
    "e46d9d804a46af49828aac59a8d6e18a8388d8f4baaab24bf1bf9a14e52e4372",
  "health-monochrome":
    "c327c317d2b67f4128e1632a44de4ae7d51e4e15d07441f119c41e4639a3b431",
  "professional-halftone":
    "2e71f26fdafa67fd5632fc7295360848c2842beba4690d013b34833ff5852d96",
  "realestate-axon":
    "f1a1942494dc3849f8cdcfd43d0afb7be0b690f72754d043024bfd558d0ca454",
  "creative-orbit":
    "10ba59f85c2770be2a0487ee856172503e2ef55df318f53722bcbe51e72be0a3",
  "creator-signature":
    "59a3d911f39f58bd710c303c6202ad5d4124818691ecda08fd78d4eff897c16c",
  "consumer-ember":
    "75a223b617caabb602e35b3c933a0d8162b22d8aca0bb9abfe7ed93edad719bd",
  "events-cobalt":
    "071c9b9142b93e3d701d77d22431fa02d269df6a51f5ddf1780fc404998e3293",
  "saas-glassline":
    "e67b58084e421d369654303391bc2e6a59a51a67223fd6516f84ff8737391cec",
  "beauty-pleat":
    "ff6c1a57bcb91ef736c598a12ffe79c0af876f9cb8f0ae240efe04e55fadd17b",
  "consumer-penumbra":
    "a3799e0b47e940cda8bb48245dea094947b1d5b5d1bd60f1984a487467597867",
  "creator-overprint":
    "f91f22c184eca0ce68421c7eff18455caf093d83cbe887ce03d8d17f3311d5a6",
  "health-cadence":
    "0504cae4b96088c2a7ca15e94ad140fea5ccad21f9d53426a543f7029047a8b5",
  "hotel-nocturne":
    "492944c544f96d3837ff4bd1e13d0b7a4c2fbf7a3dce1a1ac1ea43a2441c5d0d",
  "realestate-loomlight":
    "198343b3b95f5f364363270b2c32f007b2f7a1ed73f33f745612a743b98d75c4",
  "realestate-sunprint":
    "16c2472fd9886edc2ca4d10e7451e67984164799174387fce9cb371dc32e90f6",
  "restaurant-tideglass":
    "900a717df80d52e9513f150be3e01ea84df88fc34c76d41cb019bcefd44a9ebc",
  "saas-beamline":
    "fa74ae4068f63f5a2073cde608fdab37883ed273399f9e911211363e2bab11f8",
  "saas-sounding":
    "7809db4525f9c29e723ad733188e6531224cb8654201c0b9bae5080262e7d213",
  "beauty-mistgallery":
    "7e7ba35324b81ebbb58996fad659016fba91964b7aac04366f4a474b24e090af",
  "consumer-limelight":
    "01043af581ec66c49b4b86ce2e43b70305199afc41012a8a4938eaab60cbe0ed",
  "creative-driftwall":
    "42ef59e80136ed4a3c14810cf7c5c66ea4d8c1c2dcd9e5dbab420c213fa4b79c",
  "creative-tearline":
    "6cdb3d405bfd52afd3f44a3edd247fb7edbc083542d37ea38f98f4f90fa4a4b8",
  "creator-posterfield":
    "02ce6085e7114c6d7b0b61136ebbb07cb5cf97d34ba065b02f0934c16bce42e6",
  "culture-stillwater":
    "c3960eb11569872ee3f6d00ad76e25c2a3b226be7ca92be68da0fd66baa9c4de",
  "culture-understory":
    "26bfabd064205fe5f60383d5023bda6e86d42db49e08ffdeacfb7c3e4a78c0fa",
  "events-bigtop":
    "b2ae40e4451e409b9cedb0bd4212367856c63506d0010be1ccb6c140b0583fd0",
  "events-frieze":
    "e1a3df3092d67ce85bfb839af10cfc4cce1cb6ab82f9ee0fe10d599470ed8cae",
  "health-nimbus":
    "b86b4f23c77bbee62a1c75eb754905136dd84a9cc4b892927ff75e3aeb256c11",
  "professional-casefile":
    "2e1c2efde0b63a6e6d1f49f4f611d07d37e4759a5c2b4a74a08e400fee7b03cc",
  "professional-tessera":
    "cc755599d789559ee67fd0dd2978342c278f10cfd627e697bfd0d86c1e7782b7",
  "restaurant-stacker":
    "80738e1e88723cb8b3c319e37d77a0c60d790acf2ed18b26504a49262de93f65",
};

const EXPECTED_WEBSITE_TEMPLATE_V2_SHA256: Record<string, string> = {
  "black-slabs":
    "de6f78c5a524cf3959ca56af7a93ec5bca113555bbd1a5983eebf1bc353971d4",
  "blueprint-grid":
    "dec02c4fe156566272a92b7386cb032cec7e3a1250dd42429ca3e7f42374dc28",
  "coastal-hotel":
    "09d239d7a0e1c27334f2c3c8da9e408174cece6bcc8a34342438598db739aa4e",
  "dot-matrix":
    "0beb9b1bcb12ace6d3541df269a629af8e3b41c8f9d7e3c3fcfe069655cd9074",
  "frame-stack":
    "7c4c13eaa22b4185607c6ac6a726dd931fe896b279b38a6267c0105f81214f8b",
  "frosted-scatter":
    "c67a7baf924ae4b57241e61527dd875d084e38040653a9bbcc659c13d2382cf9",
  "gallery-wall":
    "f6e41fb711b8c9317a425b463a9812e99f2aecb630d1acbfb77ef0965c2ba55f",
  "glass-bloom":
    "713fbac57cf37a0ddd6d7e7d79a0b9f29f8fff7a0aa55bc741bc5dcd0e498d25",
  "serif-stack":
    "6d5d65fb21d6c5ec5627fe32fbfc55e80841a2343f2d91bf3ee3a0f62547766a",
  "sticker-pop":
    "61954f4652e2cc86cd1016a537078ea050fe95735a7477e6bd56c91a0c0aec3b",
  "warm-cards":
    "213197ef200b16738b51b5d6c4a90b6e6c12c86c63207ef6afc31456cdd0d2e1",
};

describe("website template items", () => {
  it("exposes the built-in website template catalog in picker order", () => {
    expect(
      WEBSITE_TEMPLATE_ITEMS.map((item) => {
        return item.id;
      }),
    ).toEqual(EXPECTED_WEBSITE_TEMPLATE_IDS);

    const item = WEBSITE_TEMPLATE_ITEMS[0]!;
    expect(item).toMatchObject({
      id: "website-template:beauty-pleat",
      slug: "beauty-pleat",
      title: "Pleat",
      templateId: "template:beauty-pleat",
      previewUrl:
        "https://static.vm0.io/vm0/artifact-templates/website/beauty-pleat-3071e71ff5/index.html",
      previewVideoUrl:
        "https://static.vm0.io/vm0/artifact-templates/website/motion/beauty-pleat-8600640532ae.mp4",
      previewImageUrl:
        "https://static.vm0.io/vm0/artifact-templates/website/beauty-pleat-3071e71ff5/beauty-pleat-preview-960x540.webp",
    });
  });

  it("uses static-hosted preview assets", () => {
    for (const item of WEBSITE_TEMPLATE_ITEMS) {
      expect(item.previewUrl).toMatch(
        /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/website\/.+\.html$/u,
      );
      expect(item.previewImageUrl).toMatch(
        /^https:\/\/static\.vm0\.io\/vm0\/artifact-templates\/website\/.+-preview-960x540\.webp$/u,
      );
      expect(item.previewUrl).not.toContain("drive.google.com");
      expect(item.previewUrl).not.toContain("docs.google.com");
      expect(item.previewUrl).not.toContain("raw.githubusercontent.com");
      expect(item.previewImageUrl).not.toContain("drive.google.com");
      expect(item.previewImageUrl).not.toContain("docs.google.com");
      expect(item.previewImageUrl).not.toContain("raw.githubusercontent.com");
    }
  });

  it("resolves picker, slug, and template identifiers", () => {
    const item = WEBSITE_TEMPLATE_ITEMS[0]!;

    expect(findWebsiteTemplateItem(item.id)).toBe(item);
    expect(findWebsiteTemplateItem(item.slug)).toBe(item);
    expect(findWebsiteTemplateItem(item.templateId)).toBe(item);
    expect(findWebsiteTemplateItem("template:web-prototype")).toBeUndefined();
  });

  it("exposes restored Open Design templates alongside built-in website templates", () => {
    expect(
      listTemplates("website").map((template) => {
        return template.id;
      }),
    ).toEqual([
      ...EXPECTED_OPEN_DESIGN_WEBSITE_TEMPLATE_IDS,
      ...WEBSITE_TEMPLATE_ITEMS.map((item) => {
        return item.templateId;
      }),
    ]);
  });

  it("restores website targets without dropping mixed-use targets", () => {
    const websiteTemplates = new Map(
      listTemplates("website").map((template) => {
        return [template.id, template] as const;
      }),
    );

    expect(websiteTemplates.get("template:critique")).toMatchObject({
      targets: [
        "website",
        "dashboard-design",
        "report",
        "docs-design",
        "poster",
        "mobile-app-design",
      ],
    });
    expect(websiteTemplates.get("template:digital-eguide")).toMatchObject({
      targets: ["website", "docs-design"],
    });
    expect(websiteTemplates.get("template:gamified-app")).toMatchObject({
      targets: ["website", "mobile-app-design"],
    });
    expect(websiteTemplates.get("template:live-artifact")).toMatchObject({
      targets: ["dashboard-design", "report", "website"],
    });
    expect(websiteTemplates.get("template:tweaks")).toMatchObject({
      targets: [
        "website",
        "dashboard-design",
        "report",
        "docs-design",
        "poster",
        "mobile-app-design",
      ],
    });
    expect(websiteTemplates.get("template:wireframe-sketch")).toMatchObject({
      targets: ["website", "mobile-app-design", "dashboard-design"],
    });
  });

  it("resolves built-in website templates as private R2 pull resources", () => {
    for (const item of WEBSITE_TEMPLATE_ITEMS) {
      const pkg = findWebsiteTemplatePackage(item.templateId);
      expect(pkg).toMatchObject({
        templateId: item.templateId,
        resourceId: item.templateId,
        slug: item.slug,
        name: item.title,
        description: item.description,
        source: {
          path: item.slug,
          archive: {
            type: "tar.gz",
            sha256: EXPECTED_WEBSITE_TEMPLATE_SHA256[item.slug],
          },
        },
      });
      expect(findWebsiteTemplateResource(item.templateId)).toEqual(
        expect.objectContaining({
          id: item.templateId,
          kind: "template",
          targets: ["website"],
          source: expect.objectContaining({
            path: item.slug,
            archive: expect.objectContaining({ type: "tar.gz" }),
          }),
        }),
      );
    }
  });

  it("keeps all v2 packages additive to the picker catalog", () => {
    const refreshedItems = WEBSITE_TEMPLATE_ITEMS.filter((item) => {
      return Object.hasOwn(EXPECTED_WEBSITE_TEMPLATE_V2_SHA256, item.slug);
    });
    expect(refreshedItems).toHaveLength(11);
    for (const item of refreshedItems) {
      const resourceId = `${item.templateId}-v2`;
      const pkg = findWebsiteTemplatePackage(resourceId);

      expect(pkg).toMatchObject({
        templateId: `${item.templateId}-v2`,
        resourceId,
        slug: item.slug,
        source: {
          path: item.slug,
          archive: {
            type: "tar.gz",
            sha256: EXPECTED_WEBSITE_TEMPLATE_V2_SHA256[item.slug],
          },
        },
      });
      expect(findWebsiteTemplateResource(resourceId)).toEqual(
        expect.objectContaining({
          id: resourceId,
          targets: ["website"],
        }),
      );
    }
    expect(
      listTemplates("website").some((template) => {
        return template.id.endsWith("-v2");
      }),
    ).toBe(false);
  });

  it("keeps built-in R2 website packages out of the unscoped generic template list", () => {
    const unscopedTemplateIds = new Set(
      listTemplates().map((template) => {
        return template.id;
      }),
    );

    expect(
      WEBSITE_TEMPLATE_ITEMS.some((item) => {
        return unscopedTemplateIds.has(item.templateId);
      }),
    ).toBe(false);
  });

  it("exposes built-in R2 website packages to website-targeted generation", () => {
    const websiteTemplates = listTemplates("website");

    for (const item of WEBSITE_TEMPLATE_ITEMS) {
      const template = websiteTemplates.find((entry) => {
        return entry.id === item.templateId;
      });

      expect(template).toEqual(
        expect.objectContaining({
          id: item.templateId,
          kind: "template",
          targets: ["website"],
          source: expect.objectContaining({
            path: item.slug,
            archive: expect.objectContaining({ type: "tar.gz" }),
          }),
        }),
      );
      expect(findWebsiteTemplateResource(item.id)).toEqual(template);
      expect(findWebsiteTemplatePackage(item.id)).toEqual(
        findWebsiteTemplatePackage(item.templateId),
      );
    }
  });

  it("resolves the current Frosted Scatter archive for website generation", () => {
    const id = "template:frosted-scatter";
    const digest = EXPECTED_WEBSITE_TEMPLATE_SHA256["frosted-scatter"]!;
    expect(resolvePrivateRegistryResourceArchive(id, digest, digest)).toEqual({
      storageName: "registry-resource@template:frosted-scatter",
      versionId:
        "c99a47c1caf5bef00bdf35f1f86a5e85655d5eec1da9697574e064d29c49a2af",
      sha256: digest,
    });
    expect(
      resolvePrivateRegistryResourceArchive(id, "0".repeat(64), digest),
    ).toBeUndefined();
  });

  it("accepts the draining Runner pin only for the original Frosted Scatter resource", () => {
    const previous =
      "3aa13240db1b905b8222c3eb7eccacfeec44f93aba30e3f495e0e2f1dc395e58";
    const current = EXPECTED_WEBSITE_TEMPLATE_SHA256["frosted-scatter"]!;
    expect(
      resolvePrivateRegistryResourceArchive(
        "template:frosted-scatter",
        previous,
        current,
      ),
    ).toMatchObject({
      sha256: previous,
      versionId:
        "2954955f13a31eeb5a9b5cf69c6c170a92c328ed807eed8573bbac52685e2b16",
    });
    expect(
      resolvePrivateRegistryResourceArchive(
        "template:frosted-scatter-v2",
        previous,
        EXPECTED_WEBSITE_TEMPLATE_V2_SHA256["frosted-scatter"]!,
      ),
    ).toBeUndefined();
  });

  it("resolves the private website archive only for its pinned digest", () => {
    const id = "template:beauty-mistgallery";
    const digest =
      "7e7ba35324b81ebbb58996fad659016fba91964b7aac04366f4a474b24e090af";
    expect(findWebsiteTemplatePackage(id)?.source.archive?.sha256).toBe(digest);
    expect(resolvePrivateRegistryResourceArchive(id, digest, digest)).toEqual({
      storageName: "registry-resource@template:beauty-mistgallery",
      versionId:
        "bd9a86a6db4f1bdb84339559d6bba7fc2202a88d87dea701e802e3350057e380",
      sha256: digest,
    });
    expect(
      resolvePrivateRegistryResourceArchive(id, "0".repeat(64), digest),
    ).toBeUndefined();
  });
});
