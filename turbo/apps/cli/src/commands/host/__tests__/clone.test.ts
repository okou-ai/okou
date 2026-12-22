import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { createHash } from "node:crypto";
import {
  existsSync,
  mkdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";

import chalk from "chalk";
import { http, HttpResponse } from "msw";
import {
  afterEach,
  beforeEach,
  describe,
  expect,
  it,
  onTestFinished,
  vi,
} from "vitest";

import { server } from "../../../mocks/server";
import { hostCommand } from "../index";

const FILES_URL = "http://localhost:3000/api/host/sites/:publicSlug/files";
const HOSTED_SITE_URL =
  "https://demo-site-a1b2c3d4-release-01.sites.example.com";
const ARTIFACT_URL =
  "https://dpl-00000000-0000-4000-8000-000000000002.sites.example.com";
const R2_DOWNLOAD_URL = "https://r2.example.com/demo-site";

function sha256(bytes: Buffer): string {
  return createHash("sha256").update(bytes).digest("hex");
}

describe("okou host clone command", () => {
  const mockExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});

  let tempDir: string;

  beforeEach(() => {
    chalk.level = 0;
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    tempDir = join(tmpdir(), `host-clone-${Date.now()}`);
    mkdirSync(tempDir, { recursive: true });
  });

  afterEach(() => {
    rmSync(tempDir, { recursive: true, force: true });
    mockExit.mockClear();
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    vi.unstubAllEnvs();
  });

  it.each([
    ARTIFACT_URL,
    "dpl-00000000-0000-4000-8000-000000000002",
    "/artifacts/abcxyz1234.html",
    "https://app.okou.ai/artifacts/abcxyz1234.html#slide-2",
    "https://app.okou.ai/artifacts/00000000000040008000000000000002.html",
    artifactReferencePath("00000000-0000-4000-8000-000000000002", "index.html"),
  ])("downloads owned deployment files from %s", async (sourceUrl) => {
    const index = Buffer.from("<!doctype html><h1>Hello</h1>");
    const script = Buffer.from("console.log('hello');");
    const destination = join(tempDir, "site");

    const siteFiles = {
      siteId: "00000000-0000-4000-8000-000000000001",
      deploymentId: "00000000-0000-4000-8000-000000000002",
      publicSlug: "demo-site-a1b2c3d4-release-01",
      url: HOSTED_SITE_URL,
      manifestHash: "a".repeat(64),
      downloadExpiresAt: "2099-01-01T00:00:00.000Z",
      deploymentVersion: 1,
      artifactUrl: ARTIFACT_URL,
      aliasUrl: HOSTED_SITE_URL,
      fileCount: 2,
      size: index.byteLength + script.byteLength,
      files: [
        {
          path: "/index.html",
          size: index.byteLength,
          sha256: sha256(index),
          contentType: "text/html; charset=utf-8",
          downloadUrl: `${R2_DOWNLOAD_URL}/index.html?sig=test`,
        },
        {
          path: "/assets/app.js",
          size: script.byteLength,
          sha256: sha256(script),
          contentType: "application/javascript; charset=utf-8",
          immutable: true,
          downloadUrl: `${R2_DOWNLOAD_URL}/assets/app.js?sig=test`,
        },
      ],
    };

    server.use(
      http.get(
        "http://localhost:3000/api/artifact-references/:reference/files",
        ({ request }) => {
          expect(request.headers.get("authorization")).toBe(
            "Bearer test-token",
          );
          return HttpResponse.json(siteFiles);
        },
      ),
      http.get(FILES_URL, ({ params, request }) => {
        expect(params.publicSlug).toBe(
          "dpl-00000000-0000-4000-8000-000000000002",
        );
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        expect(new URL(request.url).searchParams.get("hostname")).toBe(
          URL.canParse(sourceUrl) ? new URL(sourceUrl).hostname : null,
        );
        return HttpResponse.json(siteFiles);
      }),
      http.get(`${R2_DOWNLOAD_URL}/index.html`, () => {
        return new HttpResponse(index);
      }),
      http.get(`${R2_DOWNLOAD_URL}/assets/app.js`, () => {
        return new HttpResponse(script);
      }),
    );

    await hostCommand.parseAsync([
      "node",
      "cli",
      "clone",
      sourceUrl,
      destination,
      "--json",
    ]);

    expect(readFileSync(join(destination, "index.html")).equals(index)).toBe(
      true,
    );
    expect(
      readFileSync(join(destination, "assets", "app.js")).equals(script),
    ).toBe(true);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    const parsed = JSON.parse(stdout) as Record<string, unknown>;
    expect(parsed).toMatchObject({
      publicSlug: "demo-site-a1b2c3d4-release-01",
      deploymentId: "00000000-0000-4000-8000-000000000002",
      artifactUrl: ARTIFACT_URL,
      destination,
      fileCount: 2,
    });
  });

  it("preserves visibility denial without downloading site files", async () => {
    server.use(
      http.get(
        "http://localhost:3000/api/artifact-references/a1b2c3d4e5.html/files",
        () => {
          return HttpResponse.json(
            { error: { message: "Artifact unavailable", code: "NOT_FOUND" } },
            { status: 404 },
          );
        },
      ),
    );
    const destination = join(tempDir, "shared-site");
    await expect(
      hostCommand.parseAsync([
        "node",
        "cli",
        "clone",
        "/artifacts/a1b2c3d4e5.html",
        destination,
        "--json",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(mockConsoleError).toHaveBeenCalledWith(
      expect.stringContaining("Artifact unavailable"),
    );
    expect(mockExit).toHaveBeenCalledWith(1);
    expect(existsSync(destination)).toBe(false);
  });

  it.each([
    "demo-site-a1b2c3d4-release-01",
    HOSTED_SITE_URL,
    new URL(HOSTED_SITE_URL).hostname,
  ])(
    "uses the public slug as the default destination for %s",
    async (source) => {
      const index = Buffer.from("<!doctype html>");

      server.use(
        http.get(FILES_URL, ({ request }) => {
          expect(new URL(request.url).searchParams.get("hostname")).toBe(
            source.includes(".") ? new URL(HOSTED_SITE_URL).hostname : null,
          );
          return HttpResponse.json({
            siteId: "00000000-0000-4000-8000-000000000001",
            deploymentId: "00000000-0000-4000-8000-000000000002",
            publicSlug: "demo-site-a1b2c3d4-release-01",
            url: HOSTED_SITE_URL,
            manifestHash: "a".repeat(64),
            downloadExpiresAt: "2099-01-01T00:00:00.000Z",
            fileCount: 1,
            size: index.byteLength,
            files: [
              {
                path: "/index.html",
                size: index.byteLength,
                sha256: sha256(index),
                contentType: "text/html; charset=utf-8",
                downloadUrl: `${R2_DOWNLOAD_URL}/index.html?sig=test`,
              },
            ],
          });
        }),
        http.get(`${R2_DOWNLOAD_URL}/index.html`, () => {
          return new HttpResponse(index);
        }),
      );

      const originalCwd = process.cwd();
      process.chdir(tempDir);
      try {
        await hostCommand.parseAsync([
          "node",
          "cli",
          "clone",
          source,
          "--json",
        ]);
      } finally {
        process.chdir(originalCwd);
      }

      expect(
        existsSync(
          join(tempDir, "demo-site-a1b2c3d4-release-01", "index.html"),
        ),
      ).toBe(true);
    },
  );

  it("fails when the destination directory is not empty", async () => {
    const destination = join(tempDir, "existing");
    mkdirSync(destination, { recursive: true });
    writeFileSync(join(destination, "file.txt"), "content");

    await expect(async () => {
      await hostCommand.parseAsync([
        "node",
        "cli",
        "clone",
        "demo-site-a1b2c3d4-release-01",
        destination,
      ]);
    }).rejects.toThrow("process.exit called");

    expect(mockConsoleError).toHaveBeenCalledWith(
      expect.stringContaining("is not empty"),
    );
    expect(mockExit).toHaveBeenCalledWith(1);
  });

  it("surfaces hosted site access errors", async () => {
    server.use(
      http.get(FILES_URL, () => {
        return HttpResponse.json(
          {
            error: {
              message: "Hosted site not found",
              code: "NOT_FOUND",
            },
          },
          { status: 404 },
        );
      }),
    );

    await expect(async () => {
      await hostCommand.parseAsync([
        "node",
        "cli",
        "clone",
        "missing-site-a1b2c3d4-release-01",
        join(tempDir, "missing"),
      ]);
    }).rejects.toThrow("process.exit called");

    expect(mockConsoleError).toHaveBeenCalledWith(
      expect.stringContaining("Hosted site not found"),
    );
    expect(mockExit).toHaveBeenCalledWith(1);
  });

  it.each([
    { source: ARTIFACT_URL, renewal: "allow" },
    { source: "/artifacts/abcxyz1234.html", renewal: "allow" },
    { source: ARTIFACT_URL, renewal: "mid-request" },
    { source: ARTIFACT_URL, renewal: "deny" },
    { source: ARTIFACT_URL, renewal: "deployment" },
    { source: ARTIFACT_URL, renewal: "manifest" },
    { source: ARTIFACT_URL, renewal: "fingerprint" },
  ])(
    "renews $source without restarting completed files ($renewal)",
    async ({ source, renewal }) => {
      const start = Date.now();
      const clock = vi.spyOn(Date, "now").mockReturnValue(start);
      onTestFinished(() => {
        return clock.mockRestore();
      });
      const contents = [
        Buffer.from("<h1>Original</h1>"),
        Buffer.from("window.original = true;"),
      ];
      const paths = ["/index.html", "/assets/app.js"];
      const originalId = "00000000-0000-4000-8000-000000000002";
      let listings = 0;
      let firstFileDownloads = 0;
      const destination = join(tempDir, "renewed");
      const listing = ({ request }: { request: Request }) => {
        listings++;
        if (listings > 1) {
          const url = new URL(request.url);
          expect(url.searchParams.get("expectedDeploymentId")).toBe(originalId);
          expect(url.searchParams.get("expectedManifestHash")).toBe(
            "a".repeat(64),
          );
          if (renewal === "deny")
            return HttpResponse.json(
              {
                error: {
                  code: "NOT_FOUND",
                  message: "Hosted site unavailable",
                },
              },
              { status: 404 },
            );
        }
        return HttpResponse.json({
          siteId: "00000000-0000-4000-8000-000000000001",
          deploymentId:
            listings > 1 && renewal === "deployment"
              ? "00000000-0000-4000-8000-000000000003"
              : originalId,
          publicSlug: "demo-site-a1b2c3d4-release-01",
          url: HOSTED_SITE_URL,
          manifestHash:
            listings > 1 && renewal === "fingerprint"
              ? "b".repeat(64)
              : "a".repeat(64),
          downloadExpiresAt: new Date(
            start + listings * 30 * 60 * 1000,
          ).toISOString(),
          fileCount: 2,
          size: contents[0]!.length + contents[1]!.length,
          files: paths.map((path, index) => {
            return {
              path,
              size: contents[index]!.length,
              sha256:
                listings > 1 && index === 1 && renewal === "manifest"
                  ? "f".repeat(64)
                  : sha256(contents[index]!),
              contentType: index === 0 ? "text/html" : "application/javascript",
              downloadUrl: `${R2_DOWNLOAD_URL}${path}?grant=${listings}`,
            };
          }),
        });
      };
      server.use(
        http.get(FILES_URL, listing),
        http.get(
          "http://localhost:3000/api/artifact-references/:reference/files",
          listing,
        ),
        http.get(`${R2_DOWNLOAD_URL}/index.html`, ({ request }) => {
          expect(request.headers.get("Authorization")).toBeNull();
          firstFileDownloads++;
          clock.mockReturnValue(
            start +
              (renewal === "mid-request"
                ? 29 * 60 * 1000
                : 30 * 60 * 1000 - 1000),
          );
          return new HttpResponse(contents[0]);
        }),
        http.get(`${R2_DOWNLOAD_URL}/assets/app.js`, ({ request }) => {
          if (
            renewal === "mid-request" &&
            new URL(request.url).searchParams.get("grant") === "1"
          ) {
            clock.mockReturnValue(start + 30 * 60 * 1000 + 1);
            return new HttpResponse(null, { status: 404 });
          }
          expect(new URL(request.url).searchParams.get("grant")).toBe("2");
          return new HttpResponse(contents[1]);
        }),
      );
      const run = hostCommand.parseAsync([
        "node",
        "okou",
        "clone",
        source,
        destination,
        "--json",
      ]);
      if (renewal === "allow" || renewal === "mid-request") {
        await run;
        expect(readFileSync(join(destination, "assets/app.js"))).toEqual(
          contents[1],
        );
      } else {
        await expect(run).rejects.toThrow("process.exit called");
        expect(existsSync(join(destination, "assets/app.js"))).toBe(false);
        expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
          renewal === "deny"
            ? "Hosted site unavailable"
            : "changed during download",
        );
      }
      expect(readFileSync(join(destination, "index.html"))).toEqual(
        contents[0],
      );
      expect(firstFileDownloads).toBe(1);
      expect(listings).toBe(2);
    },
  );
});
