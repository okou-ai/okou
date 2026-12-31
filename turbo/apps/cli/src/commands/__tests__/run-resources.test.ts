import { readFile, readdir } from "node:fs/promises";
import { dirname, join } from "node:path";
import { prepareTemplateGuidanceBundle } from "@okouai/core/template-guidance-bundle";
import { http, HttpResponse } from "msw";
import { expect, it, vi } from "vitest";
import { testContext } from "../../test/cli-context";

const cli = testContext();
const api = "https://api.okou.ai/api";
const id = "00000000-0000-4000-8000-000000000023";
const downloadUrl = "https://packages.example.test/download";
const endpoint = `${api}/run-resources`;

it.each([
  ["custom", "presentation"],
  ["custom", "document"],
  ["custom", "illustration"],
  ["custom", null],
  ["presentation", "presentation"],
  ["presentation", null],
] as const)(
  "pulls a %s template with kind %s and keeps the token on the API",
  async (kind, templateKind) => {
    const root = await cli.directory();
    vi.stubEnv("TMPDIR", root);
    const { archive, descriptor } = await prepareTemplateGuidanceBundle([
      { path: "SKILL.md", content: Buffer.from("Read assets/style.md") },
      { path: "assets/style.md", content: Buffer.from("Style") },
    ]);
    const auth: (string | null)[] = [];
    cli.use(
      http.get(`${endpoint}/templates/${kind}/${id}`, ({ request }) => {
        auth.push(request.headers.get("authorization"));
        return HttpResponse.json(
          { ...descriptor, downloadUrl },
          {
            headers: templateKind
              ? { "x-okou-template-kind": templateKind }
              : {},
          },
        );
      }),
      http.get(downloadUrl, ({ request }) => {
        auth.push(request.headers.get("authorization"));
        return new HttpResponse(Buffer.from(archive));
      }),
    );
    const result = await cli.runCli([
      "template",
      "pull",
      id,
      ...(kind === "presentation" ? ["--presentation"] : []),
    ]);
    expect(result.code).toBe(0);
    expect(auth).toEqual(["Bearer cli-fixture", null]);
    const path = result.stdout.trim();
    const skill = await readFile(path, "utf8");
    if (templateKind === "presentation") {
      expect(skill).toMatch(/^Read assets\/style.md/);
      expect(skill.match(/Give each slide one job/g)).toHaveLength(1);
    } else {
      expect(skill).toBe("Read assets/style.md");
    }
    expect(await readFile(join(dirname(path), "assets/style.md"), "utf8")).toBe(
      "Style",
    );
  },
);

it("rejects tampered guidance before creating the template directory", async () => {
  const root = await cli.directory();
  vi.stubEnv("TMPDIR", root);
  const { archive, descriptor } = await prepareTemplateGuidanceBundle([
    { path: "SKILL.md", content: Buffer.from("Instructions") },
  ]);
  cli.use(
    http.get(`${endpoint}/templates/custom/${id}`, () => {
      return HttpResponse.json({
        ...descriptor,
        sha256: "0".repeat(64),
        downloadUrl,
      });
    }),
    http.get(downloadUrl, () => {
      return new HttpResponse(Buffer.from(archive));
    }),
  );
  const result = await cli.runCli(["template", "pull", id]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("integrity mismatch");
  expect(await readdir(root)).toEqual([]);
});

it("resolves an artifact ID through the authorized reference download", async () => {
  const path = join(await cli.directory(), "report.txt");
  cli.use(
    http.get(`${endpoint}/artifacts/${id}`, () => {
      return HttpResponse.json({
        reference: "https://app.okou.ai/artifacts/abcxyz1234.txt",
      });
    }),
    http.get(`${api}/artifact-references/abcxyz1234.txt/download`, () => {
      return HttpResponse.json({
        kind: "file",
        url: downloadUrl,
        filename: "report.txt",
        contentType: "text/plain",
      });
    }),
    http.get(downloadUrl, () => {
      return new HttpResponse("Latest");
    }),
  );
  const result = await cli.runCli([
    "artifact",
    "download",
    id,
    "--catalog-id",
    "-o",
    path,
  ]);
  expect(result.code).toBe(0);
  expect(await readFile(path, "utf8")).toBe("Latest");
});

it("does not fall back to a file ID on a missing catalog entry", async () => {
  const root = await cli.directory();
  cli.use(
    http.get(`${endpoint}/artifacts/${id}`, () => {
      return HttpResponse.json(
        { error: { code: "NOT_FOUND", message: "Artifact unavailable" } },
        { status: 404 },
      );
    }),
  );
  const result = await cli.runCli([
    "artifact",
    "download",
    id,
    "--catalog-id",
    "-o",
    join(root, "report.txt"),
  ]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("Artifact unavailable");
  expect(await readdir(root)).toEqual([]);
});
