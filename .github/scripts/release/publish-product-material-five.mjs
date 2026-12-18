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

const source = "dc46504aee5962a68d8ab435f0c26d454c93a4bc";
const pins = [
  {
    slug: "precision-minimalism",
    ref: "ref-camera.png",
    storageId: "7e155fdd-ad01-4998-9526-cd401358eb9b",
    sha256: "481b6943a139ee3e88378a1899186cf11e386336a493967dd7b247183aa4adfd",
    versionId:
      "5452a73c64d1df3e59cc880688eafc3994d4c6240cd73acb36c7b186606a0a82",
    archiveBytes: 1954800,
    totalBytes: 2127804,
    png: "9e687ad9a577220fee21e02d0f84d5b86b7737ba194b2652c1ff5f4fd3c06b80",
  },
  {
    slug: "functional-design",
    ref: "ref-table-radio.png",
    storageId: "1fcc4ab9-ffd9-4b1f-b0ee-2585bcf04e0c",
    sha256: "fd1740895bd4441b6f27eaaf6b166f360b1a2d5e07020433d0aead5bb3393338",
    versionId:
      "fa68ab97021d58fdcf37d666b3e5827dd2cbc9bbdcf9bd727fe2e0ad293bd49b",
    archiveBytes: 1864531,
    totalBytes: 2038909,
    png: "d6e7d8368f46ec4c897ae1e8c8fd30f30cd19dfe8c254918af2ac93aa41d1428",
  },
  {
    slug: "glassmorphism",
    ref: "ref-glass-player.png",
    storageId: "5edd8070-948f-418f-b562-3e42ddbd822b",
    sha256: "26022234ea93288d1fbb25af2e537c20c1530c36352e5a3bd846732e0d96ce5c",
    versionId:
      "250c6c6a12bef514b49e79d47194f2cdc62f393af20d2ef599ef8973842106d1",
    archiveBytes: 1382097,
    totalBytes: 1592592,
    png: "9b70ea1de192450dd2a0c1244ef1a16fbb0e4c3e72796dd8e44f13f64f415a30",
  },
  {
    slug: "cyber-minimalism",
    ref: "ref-concept-car.png",
    storageId: "c92f2c7b-3aee-4a54-be90-d0a151f8d1b4",
    sha256: "56ff8be4527e38d9f0a9a2b2efcc768af700574c1b37752d45c5260342aa4fa5",
    versionId:
      "f30952edd6dc6a2023ca3ea21c73a8e1e92f12f9547e8f4aa236ffb72d6b636a",
    archiveBytes: 501889,
    totalBytes: 598871,
    png: "0aa7f770b0a7631f6cdeb0a3e01f5857f77212724ad0856d6cdeedf795ff9e10",
  },
  {
    slug: "screen-print",
    ref: "ref-coastal-egret.png",
    storageId: "368c2855-7105-48c2-ad88-048b931144e9",
    sha256: "b673c790cc038658cd89035634ec19563520e68a4ea16d81a13f34ef50e3eb57",
    versionId:
      "6f563d0a8287e9537e8b2bf0c614a85aa8536f44a6ec0471c90b8e2ce6c942f9",
    archiveBytes: 2654587,
    totalBytes: 2699183,
    png: "01422d5d570f0b3260154588f08a0121382ce56bf15f0239131b3f9228f92442",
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
const outputDir =
  mode === "publish"
    ? await mkdtemp(join(tmpdir(), "product-material-release-"))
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
      "chore/publish-product-material-five-dc46504a",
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
