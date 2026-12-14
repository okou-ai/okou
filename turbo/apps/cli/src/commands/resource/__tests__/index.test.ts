import { createHash } from "node:crypto";
import { mkdir, readFile, readdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { WEBSITE_TEMPLATE_ITEMS } from "@okouai/core";
import { http, HttpResponse } from "msw";
import { create } from "tar";
import { describe, expect, it, onTestFinished } from "vitest";
import { testContext } from "../../../test/cli-context";
import { ILLUSTRATION_ARCHIVE } from "./fixtures/illustration-archive";

// Independent release pins for the v2 downloads requested over HTTP.
const websitePins: Record<string, string> = {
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

const cli = testContext();
const registry = "https://api.okou.ai/api/registry";
const pinned = registry + "/resources/download";
const current = registry + "/presentation-templates/download";
const storage = "https://packages.example.test/release.tgz";

function observeDownloads(endpoint: string, respond: () => Response) {
  const requests: unknown[] = [];
  cli.use(
    http.get(endpoint, ({ request }) => {
      requests.push({
        auth: request.headers.get("authorization"),
        ...Object.fromEntries(new URL(request.url).searchParams),
      });
      return respond();
    }),
  );
  return requests;
}

function metadata(id: string, sha256: string) {
  return HttpResponse.json({
    url: storage,
    sha256,
    id,
    type: "tar.gz",
    expiresInSeconds: 300,
    versionId: "v1",
    fileCount: 1,
    size: ILLUSTRATION_ARCHIVE.length,
  });
}

async function pull(id: string, folder?: string) {
  return cli.runCli([
    "resource",
    "pull",
    id,
    ...(folder ? ["--dir", folder] : []),
  ]);
}

describe("pinned registry archives", () => {
  it.each([
    [
      "template",
      "dot-matrix",
      "5d9f69b7f9625681b5b6183623cbece78c4f40dc6fe585ca799212d05e589623",
    ],
    [
      "color-system",
      "carnival",
      "70d3721484929f0c841da5b0ecdb81889e81b5f37280607889c532cee1183f48",
    ],
  ])(
    "requests the same %s package by short and canonical name",
    async (kind, slug, expectedSha256) => {
      const id = kind + ":" + slug;
      const folder = await cli.directory();
      const requests = observeDownloads(pinned, () => {
        return metadata(id, "0".repeat(64));
      });
      for (const name of [slug, id]) {
        const result = await pull(name, folder);
        expect(result.stderr).toContain("digest metadata mismatch");
        expect(result.code).toBe(1);
      }
      const request = { auth: "Bearer cli-fixture", id, expectedSha256 };
      expect(requests).toEqual([request, request]);
      expect(await readdir(folder)).toEqual([]);
    },
  );

  it("authenticates the pull-only reverse template guide and rejects stale metadata", async () => {
    const id = "skill:presentation-reverse-template";
    const requests = observeDownloads(pinned, () => {
      return metadata(id, "f".repeat(64));
    });
    const result = await pull(id, await cli.directory());
    expect(requests).toEqual([
      {
        id,
        auth: "Bearer cli-fixture",
        expectedSha256:
          "4b2bb4ee2a041d57a2fe9ba07b796a690c6dbe130c6e232fa98364b6ed6aeb11",
      },
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("digest metadata mismatch");
  });

  it("routes every v2 website selection to its own pinned archive", async () => {
    const folder = await cli.directory();
    const requests = observeDownloads(pinned, () => {
      return HttpResponse.json(
        { error: { code: "NOT_FOUND", message: "Unavailable release" } },
        { status: 404 },
      );
    });
    const refreshedItems = WEBSITE_TEMPLATE_ITEMS.filter((item) => {
      return Object.hasOwn(websitePins, item.slug);
    });
    for (const item of refreshedItems) {
      const result = await pull(item.templateId + "-v2", folder);
      expect(result.stderr).toContain("Unavailable release");
    }
    expect(requests).toEqual(
      refreshedItems.map((item) => {
        return {
          auth: "Bearer cli-fixture",
          id: item.templateId + "-v2",
          expectedSha256: websitePins[item.slug],
        };
      }),
    );
    expect(await readdir(folder)).toEqual([]);
  });

  it("routes an industry website template to its single pinned archive", async () => {
    const folder = await cli.directory();
    const requests = observeDownloads(pinned, () => {
      return HttpResponse.json(
        { error: { code: "NOT_FOUND", message: "Unavailable release" } },
        { status: 404 },
      );
    });
    const result = await pull("template:culture-stickerbomb", folder);
    expect(result.stderr).toContain("Unavailable release");
    expect(requests).toEqual([
      {
        auth: "Bearer cli-fixture",
        id: "template:culture-stickerbomb",
        expectedSha256:
          "9cad09f5015b0435990b7d7311fd1fd7e76c09aa487b252039f64d3b6c9b5fac",
      },
    ]);
  });

  it.each(["published", "modified"])(
    "checks the bytes of a %s image style before extracting",
    async (variant) => {
      const folder = await cli.directory();
      const id = "image-style:vm0-illustration";
      const expectedSha256 = createHash("sha256")
        .update(ILLUSTRATION_ARCHIVE)
        .digest("hex");
      const requests = observeDownloads(pinned, () => {
        return metadata(id, expectedSha256);
      });
      const bytes = Buffer.from(ILLUSTRATION_ARCHIVE);
      if (variant === "modified") bytes.writeUInt8(bytes.readUInt8(4) ^ 1, 4);
      cli.use(
        http.get(storage, () => {
          return new HttpResponse(bytes);
        }),
      );
      const result = await pull(id, folder);
      expect(requests).toEqual([
        { id, expectedSha256, auth: "Bearer cli-fixture" },
      ]);
      if (variant === "modified") {
        expect(result.code).toBe(1);
        expect(result.stderr).toContain("archive digest mismatch");
        expect(await readdir(folder)).toEqual([]);
        return;
      }
      const source = join(folder, "illustration-template", "vm0-illustration");
      expect(result.code, result.stderr).toBe(0);
      expect(result.stdout).toContain(source);
      expect(result.stdout).toContain("Pulled " + id);
      expect(await readFile(join(source, "SKILL.md"), "utf8")).toContain(
        "# vm0 Illustration",
      );
    },
  );
});

describe("current presentation releases", () => {
  it.each([
    ["pptx", "schoolhouse-native"],
    ["html-ppt", "schoolhouse"],
  ])(
    "installs only the requested %s package and prints its location",
    async (format, slug) => {
      const root = await cli.directory();
      const source = join(root, slug);
      await mkdir(source);
      const guide = "Guide for " + slug;
      await writeFile(join(source, "SKILL.md"), guide);
      const file = join(root, "published.tgz");
      await create({ file, cwd: root, gzip: true }, [slug]);
      const body = await readFile(file);
      const requests = observeDownloads(current, () => {
        return HttpResponse.json({ url: storage });
      });
      cli.use(
        http.get(storage, () => {
          return new HttpResponse(body);
        }),
      );
      const id = `template:${format}-schoolhouse-runbook`;
      const custom = format === "pptx" ? join(root, "native") : undefined;
      if (!custom) {
        const original = process.cwd();
        process.chdir(root);
        onTestFinished(() => {
          process.chdir(original);
        });
      }
      const result = await pull(id, custom);
      expect(result.code, result.stderr).toBe(0);
      expect(requests).toEqual([{ id, auth: "Bearer cli-fixture" }]);
      const destination = custom ?? join(root, "generated", "resources");
      expect(await readdir(destination)).toEqual([slug]);
      expect(await readFile(join(destination, slug, "SKILL.md"), "utf8")).toBe(
        guide,
      );
      expect(result.stdout).toContain("Pulled " + id);
      expect(result.stdout).toContain(
        "Source path:  " + join(destination, slug),
      );
    },
  );

  it("leaves the destination untouched when the native release is missing", async () => {
    const root = await cli.directory();
    const id = "template:pptx-schoolhouse-runbook";
    const requests = observeDownloads(current, () => {
      return HttpResponse.json(
        {
          error: { code: "NOT_FOUND", message: "Native template unpublished" },
        },
        { status: 404 },
      );
    });
    const result = await pull(id, join(root, "out"));
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("404: Native template unpublished");
    expect(await readdir(root)).toEqual([]);
    expect(requests).toEqual([{ id, auth: "Bearer cli-fixture" }]);
  });
});
