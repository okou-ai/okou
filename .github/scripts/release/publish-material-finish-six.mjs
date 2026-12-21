// Run with verify or publish and the pinned skills checkout as arguments.
// Only the production environment supplies registry credentials. The verify
// mode checks both files and the compressed bytes with no network writes.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtemp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  buildFileManifest,
  computeVersionId,
  sha256,
  totalFileSize,
} from "./presentation-template-release/shared.mjs";

const source = "a72521a2ad2f79391e9ad409eede8ab3a6e2db72";
const pins = [
  {
    slug: "natural-wood",
    ref: "ref-natural-wood-cube.png",
    storageId: "b34c3042-b8ab-4e79-b741-1a9d1061bad7",
    sha256: "6a763e1ebb3919eec8bf1a697466989901273a1f6383ac507f663432ef4e59d1",
    versionId:
      "df6882bc2cda8be93509cac24afd8a754d66f4e1ad90e907e72936e395906490",
    archiveBytes: 2003525,
    totalBytes: 2149996,
    png: "b9b854ed4654a553499c864b91302d882daf2ddf111fd6f8566a1cf93b8d5e1e",
  },
  {
    slug: "grained-leather",
    ref: "ref-grained-leather-cube.png",
    storageId: "67ca22b5-0efe-4eb2-b535-a43d861d64b8",
    sha256: "f00447c918fd1b8d3d0b1bd180526bf5a5a9f485fb7c761ed41f81bb72a9d1f6",
    versionId:
      "2bea129a15943e97558c9a467d4dbe6dc59f00a7ef82bc5d1be4ec72fe89640b",
    archiveBytes: 2180753,
    totalBytes: 2321887,
    png: "afd3bc271d3a4520c2bf615aac5b62719e175cd0ac9476b30851fb53042c1cbf",
  },
  {
    slug: "frosted-glass",
    ref: "ref-frosted-glass-cube.png",
    storageId: "7ee7c753-6dbf-40b2-984b-e4cc87a82123",
    sha256: "29f101301cf33c5371986107c2da2a6e32d07f5e75e0c40b666737e60f9e5216",
    versionId:
      "01d383d306d5b265684dd97bdd419aee28756fc34d2703c02fd3c72edf7949fe",
    archiveBytes: 1647493,
    totalBytes: 1840248,
    png: "d6dc00f07786005bd7bd9b2cb1c3395fc4026af050298d72b9bb40901075470f",
  },
  {
    slug: "silk-satin",
    ref: "ref-silk-satin-cube.png",
    storageId: "d6c23e9f-f9ea-40e3-8afe-297919ad28bb",
    sha256: "e6c6cfe6375b9fd8591c62c22c1e8153c9b78c5bab28ab83b06448206fadc722",
    versionId:
      "fa16cb1c08a1e8abea4b8455d3d44bb89d6fb1e020e49088e58c6bc1890ea254",
    archiveBytes: 2033796,
    totalBytes: 2173403,
    png: "e5d8014a9f8bce4a21511ac9526644934d69cdcb1fa2217fca5264e49a9986ea",
  },
  {
    slug: "pearlescent-finish",
    ref: "ref-pearlescent-finish-cube.png",
    storageId: "ee6b8aca-e255-4695-97b3-1d7197275c0e",
    sha256: "11e8bbd973f9343364ceee8a14d1027856cade63695d65c499e4b3e30c4a8614",
    versionId:
      "ee982a90a7ce1f7985e4f555e70f29990771fe45723ff6c4d66425ec8c8f79a2",
    archiveBytes: 1631635,
    totalBytes: 1818169,
    png: "c86ca1a905dee3a220bba0c7603447b8e390d826e440683aa384e27ac15859ce",
  },
  {
    slug: "embossed-paper",
    ref: "ref-embossed-paper-cube.png",
    storageId: "0edcf4bb-e872-4e29-a805-f2d05c57617a",
    sha256: "a0f77829404237d4202b7533ac167688a4baf049dd0655e7497c158681832870",
    versionId:
      "972f67bdfdbc216b4c0d3f42263b464cdb5f04797feb45de3d1d28856ac46599",
    archiveBytes: 1995927,
    totalBytes: 2132114,
    png: "dd387701d4f001fa232f5d68d72b8c9f1534e3f976b8a97c9dca459727e3980f",
  },
];
const [, , mode, checkout] = process.argv;
assert.ok(["verify", "publish"].includes(mode));
assert.equal(pins.length, 6);
assert.equal(new Set(pins.map((p) => p.slug)).size, 6);
const git = (...args) =>
  execFileSync("git", ["-C", checkout, ...args], {
    maxBuffer: 12 * 1024 * 1024,
  });
assert.equal(git("rev-parse", "HEAD").toString().trim(), source);
const outputDir =
  mode === "publish"
    ? await mkdtemp(join(tmpdir(), "material-finish-release-"))
    : undefined;
const releases = [];
const packages = new Map();

