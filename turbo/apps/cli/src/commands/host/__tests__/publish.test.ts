import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import { createHash } from "node:crypto";
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { hostedSitePrepareRequestSchema } from "@okouai/api-contracts/contracts/host";
import chalk from "chalk";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { DEFAULT_HOSTED_SITE_ROBOTS_TXT } from "../../../lib/host/static-site";
import { server } from "../../../mocks/server";
import { createHostCommand, hostCommand } from "../index";

const PREPARE_URL = "http://localhost:3000/api/host/deployments/prepare";
const COMPLETE_URL =
  "http://localhost:3000/api/host/deployments/:deploymentId/complete";
const INDEX_UPLOAD_URL = "https://uploads.example.com/index";
const ROBOTS_UPLOAD_URL = "https://uploads.example.com/robots";
const ARTIFACT_URL =
  "https://dpl-00000000-0000-4000-8000-000000000002.sites.example.com";
const ALLOCATION_CONFLICT_MESSAGE =
  'Unable to allocate a unique hosted site slug for "demo-site". Retry publishing or choose a different --site value.';

function sha256(bytes: string): string {
  return createHash("sha256").update(bytes).digest("hex");
}

describe("okou host publish command", () => {
  const mockExit = vi.spyOn(process, "exit").mockImplementation((() => {
    throw new Error("process.exit called");
  }) as never);
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});
  const stderrIsTtyDescriptor = Object.getOwnPropertyDescriptor(
    process.stderr,
    "isTTY",
  );

  let tempDir: string;

  beforeEach(() => {
    chalk.level = 0;
    hostCommand.setOptionValue("json", undefined);
    hostCommand.setOptionValue("title", undefined);
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    tempDir = join(tmpdir(), `host-publish-${Date.now()}`);
    mkdirSync(tempDir, { recursive: true });
  });

  afterEach(() => {
    rmSync(tempDir, { recursive: true, force: true });
    mockExit.mockClear();
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    vi.unstubAllEnvs();
    if (stderrIsTtyDescriptor) {
      Object.defineProperty(process.stderr, "isTTY", stderrIsTtyDescriptor);
    } else {
      Reflect.deleteProperty(process.stderr, "isTTY");
    }
  });

  it("requires an explicit display title instead of using the site slug", async () => {
    writeFileSync(join(tempDir, "index.html"), "<main>Report</main>");
    await expect(
      hostCommand.parseAsync(["node", "okou", tempDir, "--site", "demo-site"]),
    ).rejects.toThrow("process.exit called");
    expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
      "--title is required",
    );
    expect(mockConsoleLog.mock.calls).toHaveLength(0);
  });

  it("publishes a shared site with its cloned revision and every signed upload header", async () => {
    const baseDeploymentId = "00000000-0000-4000-8000-000000000021";
    const deploymentId = "00000000-0000-4000-8000-000000000022";
    const siteId = "00000000-0000-4000-8000-000000000023";
    const url = "https://shared-site.okou.app";
    writeFileSync(join(tempDir, "index.html"), "<h1>Edited</h1>");
    const uploads: string[] = [];
    let published = false;
    server.use(
      http.post(PREPARE_URL, async ({ request }) => {
        const input = hostedSitePrepareRequestSchema.parse(
          await request.json(),
        );
        expect(input).toMatchObject({ site: "shared-site", baseDeploymentId });
        expect(input.title).toBeUndefined();
        return HttpResponse.json({
          siteId,
          deploymentId,
          baseDeploymentId,
          publicSlug: "shared-site",
          url,
          title: "Original title",
          visibility: "private",
          uploads: input.files.map((file) => {
            return {
              path: file.path,
              uploadUrl: `https://uploads.example.com${file.path}`,
              headers: {
                "content-type": file.contentType,
                "if-none-match": "*",
                "x-amz-checksum-sha256": Buffer.from(
                  file.sha256,
                  "hex",
                ).toString("base64"),
              },
            };
          }),
        });
      }),
      http.put(
        "https://uploads.example.com/:file",
        async ({ request, params }) => {
          const bytes = Buffer.from(await request.arrayBuffer());
          expect(request.headers.get("if-none-match")).toBe("*");
          expect(request.headers.get("x-amz-checksum-sha256")).toBe(
            createHash("sha256").update(bytes).digest("base64"),
          );
          uploads.push(String(params.file));
          return new HttpResponse(null, { status: 200 });
        },
      ),
      http.post(COMPLETE_URL, ({ params }) => {
        expect(params.deploymentId).toBe(deploymentId);
        expect(uploads).toEqual(["index.html"]);
        published = true;
        return HttpResponse.json({
          siteId,
          deploymentId,
          publicSlug: "shared-site",
          url,
          status: "ready",
          isActive: true,
        });
      }),
    );
    await createHostCommand().parseAsync([
      "node",
      "cli",
      tempDir,
      "--site",
      "shared-site",
      "--base-deployment",
      baseDeploymentId,
      "--json",
    ]);
    expect(published).toBe(true);
    expect(mockConsoleLog.mock.calls.flat().join("\n")).toContain(url);
  });

  it("stops before uploading when the API does not acknowledge the cloned revision", async () => {
    writeFileSync(join(tempDir, "index.html"), "<h1>Edited</h1>");
    const upload = vi.fn();
    server.use(
      http.post(PREPARE_URL, () => {
        return HttpResponse.json({
          siteId: "00000000-0000-4000-8000-000000000023",
          deploymentId: "00000000-0000-4000-8000-000000000022",
          publicSlug: "shared-site",
          url: "https://shared-site.okou.app",
          title: "Original title",
          visibility: "private",
          uploads: [{ path: "/index.html", uploadUrl: INDEX_UPLOAD_URL }],
        });
      }),
      http.put(INDEX_UPLOAD_URL, () => {
        upload();
        return new HttpResponse(null, { status: 200 });
      }),
    );
    await expect(
      createHostCommand().parseAsync([
        "node",
        "cli",
        tempDir,
        "--site",
        "shared-site",
        "--base-deployment",
        "00000000-0000-4000-8000-000000000021",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
      "did not confirm the source deployment",
    );
    expect(upload).not.toHaveBeenCalled();
  });

  it.each([
    { label: "public", privateArtifact: false, publicSlug: "demo-site" },
    { label: "private", privateArtifact: true, publicSlug: "demo-site" },
    {
      label: "public with an automatic suffix",
      privateArtifact: false,
      publicSlug: "demo-site-a1b2",
    },
    {
      label: "private with an automatic suffix",
      privateArtifact: true,
      publicSlug: "demo-site-a1b2",
    },
  ])(
    "uploads a $label bundle and returns delivery URLs in text and JSON",
    async ({ privateArtifact, publicSlug }) => {
      const aliasUrl = `https://${publicSlug}.sites.example.com`;
      const artifactUrl = privateArtifact
        ? `https://app.okou.ai${artifactReferencePath(
            "00000000-0000-4000-8000-000000000002",
            "index.html",
          )}`
        : ARTIFACT_URL;
      const url = privateArtifact ? artifactUrl : aliasUrl;
      const expectedUrl = privateArtifact ? artifactUrl : aliasUrl;
      const alias = privateArtifact ? {} : { aliasUrl };
      const index = "<!doctype html><main>Hosted site</main>";
      let uploadedRobots = false;

      writeFileSync(join(tempDir, "index.html"), index);

      server.use(
        http.post(PREPARE_URL, async ({ request }) => {
          expect(request.headers.get("authorization")).toBe(
            "Bearer test-token",
          );
          const body = hostedSitePrepareRequestSchema.parse(
            await request.json(),
          );
          expect(body).toMatchObject({
            site: "demo-site",
            title: "Demo site",
            artifactKind: "hosted-site",
            spaFallback: true,
          });
          expect(body.slugSuffix).toBeUndefined();

          const filesByPath = new Map(
            body.files.map((file) => {
              return [file.path, file];
            }),
          );

          expect(filesByPath.get("/index.html")).toMatchObject({
            size: Buffer.byteLength(index),
            sha256: sha256(index),
            contentType: "text/html; charset=utf-8",
          });
          expect(filesByPath.get("/robots.txt")).toMatchObject({
            size: Buffer.byteLength(DEFAULT_HOSTED_SITE_ROBOTS_TXT),
            sha256: sha256(DEFAULT_HOSTED_SITE_ROBOTS_TXT),
            contentType: "text/plain; charset=utf-8",
          });

          return HttpResponse.json({
            siteId: "00000000-0000-4000-8000-000000000001",
            title: "Demo site",
            deploymentId: "00000000-0000-4000-8000-000000000002",
            publicSlug,
            url,
            deploymentVersion: 1,
            artifactUrl,
            ...alias,
            visibility: "public",
            uploads: [
              { path: "/index.html", uploadUrl: INDEX_UPLOAD_URL },
              { path: "/robots.txt", uploadUrl: ROBOTS_UPLOAD_URL },
            ],
          });
        }),
        http.put(INDEX_UPLOAD_URL, async ({ request }) => {
          expect(await request.text()).toBe(index);
          return new HttpResponse(null, { status: 200 });
        }),
        http.put(ROBOTS_UPLOAD_URL, async ({ request }) => {
          uploadedRobots = true;
          expect(await request.text()).toBe(DEFAULT_HOSTED_SITE_ROBOTS_TXT);
          return new HttpResponse(null, { status: 200 });
        }),
        http.post(COMPLETE_URL, ({ params }) => {
          expect(params.deploymentId).toBe(
            "00000000-0000-4000-8000-000000000002",
          );
          return HttpResponse.json({
            siteId: "00000000-0000-4000-8000-000000000001",
            title: "Demo site",
            deploymentId: "00000000-0000-4000-8000-000000000002",
            publicSlug,
            url,
            deploymentVersion: 1,
            artifactUrl,
            ...alias,
            isActive: !privateArtifact,
            activeDeploymentVersion: 1,
            status: "ready",
          });
        }),
      );

      await hostCommand.parseAsync([
        "node",
        "cli",
        tempDir,
        "--title",
        "Demo site",
        "--site",
        "demo-site",
        "--spa",
      ]);

      expect(uploadedRobots).toBe(true);

      const stdout = mockConsoleLog.mock.calls.flat().join("\n");
      expect(stdout).toContain("✓ Hosted site deployed");
      expect(stdout).toContain(`Site: ${publicSlug}`);
      if (privateArtifact) {
        expect(stdout).toContain(`URL: ${expectedUrl}`);
        expect(stdout).not.toContain(aliasUrl);
        expect(stdout).not.toContain("Alias:");
      } else {
        expect(stdout).toContain(`Alias: ${aliasUrl}`);
        expect(stdout).not.toContain(ARTIFACT_URL);
      }
      expect(stdout).toContain("Artifact presentation context:");
      expect(stdout).toContain(`[Demo site](<${expectedUrl}>)`);
      expect(stdout).toContain(`\n\n![Demo site](<${expectedUrl}>)\n\n`);
      expect(stdout).toContain(
        "occupies its own Markdown paragraph, with a blank line before and after it, and is outside a code fence",
      );
      expect(stdout).toContain(
        "Both forms reference the same artifact. Including both in one response creates two user-facing references.",
      );

      mockConsoleLog.mockClear();
      await hostCommand.parseAsync([
        "node",
        "cli",
        tempDir,
        "--title",
        "Demo site",
        "--site",
        "demo-site",
        "--spa",
        "--json",
      ]);

      const jsonOutput = mockConsoleLog.mock.calls.flat().join("\n");
      const parsed = JSON.parse(jsonOutput) as Record<string, unknown>;
      expect(parsed).toEqual({
        siteId: "00000000-0000-4000-8000-000000000001",
        title: "Demo site",
        visibility: "public",
        publicSlug,
        deploymentId: "00000000-0000-4000-8000-000000000002",
        deploymentVersion: 1,
        isActive: !privateArtifact,
        activeDeploymentVersion: 1,
        url: expectedUrl,
        ...alias,
        fileCount: 2,
        size:
          Buffer.byteLength(index) +
          Buffer.byteLength(DEFAULT_HOSTED_SITE_ROBOTS_TXT),
        inlineMarkdownLink: `[Demo site](<${expectedUrl}>)`,
        previewMarkdownBlock: `![Demo site](<${expectedUrl}>)`,
        artifactPresentationContext: expect.stringContaining(
          "outside code fences",
        ),
      });
      if (privateArtifact) {
        expect(parsed.aliasUrl).toBeUndefined();
        expect(jsonOutput).not.toContain(aliasUrl);
      }
    },
  );

  it("preserves the legacy suffix and response shape during rollout", async () => {
    const index = "<!doctype html><main>Legacy hosted site</main>";
    const legacyPublicSlug = "demo-site-a1b2c3d4-release-01";
    const legacyUrl = `https://${legacyPublicSlug}.sites.example.com`;

    writeFileSync(join(tempDir, "index.html"), index);
    expect(hostCommand.helpInformation()).toContain("--slug-suffix <suffix>");

    server.use(
      http.post(PREPARE_URL, async ({ request }) => {
        const body = hostedSitePrepareRequestSchema.parse(await request.json());
        expect(body.slugSuffix).toBe("release-01");
        return HttpResponse.json({
          siteId: "00000000-0000-4000-8000-000000000001",
          title: "Demo site",
          deploymentId: "00000000-0000-4000-8000-000000000004",
          publicSlug: legacyPublicSlug,
          url: legacyUrl,
          visibility: "public",
          uploads: [
            { path: "/index.html", uploadUrl: INDEX_UPLOAD_URL },
            { path: "/robots.txt", uploadUrl: ROBOTS_UPLOAD_URL },
          ],
        });
      }),
      http.put(INDEX_UPLOAD_URL, () => {
        return new HttpResponse(null, { status: 200 });
      }),
      http.put(ROBOTS_UPLOAD_URL, () => {
        return new HttpResponse(null, { status: 200 });
      }),
      http.post(COMPLETE_URL, () => {
        return HttpResponse.json({
          siteId: "00000000-0000-4000-8000-000000000001",
          title: "Demo site",
          deploymentId: "00000000-0000-4000-8000-000000000004",
          publicSlug: legacyPublicSlug,
          url: legacyUrl,
          status: "ready",
        });
      }),
    );

    await hostCommand.parseAsync([
      "node",
      "cli",
      tempDir,
      "--title",
      "Demo site",
      "--site",
      "demo-site",
      "--slug-suffix",
      "release-01",
      "--spa",
      "--json",
    ]);

    const stdout = mockConsoleLog.mock.calls.flat().join("\n");
    const parsed = JSON.parse(stdout) as Record<string, unknown>;
    expect(parsed).toMatchObject({
      publicSlug: legacyPublicSlug,
      url: legacyUrl,
      inlineMarkdownLink: `[Demo site](<${legacyUrl}>)`,
      previewMarkdownBlock: `![Demo site](<${legacyUrl}>)`,
      artifactPresentationContext: expect.stringContaining(
        "outside code fences",
      ),
    });
    expect(parsed.artifactUrl).toBeUndefined();
    expect(parsed.aliasUrl).toBeUndefined();
  });

  it.each([
    {
      label: "allocation conflict in TTY",
      isTty: true,
      extraArgs: [],
      message: ALLOCATION_CONFLICT_MESSAGE,
    },
    {
      label: "allocation conflict in non-TTY JSON",
      isTty: false,
      extraArgs: ["--json"],
      message: ALLOCATION_CONFLICT_MESSAGE,
    },
  ])(
    "prints actionable guidance for $label mode",
    async ({ isTty, extraArgs, message }) => {
      writeFileSync(
        join(tempDir, "index.html"),
        "<!doctype html><main>Hosted site</main>",
      );
      Object.defineProperty(process.stderr, "isTTY", {
        configurable: true,
        value: isTty,
      });
      server.use(
        http.post(PREPARE_URL, () => {
          return HttpResponse.json(
            {
              error: {
                code: "CONFLICT",
                message,
              },
            },
            { status: 409 },
          );
        }),
      );

      await expect(
        hostCommand.parseAsync([
          "node",
          "cli",
          tempDir,
          "--title",
          "Demo site",
          "--site",
          "demo-site",
          ...extraArgs,
        ]),
      ).rejects.toThrow("process.exit called");

      expect(mockConsoleError.mock.calls.flat().join("\n")).toContain(
        `409: ${message}`,
      );
      expect(mockExit).toHaveBeenCalledWith(1);
    },
  );
});
