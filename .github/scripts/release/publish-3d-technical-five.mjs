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

const source = "fc314d49dcf2369bd14d5b2e5d0ace1bc379bd4d";
const pins = [
  {
    slug: "exploded-view",
    ref: "ref-watch-movement.png",
    storageId: "6333117e-389a-4bfc-b87e-fbd774ebff78",
    sha256: "3b9d3c070e911c46fbec54bed0ae7054d17e0b804c11868c98dc87a21e8a6dca",
    versionId:
      "7078e2b1d5e0fa9663ef4d8b5550519610217bd423827bff4d8c987ecaf0d773",
    archiveBytes: 2198500,
    totalBytes: 2319075,
  },
  {
    slug: "technical-blueprint",
    ref: "ref-lunar-rover.png",
    storageId: "73925e2b-d98e-439b-88e7-0805fc2893b8",
    sha256: "dc668c696a74f44641b4314161a900101f324901a62f2842502e2c9076d3dfc5",
    versionId:
      "3711108ce36f4bcbb665e4c90b8a753e5766335a2819c1d4daaf418df691df83",
    archiveBytes: 3091291,
    totalBytes: 3182010,
  },
  {
    slug: "wireframe-3d",
    ref: "ref-rail-interchange.png",
    storageId: "3edff8e0-d84e-4f32-a594-0ea603f924af",
    sha256: "50c73c072f3dc372d6222cc0c5aa7343c79781e2f670568c261c9d905282838b",
    versionId:
      "b70ff6dc2ed3bdd365f19f457597473e42732ffc0a2efc17ab89d6cd72338b8f",
    archiveBytes: 3175743,
    totalBytes: 3224204,
  },
  {
    slug: "cutaway-view",
    ref: "ref-polar-research-ship.png",
    storageId: "4df9c396-ee54-47ec-a9cc-43e7f6fa0f71",
    sha256: "53bf33fc7bdfdaf64a645eed97302205531efcf964f405bb8d030fece9aed14e",
    versionId:
      "b178d2cae79b6e796b03bb06d4e3cd9da7235768c4ac113bd00f4ec3ecbc1853",
    archiveBytes: 3011376,
    totalBytes: 3060161,
  },
  {
    slug: "flow-visualization",
    ref: "ref-slipstream.png",
    storageId: "3586e0a1-48da-4240-88d4-8577cf30fddd",
    sha256: "a6420627b916290c59a43dbe032d224fad8bb76a52eb003f0836e553a83c8e63",
    versionId:
      "d413fc8ffffe154d578c091c0741c61b9b82243b7054ddad71e78c62e4d21985",
    archiveBytes: 1964229,
    totalBytes: 2074871,
  },
];
const [, , mode, checkout] = process.argv;
assert.ok(["verify", "publish"].includes(mode));
assert.equal(pins.length, 5);
assert.equal(new Set(pins.map((p) => p.slug)).size, 5);
const git = (...args) =>
  execFileSync("git", ["-C", checkout, ...args], {
    maxBuffer: 12 * 1024 * 1024,
  });
assert.equal(git("rev-parse", "HEAD").toString().trim(), source);
const outputDir = await mkdtemp(join(tmpdir(), "technical-five-release-"));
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
    md.includes("name: " + slug + "\n") && md.includes("](./" + ref + ")"),
  );
  const png = await readFile(join(checkout, folder, ref));
  assert.equal(png.readUInt32BE(16), 1448);
  assert.equal(png.readUInt32BE(20), 1086);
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
  await writeFile(join(outputDir, path), bytes, { flag: "wx" });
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
    assert.equal(process.env.GITHUB_REPOSITORY, "okou-ai/okou");
    assert.equal(
      process.env.GITHUB_HEAD_REF,
      "chore/publish-3d-technical-five-fc314d49",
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