for (const {
  slug,
  ref,
  storageId,
  sha256: digest,
  versionId,
  archiveBytes,
  totalBytes,
  png: pngHash,
} of pins) {
  const folder = "illustration-template/" + slug;
  const files = await buildFileManifest(checkout, folder);
  assert.deepEqual(
    files.map((f) => f.path).sort(),
    [folder + "/SKILL.md", folder + "/" + ref].sort(),
  );
  assert.equal(totalFileSize(files), totalBytes);
  assert.equal(computeVersionId(storageId, files), versionId);
  const md = await readFile(join(checkout, folder, "SKILL.md"), "utf8");
  assert.ok(
    md.includes("name: " + slug + "\n") &&
      (md.includes("](" + ref + ")") || md.includes("](./" + ref + ")")),
  );
  const png = await readFile(join(checkout, folder, ref));
  assert.equal(sha256(png), pngHash);
  assert.equal(png.readUInt32BE(16), 1122);
  assert.equal(png.readUInt32BE(20), 1402);
  const tar = git(
    "archive",
    "--format=tar",
    "--mtime=2000-01-01T00:00:00Z",
    source + "^{tree}",
    "--",
    folder,
  );
  const bytes = execFileSync("gzip", ["-n", "-9"], {
    input: tar,
    maxBuffer: 12 * 1024 * 1024,
  });
  assert.equal(sha256(bytes), digest);
  assert.equal(bytes.length, archiveBytes);
  const path = slug + ".tar.gz";
  if (outputDir) await writeFile(join(outputDir, path), bytes, { flag: "wx" });
  const resourceId = "image-style:" + slug;
  releases.push({
    slug,
    resourceId,
    newSha256: digest,
    newVersionId: versionId,
  });
  packages.set(slug, {
    slug,
    fileCount: 2,
    totalSize: totalBytes,
    archive: { path },
    registryArchive: {
      archiveBytes,
      objectKey: "registry-archives/v1/" + digest + ".tar.gz",
    },
  });
  console.log(
    "VERIFIED",
    resourceId,
    digest,
    versionId,
    archiveBytes,
    2,
    totalBytes,
  );
}

// Use the same production project and branch as the main registry publisher.
// Keep the connection URI in this process and exclude it from diagnostics.
async function productionUri() {
  const { NEON_PROJECT_ID: project, NEON_API_KEY: key } = process.env;
  if (!project || !key) throw new Error("Missing Neon configuration");
  async function neon(path) {
    const res = await fetch(
      "https://console.neon.tech/api/v2/projects/" +
        encodeURIComponent(project) +
        "/" +
        path,
      {
        headers: { authorization: "Bearer " + key },
        redirect: "error",
        signal: AbortSignal.timeout(20000),
      },
    );
    if (!res.ok) throw new Error("Neon request failed");
    return res.json();
  }
  const { branches } = await neon("branches");
  const prod = branches.filter((b) => b.name === "production");
  assert.equal(prod.length, 1);
  const params = new URLSearchParams({
    branch_id: prod[0].id,
    database_name: "neondb",
    role_name: "neondb_owner",
  });
  const { uri } = await neon("connection_uri?" + params);
  if (!uri || !new URL(uri).hostname.endsWith(".neon.tech"))
    throw new Error("Unexpected connection target");
  return uri;
}

if (mode === "publish") {
  let phase = "environment check";
  let sql, client;
  try {
    assert.equal(process.env.GITHUB_ACTIONS, "true");
    assert.equal(process.env.GITHUB_EVENT_NAME, "pull_request");
    assert.equal(process.env.GITHUB_REPOSITORY, "okou-ai/okou");
    assert.equal(
      process.env.GITHUB_HEAD_REF,
      "chore/publish-material-finish-six-a72521a2",
    );
    assert.equal(
      process.env.R2_PRIVATE_ARTIFACTS_BUCKET_NAME,
      "user-artifact-private-prod",
    );
    assert.ok(!process.env.R2_ENDPOINT);
    const db = await import("./presentation-template-release/database.mjs");
    const r2 = await import("./presentation-template-release/r2.mjs");
    phase = "production database preflight";
    sql = db.createDatabaseClient(await productionUri());
    const state = db.archiveOnlyPublicationState(releases);
    const storage = r2.createRegistryR2Client();
    client = storage.client;
    for (const release of releases) {
      const pkg = packages.get(release.slug);
      const rows =
        await sql`select sha256 from registry_resource_archives where resource_id = ${release.resourceId}`;
      if (rows.length) {
        assert.equal(rows.length, 1);
        assert.equal(rows[0].sha256, release.newSha256);
        state.set(release.slug, {
          pkg,
          archiveSize: pkg.registryArchive.archiveBytes,
        });
        await db.verifyDatabasePublication(sql, [release], state, {
          archiveOnly: true,
        });
      }
    }
    for (const release of releases) {
      phase = "immutable upload and byte comparison for " + release.slug;
      const pkg = packages.get(release.slug);
      const uploaded = await r2.uploadRegistryPackage({
        ...storage,
        outputDir,
        pkg,
        release,
      });
      state.set(release.slug, uploaded);
      console.log(
        "READBACK",
        release.resourceId,
        release.newSha256,
        uploaded.archiveSize,
      );
    }
    phase = "registration of verified archives";
    await db.registerPublication(sql, releases, state, { archiveOnly: true });
    phase = "verification of committed registry rows";
    await db.verifyDatabasePublication(sql, releases, state, {
      archiveOnly: true,
    });
    for (const release of releases)
      console.log(
        "REGISTERED",
        release.resourceId,
        release.newSha256,
        release.newVersionId,
      );
  } catch (error) {
    const code = String(error?.$metadata?.httpStatusCode ?? error?.code ?? "");
    console.error(
      "Publication stopped during",
      phase,
      /^[A-Z0-9_]{1,28}$/.test(code) ? code : "",
    );
    process.exitCode = 1;
  } finally {
    client?.destroy();
    await sql?.end({ timeout: 5 });
  }
}
