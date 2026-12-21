import { describe, expect, it } from "vitest";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "../presentation-template-items";
import {
  buildPresentationRunbookInstructionLines,
  findPresentationRunbookPackage,
  findPresentationRunbookResource,
  listPresentationRunbookPackages,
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

  it("recognizes Ambient and CMF native downloads while authoring through HTML", () => {
    const styles = listPresentationRunbookPackages("html").filter((pkg) => {
      return pkg.slug === "ambient" || pkg.slug.startsWith("cmf-");
    });
    expect(styles).toHaveLength(15);
    const downloads = new Set<string>();
    const native = listPresentationRunbookPackages("pptx");
    for (const style of styles) {
      const resourceId = `template:pptx-${style.slug}-runbook`;
      downloads.add(resourceId);
      expect(findPresentationRunbookResource(resourceId)).toMatchObject({
        id: resourceId,
        kind: "template",
        source: { path: `${style.slug}-native` },
      });
      expect(findPresentationRunbookPackage(style.templateId, "pptx")).toEqual({
        ...style,
        outputFormat: "pptx",
      });
      expect(native).not.toContainEqual(
        expect.objectContaining({ resourceId }),
      );
    }
    expect(downloads.size).toBe(8);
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
    const resourceIds = [...htmlPackages, ...pptxPackages].map((pkg) => {
      return pkg.resourceId;
    });
    const ambientId = "template:html-ppt-ambient-runbook";
    const distinctPackages = resourceIds.filter((id) => {
      return id !== ambientId;
    });
    expect(resourceIds.length - distinctPackages.length).toBe(8);
    expect(new Set(distinctPackages).size).toBe(distinctPackages.length);
    expect(findPresentationRunbookResource(ambientId)?.source.path).toBe(
      "ambient",
    );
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
  ])(
    "keeps %s selected for both web and converted PowerPoint",
    (slug, token) => {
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
        expect(pkg).toMatchObject({
          resourceId: "template:html-ppt-ambient-runbook",
          authoringFormat: "html",
          outputFormat: format,
          slug: "ambient",
          defaultColorSystem: token,
        });
        expect(
          resolvePresentationRunbookColorToken(pkg, "color-system:carnival"),
        ).toEqual({ token });
        expect(
          buildPresentationRunbookInstructionLines({
            runbookPackage: pkg,
            colorSystemToken: token,
            imageGenerationEnabled: false,
          }).join("\n"),
        ).toContain(`color-systems/${token}.css`);
      }
    },
  );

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

  it("uses the HTML archive and converts the checked deck for an HTML-only style requested as PPTX", () => {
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
    const instructions = buildPresentationRunbookInstructionLines({
      runbookPackage: pptx,
      colorSystemToken: "bauhaus-primary",
      imageGenerationEnabled: false,
    }).join("\n");
    expect(instructions).toContain("Color system token: bauhaus-primary");
    expect(instructions).toContain(
      "okou resource pull template:html-ppt-schoolhouse-runbook --dir ./generated/resources",
    );
    expect(instructions).toContain(
      "./generated/resources/schoolhouse/SKILL.md",
    );
    expect(instructions).toContain(
      "okou presentation convert --input <output-dir>/index.html --out deck.pptx --verify --json",
    );
    expect(instructions).toContain(
      "okou presentation screenshot --input deck.pptx",
    );
    expect(instructions).toContain("Deliver the final .pptx");
    expect(instructions).not.toContain("okou host");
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
  ])(
    "exposes %s as an HTML-only fixed-theme presentation runbook package",
    (slug) => {
      const templateId = `template:html-ppt-${slug}`;
      const resourceId = `${templateId}-runbook`;
      const htmlPkg = findPresentationRunbookPackage(templateId, "html");
      const pptxPkg = findPresentationRunbookPackage(templateId, "pptx");
      expect(htmlPkg).toMatchObject({
        templateId,
        resourceId,
        slug,
        authoringFormat: "html",
        outputFormat: "html",
        supportedFormats: ["html"],
        defaultColorSystem: slug,
        fixedColorSystem: true,
      });
      expect(
        listPresentationRunbookPackages("pptx").some((pkg) => {
          return pkg.templateId === templateId;
        }),
      ).toBe(false);
      expect(pptxPkg).toEqual({ ...htmlPkg, outputFormat: "pptx" });
      expect(resolvePresentationRunbookColorToken(htmlPkg!, undefined)).toEqual(
        {
          token: slug,
        },
      );
      expect(
        resolvePresentationRunbookColorToken(htmlPkg!, "color-system:prism"),
      ).toEqual({
        token: slug,
      });
      const instructions = buildPresentationRunbookInstructionLines({
        runbookPackage: htmlPkg!,
        colorSystemToken: slug,
        imageGenerationEnabled: false,
      }).join("\n");
      expect(instructions).toContain(
        `okou resource pull ${resourceId} --dir ./generated/resources`,
      );
      expect(instructions).toContain(`./generated/resources/${slug}/SKILL.md`);
    },
  );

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
