/**
 * Tests for okou generate presentation command
 *
 * Tests command-level behavior via parseAsync() following CLI testing principles:
 * - Entry point: command.parseAsync()
 * - Real (internal): prompt parsing and authoring packet generation
 */

import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import chalk from "chalk";
import { listPresentationRunbookPackages } from "@okouai/core/resource-registry";
import { createGenerateCommand } from "../index";
import { createPresentationGenerateCommand } from "../../shared/presentation-generate";

const generateCommand = createGenerateCommand();

describe("okou generate presentation command", () => {
  vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});

  beforeEach(() => {
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
  });

  afterEach(() => {
    mockConsoleLog.mockClear();
    vi.unstubAllEnvs();
  });

  it("blocks 13 slides in a limited workspace before printing authoring instructions", async () => {
    const runId = "d0000000-0000-4000-a000-000000000c82";
    vi.stubEnv("OKOU_RUN_ID", runId);
    vi.stubEnv("OKOU_FREE_PRESENTATION_SLIDE_LIMIT", "12");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    const stderr = vi.spyOn(console, "error").mockImplementation(() => {});
    try {
      const command = createPresentationGenerateCommand();
      await expect(
        command.parseAsync([
          "node",
          "cli",
          "--prompt",
          "Create a deck",
          "--slides",
          "13",
        ]),
      ).rejects.toThrow("process.exit called");
      expect(stderr.mock.calls.flat().join("\n")).toContain(
        `https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=${runId}`,
      );
      expect(mockConsoleLog).not.toHaveBeenCalled();
    } finally {
      stderr.mockRestore();
    }
  });

  it("guides source-aware template selection before authoring", async () => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "presentation",
      "--prompt",
      "API migration plan",
      "--slides",
      "10",
      "--title",
      "API Migration Plan",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("# Okou generate presentation");
    expect(stdout).toContain(
      "If the user asks for a deck without a template, skip template selection and package downloads",
    );
    expect(stdout).toContain("read the source and choose a built-in template");
    expect(stdout).toContain("API migration plan");
    expect(stdout).toContain("Requested output format: html");
    expect(stdout).toContain(
      "The CLI output format is the requested delivery format, not proof of an explicit user choice",
    );
    expect(stdout).toContain("Do not query or update saved preferences");
    expect(stdout).toContain("Requested slide count: 10");
    expect(stdout).toContain(
      "Before choosing a template or planning slides, read the user's request and supplied source text and inspect important charts and images",
    );
    expect(stdout).toContain(
      "Distinguish content sources from visual references and explicitly required templates",
    );
    expect(stdout).toContain(
      "based only on tone, audience fit, and visual preferences",
    );
    expect(stdout).toContain(
      "The scenarios in each description are examples, not subject restrictions",
    );
    expect(stdout).toContain(
      "When visual preferences are unspecified, choose a broadly suitable, understated style consistent with the audience and context",
    );
    expect(stdout).toContain(
      "Keep the choice internal: do not announce the selected template or ask the user to choose or confirm one",
    );
    expect(stdout).toContain(
      "Keep all slides and visible content in index.html; render the first slide without JavaScript",
    );
    expect(stdout).toContain(
      "okou generate image-batch start <manifest.tsv> <state-dir>",
    );
    expect(stdout).toContain("okou generate image-batch wait <state-dir>");
    expect(stdout).toContain(
      "Pull only the selected package once: `okou resource pull <Package from the catalog> --dir ./generated/resources`",
    );
    expect(stdout).toContain(
      "Read SKILL.md in the source directory printed by the pull command fully",
    );
    expect(stdout).toContain(
      "Follow that package's authoring, layout and verification workflow",
    );
    expect(stdout).toContain(
      "Preserve the requested slide count and substantive content",
    );
    expect(stdout).toContain(
      "For HTML delivery, host the finished deck: okou host <output-dir> --site <slug> --title 'API Migration Plan' --artifact-kind presentation-html --preview ./generated/previews/cover.png --json\n",
    );
    expect(stdout).toContain(
      "Uploaded and generated files default to only-me. New hosted sites default to only-me. Redeployments keep the site's visibility unless --visibility is supplied.",
    );
  });

  it.each([undefined, "template:html-ppt-schoolhouse"])(
    "keeps one common policy and current-input slide settings with template %s",
    async (template) => {
      const args = [
        "node",
        "cli",
        "presentation",
        "--prompt",
        "A launch brief",
      ];
      if (template !== undefined) {
        args.push("--template", template);
      }
      await createGenerateCommand().parseAsync(args);
      let stdout = mockConsoleLog.mock.calls.flat().join("\n");
      expect(stdout.match(/^- New presentation format:/gm)).toHaveLength(1);
      expect(stdout.match(/^- Presentation slide count:/gm)).toHaveLength(1);
      expect(stdout).toContain(
        "use the user's requested count or range; otherwise use 8 slides",
      );
      expect(stdout).not.toContain("Requested slide count:");

      mockConsoleLog.mockClear();
      await createGenerateCommand().parseAsync([...args, "--slides", "15"]);
      stdout = mockConsoleLog.mock.calls.flat().join("\n");
      expect(stdout).toContain("Requested slide count: 15");
    },
  );

  it("provides every built-in candidate with its style and pullable package", async () => {
    await createGenerateCommand().parseAsync([
      "node",
      "cli",
      "presentation",
      "--prompt",
      "Explain the attached research to a general business audience",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    const candidates = [
      ...stdout.matchAll(/^### .+ \((template:[^)]+)\)$/gm),
    ].map((match) => {
      return match[1];
    });
    const templates = listPresentationRunbookPackages();
    expect(candidates).toEqual(
      templates.map((template) => {
        return template.templateId;
      }),
    );
    for (const template of templates) {
      expect(stdout).toContain(template.description);
      expect(stdout).toContain(
        `Package: ${template.resourceId}; default color system: ${template.defaultColorSystem}`,
      );
    }
    expect(stdout).toContain("Calm, scholarly and cultivated");
    expect(stdout).toContain("Exuberant, irreverent and loud");
    expect(stdout).toContain("Rational, composed and businesslike");
  });

  it.each([
    { label: "automatic selection", templateArgs: [] },
    {
      label: "template authoring",
      templateArgs: ["--template", "html-ppt-playful-launch"],
    },
  ])("preserves org visibility for $label", async ({ templateArgs }) => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "presentation",
      "--prompt",
      "A team planning deck",
      "--site-slug",
      "team-plan",
      "--visibility",
      "org",
      ...templateArgs,
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    const hostInstructions = stdout.split("\n").filter((line) => {
      return line.startsWith("- For HTML delivery, host the finished deck:");
    });
    expect(hostInstructions).toEqual([
      '- For HTML delivery, host the finished deck: okou host <output-dir> --site team-plan --title "<presentation title>" --artifact-kind presentation-html --visibility org --preview ./generated/previews/cover.png --json',
    ]);
    expect(stdout).toContain(
      "the current message's explicit format (including its selected template format) wins, then this input's frozen presentation default (unset when no Presentation Output Preference block accompanies this input), then HTML",
    );
    expect(stdout).toContain(
      "An existing HTML deck requires an explicit conversion request or confirmation; a default alone does not request its conversion",
    );
    expect(stdout).toContain(
      "Deliver one format unless the user requests multiple formats",
    );
    expect(stdout).toContain(
      "Built-in HTML-only templates are always authored and delivered as HTML (web slides) first rather than auto-converted to PPTX",
    );
    expect(stdout).toContain("okou web upload-file -f <file> --visibility org");
    expect(stdout).toContain(
      "Keep supporting generated media at its default visibility",
    );
    const imageWorkflow = stdout.split("\n").find((line) => {
      return line.startsWith("- Image workflow:");
    });
    expect(imageWorkflow).toContain("okou generate image-batch start");
    expect(imageWorkflow).not.toContain("--visibility org");
  });

  it.each([
    { label: "automatic selection", templateArgs: [] },
    {
      label: "selected template",
      templateArgs: ["--template", "html-ppt-schoolhouse"],
    },
  ])(
    "uses native PPTX packages and file delivery for $label",
    async ({ templateArgs }) => {
      await createPresentationGenerateCommand().parseAsync([
        "node",
        "okou",
        "--format",
        "pptx",
        "--prompt",
        "A school community planning deck",
        "--site-slug",
        "school-plan",
        "--visibility",
        "org",
        ...templateArgs,
      ]);

      const stdout = mockConsoleLog.mock.calls.flat().join("\n");
      expect(stdout).toContain("Requested output format: pptx");
      expect(stdout).toContain(
        "Author an editable native PPTX directly with the selected package",
      );
      expect(stdout).toContain("template:pptx-schoolhouse-runbook");
      expect(stdout).toContain("--dir ./generated/resources/pptx");
      expect(stdout).toContain("SKILL.md");
      expect(stdout).toContain("Deliver the final deck with org visibility");
      expect(stdout).toContain(
        "okou web upload-file -f <deck.pptx> --visibility org",
      );
      expect(stdout).not.toContain("index.html");
      expect(stdout).not.toContain("okou host");
      expect(stdout).not.toContain("conversion instructions");
      expect(stdout).not.toContain("convert to PPTX");

      if (templateArgs.length > 0) {
        expect(stdout).toContain(
          "okou resource pull template:pptx-schoolhouse-runbook --dir ./generated/resources/pptx",
        );
        expect(stdout).toContain(
          "./generated/resources/pptx/schoolhouse-native/SKILL.md",
        );
      } else {
        expect(stdout).toContain(
          "skip template selection and package downloads",
        );
        expect(stdout).toContain("Render and inspect the slide images");
        expect(stdout).toContain("template:pptx-bloom-runbook");
        const packages = [...stdout.matchAll(/^Package: ([^;]+);/gm)].map(
          (match) => {
            return match[1];
          },
        );
        expect(packages).toEqual(
          listPresentationRunbookPackages("pptx").map((template) => {
            return template.resourceId;
          }),
        );
      }
    },
  );

  it.each([
    {
      flag: "--slides",
      value: "3",
      message: "slides must be between 4 and 20",
    },
    {
      flag: "--format",
      value: "pdf",
      message: "Allowed choices are html, pptx",
    },
  ])(
    "rejects invalid $flag with supported choices",
    async ({ flag, value, message }) => {
      const mockStderrWrite = vi
        .spyOn(process.stderr, "write")
        .mockImplementation((() => {
          return true;
        }) as never);

      try {
        await expect(async () => {
          await createPresentationGenerateCommand().parseAsync([
            "node",
            "okou",
            "--prompt",
            "launch plan",
            flag,
            value,
          ]);
        }).rejects.toThrow("process.exit called");

        const stderr = mockStderrWrite.mock.calls
          .map(([chunk]) => {
            return String(chunk);
          })
          .join("");
        expect(stderr).toContain(message);
      } finally {
        mockStderrWrite.mockRestore();
      }
    },
  );

  it.each([
    {
      format: "html",
      formatArgs: [],
      packageId: "template:html-ppt-playful-launch-runbook",
    },
    {
      format: "pptx",
      formatArgs: ["--format", "pptx"],
      packageId: "template:pptx-playful-launch-runbook",
    },
  ])(
    "shows slide design guidance before the $format catalog in help",
    async ({ format, formatArgs, packageId }) => {
      let helpOutput = "";
      const command = createPresentationGenerateCommand()
        .configureOutput({
          writeOut: (str: string) => {
            helpOutput += str;
          },
        })
        .exitOverride();

      await expect(
        command.parseAsync(["node", "okou", ...formatArgs, "--help"]),
      ).rejects.toMatchObject({
        code: "commander.helpDisplayed",
        exitCode: 0,
      });

      expect(helpOutput).toContain("--format <format>");
      expect(helpOutput).toContain(
        "An existing HTML deck requires an explicit conversion request or confirmation",
      );
      expect(helpOutput).toContain(
        "With an explicitly selected HTML-only built-in template, author and host HTML first and ask whether to convert it to PPTX",
      );
      expect(helpOutput).toContain('choices: "html", "pptx"');
      expect(helpOutput).toMatch(/default:\s+"html"/);
      expect(helpOutput).toContain("--template <id>");
      expect(helpOutput).toContain("--slides <count>");
      expect(helpOutput).toContain("--visibility <visibility>");
      const catalog = `Templates (presentation, ${format}):`;
      expect(helpOutput).toContain(catalog);
      expect(helpOutput.match(/Read this guide once per deck/g)).toHaveLength(
        1,
      );
      const beforeCatalog = helpOutput.slice(0, helpOutput.indexOf(catalog));
      expect(beforeCatalog).toContain("Give each slide one job");
      expect(beforeCatalog).toContain(
        "Use the existing preview to check focus",
      );
      expect(beforeCatalog).toContain(
        "skip template selection and package downloads",
      );
      expect(helpOutput).toContain("template:html-ppt-playful-launch");
      expect(helpOutput).toContain(`Package: ${packageId}`);
      expect(helpOutput).toContain(
        'okou generate presentation --format pptx --prompt "A strategy deck for reducing support volume"',
      );
    },
  );

  it("keeps HTML-only built-in templates on HTML delivery first and asks before PPTX conversion", async () => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "presentation",
      "--format",
      "pptx",
      "--prompt",
      "A chalk-style physics walkthrough",
      "--template",
      "template:html-ppt-chalkboard",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain(
      "okou resource pull template:html-ppt-chalkboard-runbook --dir ./generated/resources",
    );
    expect(stdout).toContain("For HTML delivery, host the finished deck:");
    expect(stdout).toContain(
      "asking whether the user would like to convert it to PPTX",
    );
    expect(stdout).toContain(
      "okou presentation screenshot --input deck.pptx --out <preview-dir>",
    );
  });

  it("resolves --template to direct-HTML instructions", async () => {
    await generateCommand.parseAsync([
      "node",
      "cli",
      "presentation",
      "--prompt",
      "create a 15-slide launch deck",
      "--template",
      "html-ppt-playful-launch",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    expect(stdout).toContain("# Presentation Generation (template)");
    expect(stdout).toContain("Requested output format: html");
    expect(stdout).toContain(
      "Selected presentation template: Playful Launch Presentation (template:html-ppt-playful-launch)",
    );
    expect(stdout).toContain(
      "okou resource pull template:html-ppt-playful-launch-runbook --dir ./generated/resources",
    );
    expect(stdout).toContain("Color system token: carnival");
    expect(stdout).toContain(
      "read ./generated/resources/playful-launch/SKILL.md fully and follow its template, authoring, and verification instructions.",
    );
    expect(stdout).toContain(
      "Keep all slides and visible content in index.html; render the first slide without JavaScript",
    );
    expect(stdout).toContain("User request: create a 15-slide launch deck");
    expect(stdout).toContain(
      'For HTML delivery, host the finished deck: okou host <output-dir> --site <slug> --title "<presentation title>" --artifact-kind presentation-html --preview ./generated/previews/cover.png --json\n',
    );
    const imageWorkflowLines = stdout.split("\n").filter((line) => {
      return line.startsWith("- Image workflow:");
    });
    expect(imageWorkflowLines).toHaveLength(1);
    const imageWorkflow = imageWorkflowLines[0] ?? "";
    expect(imageWorkflow).toContain("with no manifest skip this workflow");
    expect(imageWorkflow).toContain(
      "let the command own generation settings/concurrency/retry",
    );
    expect(
      imageWorkflow.indexOf("okou generate image-batch start <manifest.tsv>"),
    ).toBeLessThan(imageWorkflow.indexOf("author the deck while it runs"));
    expect(imageWorkflow.indexOf("author the deck while it runs")).toBeLessThan(
      imageWorkflow.indexOf("okou generate image-batch wait <state-dir>"),
    );
    expect(
      imageWorkflow.indexOf("okou generate image-batch wait <state-dir>"),
    ).toBeLessThan(imageWorkflow.indexOf("<state-dir>/results.tsv"));
  });

  it.each([
    {
      format: "html",
      packageId: "template:html-ppt-playful-launch-runbook",
    },
    { format: "pptx", packageId: "template:pptx-playful-launch-runbook" },
  ])(
    "rejects an unknown template with the $format package catalog",
    async ({ format, packageId }) => {
      const mockConsoleError = vi
        .spyOn(console, "error")
        .mockImplementation(() => {});

      try {
        await expect(async () => {
          await createPresentationGenerateCommand().parseAsync([
            "node",
            "okou",
            "--format",
            format,
            "--prompt",
            "launch plan",
            "--template",
            "not-a-real-template",
          ]);
        }).rejects.toThrow("process.exit called");

        const stderr = mockConsoleError.mock.calls.flat().join("\n");
        expect(stderr).toContain(
          `Unknown template for ${format.toUpperCase()} presentation: not-a-real-template`,
        );
        expect(stderr).toContain(
          `Available templates for ${format.toUpperCase()} presentation:`,
        );
        expect(stderr).toContain(`Package: ${packageId}`);
        expect(stderr).toContain(
          `okou generate presentation --format ${format} --template template:html-ppt-playful-launch --prompt "..."`,
        );
      } finally {
        mockConsoleError.mockRestore();
      }
    },
  );
});
