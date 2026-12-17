import { createHash, randomUUID } from "node:crypto";
import { mkdtemp, readFile, rm, truncate, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { MAX_SINGLE_PUT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { http, HttpResponse } from "msw";
import { afterEach, expect, it, vi } from "vitest";
import { server } from "../../../mocks/server";
import { artifactCommand } from "../../artifact";
import { uploadFileCommand } from "../upload-file";

afterEach(() => {
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
});

it("edits downloaded image bytes in the Runner and publishes to the original link with its pinned revision", async () => {
  const api = "http://localhost:3000";
  const link = "https://app.okou.ai/artifacts/original01.png";
  const artifactId = randomUUID();
  const base = randomUUID();
  const saved = randomUUID();
  const stage = randomUUID();
  const root = `${api}/api/artifacts/${artifactId}`;
  const storage = "https://storage.example.test";
  const source = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGO4Y6MBAAM4AUGx7UnvAAAAAElFTkSuQmCC",
    "base64",
  );
  const updated = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPQCLgEAAHuAUstG+cuAAAAAElFTkSuQmCC",
    "base64",
  );
  const digest = createHash("sha256").update(updated).digest();
  const signedHeaders = {
    "content-type": "image/png",
    "if-none-match": "*",
    "x-amz-checksum-sha256": digest.toString("base64"),
  };
  const directory = await mkdtemp(join(tmpdir(), "okou-original-"));
  const path = join(directory, "edited.png");
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("CLI exited");
  });
  vi.stubEnv("OKOU_API_BACKEND_URL", api);
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  vi.stubEnv("OKOU_TOKEN", "editor-run");
  let revision = base;
  let uploaded: Buffer | undefined;
  server.use(
    http.get(`${api}/api/artifact-references/original01.png`, ({ request }) => {
      expect(request.headers.get("authorization")).toBe("Bearer editor-run");
      expect(new URL(request.url).searchParams.get("kind")).toBe(
        "editable-file",
      );
      return HttpResponse.json({
        editorArtifactId: artifactId,
        filename: "original.png",
        contentType: "image/png",
        url: link,
        target: { kind: "file", id: base },
        expiresAt: "2030-01-01T00:00:00Z",
        downloadUrl: link,
      });
    }),
    http.get(`${root}/editable-content`, ({ request }) => {
      return HttpResponse.json({
        artifactId,
        revision,
        kind: "file",
        filename: "original.png",
        contentType: "image/png",
        title: "Original",
        size: source.length,
        viewUrl: link,
        ...(new URL(request.url).searchParams.get("source") === "download"
          ? { downloadUrl: `${storage}/source` }
          : {}),
      });
    }),
    http.get(`${storage}/source`, ({ request }) => {
      expect(request.headers.has("authorization")).toBe(false);
      return new HttpResponse(source, {
        headers: { "content-type": "image/png" },
      });
    }),
    http.post(`${root}/content-edits`, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe("Bearer editor-run");
      expect(await request.json()).toEqual({
        baseRevision: base,
        content: {
          kind: "file",
          size: updated.length,
          sha256: digest.toString("hex"),
        },
      });
      return HttpResponse.json({
        editId: stage,
        uploads: [
          { path: "/", url: `${storage}/staged`, headers: signedHeaders },
        ],
      });
    }),
    http.put(`${storage}/staged`, async ({ request }) => {
      expect(request.headers.has("authorization")).toBe(false);
      for (const [key, value] of Object.entries(signedHeaders))
        expect(request.headers.get(key)).toBe(value);
      uploaded = Buffer.from(await request.arrayBuffer());
      return new HttpResponse(null, { status: 200 });
    }),
    http.post(`${root}/content-edits/${stage}/commit`, ({ request }) => {
      expect(request.headers.get("authorization")).toBe("Bearer editor-run");
      expect(uploaded).toEqual(updated);
      revision = saved;
      return HttpResponse.json({ revision });
    }),
  );
  try {
    await artifactCommand.parseAsync([
      "node",
      "cli",
      "download",
      link,
      "--for-edit",
      "-o",
      path,
    ]);
    expect(await readFile(path)).toEqual(source);
    expect(JSON.parse(log.mock.calls.at(-1)?.[0])).toMatchObject({
      artifactId,
      revision: base,
      url: link,
    });
    await writeFile(path, updated);
    const publish = [
      "node",
      "cli",
      "-f",
      path,
      "--replace",
      artifactId,
      "--base-revision",
      base,
      "--json",
    ];
    await uploadFileCommand.parseAsync(publish);
    expect(JSON.parse(log.mock.calls.at(-1)?.[0])).toMatchObject({
      artifactId,
      revision: saved,
      url: link,
      filename: "original.png",
    });
    await expect(uploadFileCommand.parseAsync(publish)).rejects.toThrow(
      "CLI exited",
    );
    expect(errors).toHaveBeenCalledWith(
      expect.stringContaining("newer version"),
    );
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});

it("rejects an original file replacement above the R2 single-PUT limit before preparing an edit", async () => {
  const api = "http://localhost:3000";
  const artifactId = randomUUID();
  const base = randomUUID();
  const root = `${api}/api/artifacts/${artifactId}`;
  const directory = await mkdtemp(join(tmpdir(), "okou-original-limit-"));
  const path = join(directory, "oversize.png");
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("CLI exited");
  });
  vi.stubEnv("OKOU_API_BACKEND_URL", api);
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  vi.stubEnv("OKOU_TOKEN", "editor-run");
  let prepareCalled = false;
  server.use(
    http.get(`${root}/editable-content`, () => {
      return HttpResponse.json({
        artifactId,
        revision: base,
        kind: "file",
        filename: "original.png",
        contentType: "image/png",
        title: "Original",
        size: 16,
        viewUrl: "https://app.okou.ai/artifacts/original01.png",
      });
    }),
    http.post(`${root}/content-edits`, () => {
      prepareCalled = true;
      return HttpResponse.json({});
    }),
  );
  try {
    await writeFile(path, "");
    await truncate(path, MAX_SINGLE_PUT_UPLOAD_BYTES + 1);
    await expect(
      uploadFileCommand.parseAsync([
        "node",
        "cli",
        "-f",
        path,
        "--replace",
        artifactId,
        "--base-revision",
        base,
      ]),
    ).rejects.toThrow("CLI exited");
    expect(prepareCalled).toBe(false);
    expect(errors).toHaveBeenCalledWith(expect.stringContaining("5115 MiB"));
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});
