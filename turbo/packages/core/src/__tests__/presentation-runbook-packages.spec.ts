import { describe, expect, it } from "vitest";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "../presentation-template-items";
import {
  buildPresentationRunbookInstructionLines,
  findPresentationRunbookPackage,
  findPresentationRunbookResource,
  listPresentationRunbookPackages,
  presentationTemplateSupportedFormats,
  resolvePresentationRunbookColorToken,
  resolvePresentationRunbookPackage,
} from "../resource-registry";

describe("presentation runbook packages", () => {
  it("keeps default HTML packages and picker style ids unchanged", () => {
    const packages = listPresentationRunbookPackages();
    expect(packages).toEqual(listPresentationRunbookPackages("html"));
    expect(
      packages
        .map((pkg) => {
          return pkg.templateId;
        })
        .sort(),
    ).toEqual(
      PRESENTATION_TEMPLATE_PICKER_ITEMS.map((item) => {
        return item.templateId;
      }).sort(),
    );
    for (const pkg of packages) {
      expect(pkg.outputFormat).toBe("html");
      expect(pkg.resourceId).toBe(
        pkg.slug === "ambient"
          ? "template:html-ppt-ambient-runbook"
          : `${pkg.templateId}-runbook`,
      );
      expect(pkg.source.archive?.sha256).toMatch(/^[a-f0-9]{64}$/);
      expect(findPresentationRunbookPackage(pkg.templateId)).toEqual(pkg);
    }
  });

  it("keeps Chalkboard on HTML and Plain deferred", () => {
    expect(
      findPresentationRunbookPackage("template:html-ppt-chalkboard", "pptx"),
    ).toMatchObject({
      resourceId: "template:html-ppt-chalkboard-runbook",
      authoringFormat: "html",
      outputFormat: "pptx",
    });
    for (const slug of ["chalkboard", "plain"]) {
      expect(
        findPresentationRunbookResource(`template:pptx-${slug}-runbook`),
      ).toBeUndefined();
    }
  });

  it("lists native packages only for styles that publish PPTX", () => {
    const htmlPackages = listPresentationRunbookPackages("html");
    const pptxPackages = listPresentationRunbookPackages("pptx");
    expect(
      pptxPackages.map((pkg) => {
        return pkg.templateId;
      }),
    ).toEqual(
      htmlPackages
        .filter((pkg) => {
          return !pkg.supportedFormats || pkg.supportedFormats.includes("pptx");
        })
        .map((pkg) => {
          return pkg.templateId;
        }),
    );
    for (const pkg of pptxPackages) {
      const htmlPackage = findPresentationRunbookPackage(pkg.templateId);
      if (!htmlPackage) {
        throw new Error(`Missing HTML style for ${pkg.templateId}`);
      }
      expect(pkg.outputFormat).toBe("pptx");
      expect(pkg.slug).toBe(`${htmlPackage.slug}-native`);
      expect(pkg.resourceId).toBe(`template:pptx-${htmlPackage.slug}-runbook`);
      expect(pkg.source).toEqual({ path: pkg.slug });
      expect(findPresentationRunbookPackage(pkg.templateId, "pptx")).toEqual(
        pkg,
      );
      expect(findPresentationRunbookResource(pkg.resourceId)).toMatchObject({
        id: pkg.resourceId,
        kind: "template",
        source: { path: pkg.slug },
      });
    }
    for (const packages of [htmlPackages, pptxPackages]) {
      const distinct = new Set(
        packages.map((pkg) => {
          return pkg.resourceId;
        }),
      );
      // The eight Ambient scenes share a single download in each format.
      expect(distinct.size).toBe(packages.length - 7);
    }
    expect(
      findPresentationRunbookPackage("template:unknown", "pptx"),
    ).toBeUndefined();
    expect(
      findPresentationRunbookResource("template:pptx-unknown-runbook"),
    ).toBeUndefined();
  });

  it.each([
    ["ambient-tide", "tide"],
    ["ambient-soundings", "depth"],
    ["ambient-air", "mesh"],
    ["ambient-voile", "silk"],
    ["ambient-canopy", "leaf"],
    ["ambient-borealis", "aurora"],
    ["ambient-prism", "prism"],
    ["ambient-groove", "vinyl"],
  ])("keeps %s selected for both web and native PowerPoint", (slug, token) => {
    const id = `template:html-ppt-${slug}`;
    const item = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((entry) => {
      return entry.templateId === id;
    });
    expect(item).toMatchObject({
      slug,
      colorSystemId: `color-system:${token}`,
      cardPreviewImagesByTheme: {},
    });
    for (const format of ["html", "pptx"] as const) {
      const pkg = findPresentationRunbookPackage(id, format);
      if (!pkg) {
        throw new Error(`Missing ${id}`);
      }
      const native = format === "pptx";
      const resourceId = native
        ? "template:pptx-ambient-runbook"
        : "template:html-ppt-ambient-runbook";
      expect(pkg).toMatchObject({
        resourceId,
        authoringFormat: format,
        outputFormat: format,
        slug: native ? "ambient-native" : "ambient",
        defaultColorSystem: token,
      });
      expect(
        resolvePresentationRunbookColorToken(pkg, item?.colorSystemId),
      ).toEqual({ token });
      expect(
        resolvePresentationRunbookColorToken(pkg, "color-system:carnival"),
      ).toEqual({ token });
      const instructions = buildPresentationRunbookInstructionLines({
        runbookPackage: pkg,
        colorSystemToken: token,
        imageGenerationEnabled: false,
      }).join("\n");
      expect(instructions).toContain(`okou resource pull ${resourceId} `);
      expect(instructions).toContain(
        native
          ? `--init --color-system ${token}`
          : `color-systems/${token}.css`,
      );
    }
  });

  it.each([
    ["precision-minimal", "solis_ice"],
    ["bold-signal", "vermilion_obsidian"],
    ["editorial-luxury", "burgundy_ivory"],
  ])(
    "selects the native palette of %s even with the picker color ID",
    (slug, token) => {
      const id = `template:html-ppt-${slug}`;
      expect(findPresentationRunbookPackage(id)?.defaultColorSystem).toBe(slug);
      const pkg = findPresentationRunbookPackage(id, "pptx");
      if (!pkg) {
        throw new Error(`Missing ${id}`);
      }
      expect(pkg.authoringFormat).toBe("pptx");
      expect(
        resolvePresentationRunbookColorToken(pkg, `color-system:${slug}`),
      ).toEqual({ token });
    },
  );

  it("delivers HTML first and asks before converting when an HTML-only built-in style is requested as PPTX", () => {
    const style = {
      templateId: "template:html-ppt-schoolhouse",
      slug: "schoolhouse",
      name: "Schoolhouse",
      description: "Classroom presentation",
      defaultColorSystem: "prism",
      supportedFormats: ["html"],
    } as const;
    const html = resolvePresentationRunbookPackage(style, "html");
    const pptx = resolvePresentationRunbookPackage(style, "pptx");
    if (!html || !pptx) {
      throw new Error("Both delivery formats should resolve");
    }
    expect(pptx).toEqual({ ...html, outputFormat: "pptx" });
    const pptxInstructions = buildPresentationRunbookInstructionLines({
      runbookPackage: pptx,
      colorSystemToken: "bauhaus-primary",
      imageGenerationEnabled: false,
    }).join("\n");
    expect(pptxInstructions).toContain("Color system token: bauhaus-primary");
    expect(pptxInstructions).toContain(
      "okou resource pull template:html-ppt-schoolhouse-runbook --dir ./generated/resources",
    );
    expect(pptxInstructions).toContain(
      "./generated/resources/schoolhouse/SKILL.md",
    );
    expect(pptxInstructions).toContain("okou host");
    expect(pptxInstructions).toContain(
      "asking whether the user would like to convert it to PPTX",
    );
    expect(pptxInstructions).toContain(
      "okou presentation convert --input <output-dir>/index.html --out deck.pptx --verify --json",
    );
    expect(pptxInstructions).toContain(
      "okou presentation screenshot --input deck.pptx",
    );
    expect(pptxInstructions).toContain(
      "visually compare every slide with the source HTML",
    );

    const htmlInstructions = buildPresentationRunbookInstructionLines({
      runbookPackage: html,
      colorSystemToken: "bauhaus-primary",
      imageGenerationEnabled: false,
    }).join("\n");
    expect(htmlInstructions).toContain("okou host");
    expect(htmlInstructions).not.toContain(
      "asking whether the user would like to convert it to PPTX",
    );
  });

  it("reports supportedFormats for HTML-only and dual-format built-in styles", () => {
    expect(
      presentationTemplateSupportedFormats("template:html-ppt-chalkboard"),
    ).toEqual(["html"]);
    expect(
      presentationTemplateSupportedFormats("template:html-ppt-schoolhouse"),
    ).toEqual(["html", "pptx"]);
  });

  it.each(["html", "pptx"] as const)(
    "uses the matching %s package directory and authoring workflow",
    (outputFormat) => {
      const pkg = findPresentationRunbookPackage(
        "template:html-ppt-schoolhouse",
        outputFormat,
      );
      if (!pkg) {
        throw new Error(`Missing ${outputFormat} Schoolhouse package`);
      }
      const instructions = buildPresentationRunbookInstructionLines({
        runbookPackage: pkg,
        colorSystemToken: "bauhaus-primary",
        imageGenerationEnabled: false,
      }).join("\n");
      const resourceDir =
        outputFormat === "pptx"
          ? "./generated/resources/pptx"
          : "./generated/resources";
      expect(instructions).toContain(
        `okou resource pull ${pkg.resourceId} --dir ${resourceDir}`,
      );
      const packageDirectory =
        outputFormat === "pptx" ? "schoolhouse-native" : "schoolhouse";
      expect(instructions).toContain(
        `${resourceDir}/${packageDirectory}/SKILL.md`,
      );
      expect(instructions).toContain(
        "If the selected package is unavailable, stop and report it",
      );
      if (outputFormat === "pptx") {
        expect(instructions).toContain(
          "Author an editable native PPTX directly",
        );
        expect(instructions).not.toContain("okou host");
        expect(instructions).not.toContain("index.html");
      } else {
        expect(instructions).toContain(
          "Keep all slides and visible content in index.html",
        );
        expect(instructions).toContain("okou host");
      }
    },
  );

  it("exposes chalkboard as an HTML-only fixed-theme presentation runbook package", () => {
    const htmlPkg = findPresentationRunbookPackage(
      "template:html-ppt-chalkboard",
      "html",
    );
    const pptxPkg = findPresentationRunbookPackage(
      "template:html-ppt-chalkboard",
      "pptx",
    );
    expect(htmlPkg).toMatchObject({
      templateId: "template:html-ppt-chalkboard",
      resourceId: "template:html-ppt-chalkboard-runbook",
      slug: "chalkboard",
      authoringFormat: "html",
      outputFormat: "html",
      supportedFormats: ["html"],
      defaultColorSystem: "chalkboard",
      fixedColorSystem: true,
    });
    expect(
      listPresentationRunbookPackages("pptx").some((pkg) => {
        return pkg.templateId === "template:html-ppt-chalkboard";
      }),
    ).toBe(false);
    expect(pptxPkg).toEqual({ ...htmlPkg, outputFormat: "pptx" });
    expect(resolvePresentationRunbookColorToken(htmlPkg!, undefined)).toEqual({
      token: "chalkboard",
    });
    expect(
      resolvePresentationRunbookColorToken(htmlPkg!, "color-system:prism"),
    ).toEqual({
      token: "chalkboard",
    });
    const instructions = buildPresentationRunbookInstructionLines({
      runbookPackage: htmlPkg!,
      colorSystemToken: "chalkboard",
      imageGenerationEnabled: false,
    }).join("\n");
    expect(instructions).toContain(
      "okou resource pull template:html-ppt-chalkboard-runbook --dir ./generated/resources",
    );
    expect(instructions).toContain("./generated/resources/chalkboard/SKILL.md");
  });

  it.each([
    "cmf-fluted-glass",
    "cmf-cnc-chamfer",
    "cmf-celadon-glaze",
    "cmf-liquid-metal",
    "cmf-anodized-aluminium",
    "cmf-smoked-titanium",
    "cmf-brushed-steel",
  ])("keeps the fixed theme for both %s packages", (slug) => {
    const templateId = `template:html-ppt-${slug}`;
    for (const format of ["html", "pptx"] as const) {
      const pkg = findPresentationRunbookPackage(templateId, format);
      if (!pkg) {
        throw new Error(`Missing ${format} for ${templateId}`);
      }
      const native = format === "pptx";
      const resourceId = native
        ? `template:pptx-${slug}-runbook`
        : `${templateId}-runbook`;
      expect(pkg).toMatchObject({
        templateId,
        resourceId,
        slug: native ? `${slug}-native` : slug,
        authoringFormat: format,
        outputFormat: format,
        defaultColorSystem: slug,
        fixedColorSystem: true,
      });
      expect(resolvePresentationRunbookColorToken(pkg, undefined)).toEqual({
        token: slug,
      });
      expect(
        resolvePresentationRunbookColorToken(pkg, "color-system:prism"),
      ).toEqual({ token: slug });
      const instructions = buildPresentationRunbookInstructionLines({
        runbookPackage: pkg,
        colorSystemToken: slug,
        imageGenerationEnabled: false,
      }).join("\n");
      const directory = native ? `pptx/${slug}-native` : slug;
      expect(instructions).toContain(`okou resource pull ${resourceId} `);
      expect(instructions).toContain(
        `./generated/resources/${directory}/SKILL.md`,
      );
    }
  });

  it("locks fixed-theme mediterranean packages to their built-in riviera palette", () => {
    const htmlPkg = findPresentationRunbookPackage(
      "template:html-ppt-mediterranean",
      "html",
    );
    const pptxPkg = findPresentationRunbookPackage(
      "template:html-ppt-mediterranean",
      "pptx",
    );
    expect(htmlPkg?.fixedColorSystem).toBe(true);
    expect(htmlPkg?.defaultColorSystem).toBe("riviera");
    expect(pptxPkg?.fixedColorSystem).toBe(true);
    expect(pptxPkg?.defaultColorSystem).toBe("riviera");
    expect(resolvePresentationRunbookColorToken(htmlPkg!, undefined)).toEqual({
      token: "riviera",
    });
    expect(
      resolvePresentationRunbookColorToken(htmlPkg!, "color-system:riviera"),
    ).toEqual({
      token: "riviera",
    });
    expect(
      resolvePresentationRunbookColorToken(htmlPkg!, "color-system:prism"),
    ).toEqual({
      token: "riviera",
    });
    expect(
      resolvePresentationRunbookColorToken(
        htmlPkg!,
        "color-system:does-not-exist",
      ),
    ).toEqual({
      error: "unknown-color-system",
    });
  });
});
