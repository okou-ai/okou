import { readFile, readdir, stat } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { prepareContentBundle } from "@okouai/core/content-bundle";
import { http, HttpResponse } from "msw";
import { expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";

const cli = testContext();
const endpoint = "https://api.okou.ai/api/run/connector-skill";
const downloadUrl = "https://packages.example.test/skill.tar.gz";

it("prints a private SKILL.md path and preserves the complete executable bundle", async () => {
  const root = await cli.directory();
  vi.stubEnv("TMPDIR", root);
  const { archive, descriptor } = await prepareContentBundle([
    { path: "SKILL.md", content: Buffer.from("Read scripts/check.sh") },
    {
      path: "scripts/check.sh",
      content: Buffer.from("echo ready"),
      mode: 0o755,
    },
  ]);
  const requests: unknown[] = [];
  cli.use(
    http.get(endpoint, ({ request }) => {
      requests.push({
        auth: request.headers.get("authorization"),
        query: Object.fromEntries(new URL(request.url).searchParams),
      });
      return HttpResponse.json({ ...descriptor, downloadUrl });
    }),
    http.get(downloadUrl, ({ request }) => {
      requests.push({ auth: request.headers.get("authorization") });
      return new HttpResponse(Buffer.from(archive));
    }),
  );
  const result = await cli.runCli(["connector", "skill", "_acme-search"]);
  expect(result.code).toBe(0);
  expect(requests).toEqual([
    { auth: "Bearer cli-fixture", query: { slug: "_acme-search" } },
    { auth: null },
  ]);
  const path = result.stdout.trim();
  expect(basename(path)).toBe("SKILL.md");
  expect(dirname(dirname(path))).toBe(root);
  expect((await stat(dirname(path))).mode & 0o077).toBe(0);
  expect(await readFile(path, "utf8")).toBe("Read scripts/check.sh");
  const script = join(dirname(path), "scripts/check.sh");
  expect(await readFile(script, "utf8")).toBe("echo ready");
  expect((await stat(script)).mode & 0o100).toBe(0o100);
});

it("rejects tampered bytes before writing any files", async () => {
  const root = await cli.directory();
  vi.stubEnv("TMPDIR", root);
  const { archive, descriptor } = await prepareContentBundle([
    { path: "SKILL.md", content: Buffer.from("Instructions") },
  ]);
  cli.use(
    http.get(endpoint, () => {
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
  const result = await cli.runCli(["connector", "skill", "github"]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("integrity mismatch");
  expect(await readdir(root)).toEqual([]);
});
