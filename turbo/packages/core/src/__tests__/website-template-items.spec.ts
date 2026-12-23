import { describe, expect, it } from "vitest";
import {
  WEBSITE_TEMPLATE_ITEMS,
  findWebsiteTemplateItem,
} from "../website-template-items";
import {
  findWebsiteTemplatePackage,
  findWebsiteTemplateResource,
  listTemplates,
} from "../resource-registry";

const EXPECTED_WEBSITE_TEMPLATE_IDS = [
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
    "3aa13240db1b905b8222c3eb7eccacfeec44f93aba30e3f495e0e2f1dc395e58",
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
    "9cad09f5015b0435990b7d7311fd1fd7e76c09aa487b252039f64d3b6c9b5fac",
  "hotel-daylight":
    "56282d8ed037a9bc76d85a5005b3e0707a550c4d092be50c227adea2f0ce7565",
  "hotel-cumulus":
    "29ad08cb608918d002fccc289408d8127c34994bf62912a81d214f2cb2c93b05",
  "restaurant-roundel":
    "c0d8a5d5ac01fdc687cf3f9da890ffca1df744a8ab51a4e2d13fc1ab3f075d2c",
  "beauty-riot":
    "c25e9df5995dccbe1617e422889ce819278f84b5576ef6d5393166824dfe05c1",
  "health-monochrome":
    "405fbbabb8e64bd499bde21b15dcd8801b187ccd4125ad37c4342747c5a3c3b3",
  "professional-halftone":
    "24b51a6d836554556105a0c140900670e77120001d87311ce262d8146dc26252",
  "realestate-axon":
    "5969b2f20b6b6845f2ca16fbe57dce024134445f643750e198b47f121af88855",
  "creative-orbit":
    "2028cbbfeac924e39473a7f7012a4894efce0ec6211304489f94de6132e79156",
  "creator-signature":
    "13fba460a70655c1666e788fa35df1e277bec8b3c6d900f2cd8b4315934df40a",
  "consumer-ember":
    "8b97795376a9122024cf072598cf871abef821b43a307a47bf421bfdd8d64f4a",
  "events-cobalt":
    "2e7540e0a365b679edd9b7ed5524f369ebb15feec6b5eaaddd5183d4cf3be99c",
  "saas-glassline":
    "76ce445dd74ecf8b2d09b41919c0fcb723b65582705f02bd4e767a532b70544f",
  "beauty-mistgallery":
    "37accaebf4a4116fe076baffa74e8d61ee66ca446f4de4624c961eab4795a159",
  "consumer-limelight":
    "42e1361c7484165acb64240d8cbabc7f443de6c3111966d4b1e19e287e7d61ff",
  "creative-driftwall":
    "84c7bb7770b44b130273aa9a57022c3432547c3e523317379195002427798806",
  "creative-tearline":
    "9699756d34e4d258784b0f6630b3eea80346ad3ab0577b77c015f6476e340345",
  "creator-posterfield":
    "32597279e2fc900b3c7be26fd70a206a55f39a5573c131e7dfde2a323f6e2c93",
  "culture-stillwater":
    "c53cdecfec129dfd2e27fb5116e2d7777fb431a75e0ec6a85cb891875d9999a1",
  "culture-understory":
    "ac26381fce54b869140453a95b3d5953dcfd6592fe97af679b3430c8e8ac5793",
  "events-bigtop":
    "3010559e907a590fd5782667625ebec53d1c3bc2ef2462cea23cd25b8e959d32",
  "events-frieze":
    "053b862b95fde5db01e78e821ab269ab902f6187ecb9e6951e202c7f210346a8",
  "health-nimbus":
    "d3d55222356b08db5f8898a29c91749e1d4f847141553b848c08ff36a5b5ad76",
  "professional-casefile":
    "02aa9d86d3ec4a446cac3e0eb605f6438730bf84c8ce4b3589823b37070f3398",
  "professional-tessera":
    "8b6ee4017822aea43b5ecd4eda06b36f715fc7ccfe9b5a70c2703217e5e4fad5",
  "restaurant-stacker":
    "dd225c56ff917321005cc643a1977cacb0b65eb5a23d63128ebf30c6f81c5920",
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
      id: "website-template:beauty-mistgallery",
      slug: "beauty-mistgallery",
      title: "Mist Gallery",
      templateId: "template:beauty-mistgallery",
      previewImageUrl:
        "https://static.vm0.io/vm0/artifact-templates/website/beauty-mistgallery-7dc6065561/beauty-mistgallery-preview-960x540.webp",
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
});
