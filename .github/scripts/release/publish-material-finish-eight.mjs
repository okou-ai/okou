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

const source = "1b420f7c1543535e68e0f1beb98b2ea47c015b73";
const pins = [
  {
    slug: "liquid-metal",
    ref: "ref-cuff.png",
    storageId: "b52d3620-4f58-4a94-aa77-2cd5a286f278",
    sha256: "8a1343e516b0764db8629bd6ef2e52ace400cf16ae081565147ff7075bd08a1d",
    versionId:
      "4744cc9b4914268746e89e4dc054e679e2b17c77e07995307fdf74a6aeb99c1c",
    archiveBytes: 1712882,
    totalBytes: 1874121,
    png: "5971d96319364af8e97a1eca7f00999a28484ef31aea6cf05db1649bc48f856d",
  },
  {
    slug: "anodized-aluminium",
    ref: "ref-music-player.png",
    storageId: "f975f58b-4765-4b1e-9d33-b642876b6bb4",
    sha256: "e60a1923995a170eb1df2bb7209c16587e09ebaa40bc7995b702c8709c270b14",
    versionId:
      "936b8cc2d22426892c5928a8f95ee3e92595ada9d8d61c8479478bc746bc804b",
    archiveBytes: 2407436,
    totalBytes: 2481681,
    png: "5685f5983423d4fd66783fbc8ab68a6f2cf6c6a8f22bbd5fbdfb93e38ca8cd32",
  },
  {
    slug: "brushed-metal",
    ref: "ref-wristwatch.png",
    storageId: "45d14204-8982-4887-a1c7-6a905202e9fd",
    sha256: "fcfc2b4289acdd5c79be24d94aa73ad42ee6e045c2d9e6e8b47c725a4158e889",
    versionId:
      "86176f6cddd45991f99436866a53f17130a4911ef44b5fae6de75050ca693c72",
    archiveBytes: 2605876,
    totalBytes: 2700200,
    png: "32d317f9c2ae6e3c1a97950a3ded53b22aee56a5c0db271af284fd12d0884614",
  },
  {
    slug: "glazed-ceramic",
    ref: "ref-teapot.png",
    storageId: "309e6f51-e64b-4d06-a307-cd9d6e2eff1b",
    sha256: "0ebac8dd8d1c7d6e26737598afe355708f836a8972aa08d080fc4a13cc879108",
    versionId:
      "8c2c19a049e091bf7e45b8546908b62277f882c1de4e1bc8e8743705047baad3",
    archiveBytes: 2334477,
    totalBytes: 2442655,
    png: "6b2398a51a18fbbd84e6efc1c19329060f09ad6a93231c13a85c50020e6f854c",
  },
  {
    slug: "translucent-resin",
    ref: "ref-gamepad.png",
    storageId: "c79e5082-cb42-49ed-b0d3-ba4b5d7fb905",
    sha256: "e36c8bedcc234dbcce82e07a14d5fa8cc3a9226488788eb4514c6b8a8d6891bb",
    versionId:
      "5c8e4960c0fe56af86904b08eb719b25cfc97033bae10af081fed6ee8aa29f6b",
    archiveBytes: 1620509,
    totalBytes: 1797710,
    png: "867815cdf0e92d10449c930cd79e5244de053bc76a85ef49910ce67e73188b8a",
  },
  {
    slug: "fluted-glass",
    ref: "ref-fragrance.png",
    storageId: "f1f78720-87ce-49e0-b57f-cc3d42a0f53e",
    sha256: "6b57c40828637eeb6162b6964ac4a06955e9cafa6e36cc8a067a0a9888663300",
    versionId:
      "036f2c003b8d26344a37d1670055d5d736d4c9a56bb7db23b10c153eeb72993b",
    archiveBytes: 2025910,
    totalBytes: 2148720,
    png: "d3d1517f69718779428a30edece9470ff4a2a4a585153e761e64c0edf50988c2",
  },
  {
    slug: "soft-textile",
    ref: "ref-armchair.png",
    storageId: "8336e711-f29f-432a-9119-4e2f4bf4658a",
    sha256: "186aee7350710bec269e8f4b876e0ecd9d8b037d52d213e49a6fda083c6dcfe5",
    versionId:
      "be97fd0ab8d3b3f72ae56d1c426dbe34330b9f0ba6886774e64848c111a70f81",
    archiveBytes: 2052379,
    totalBytes: 2233337,
    png: "9ef30e1f32d91313ff7da930a4600525280b80180e8a723775021a2d47c57993",
  },
  {
    slug: "carbon-fiber",
    ref: "ref-helmet.png",
    storageId: "ce8c782d-9bdf-4ad8-a750-5e8ce484ae99",
    sha256: "01a417601701c05298f8c881e77ac4a66631862bfd572be9e967f118b3136fbf",
    versionId:
      "eff8b92dfdffd82c73a1c25bed6f8e09fb1ca952e53ae7ad0f1f4547f753603f",
    archiveBytes: 2149361,
    totalBytes: 2281021,
    png: "d91850b01c9ef6b3814315dfae8c266914f047d13dbad020c6d9bf02bd33c5c3",
  },
];
const [, , mode, checkout] = process.argv;
assert.ok(["verify", "publish"].includes(mode));
assert.equal(pins.length, 8);
assert.equal(new Set(pins.map((p) => p.slug)).size, 8);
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
      "chore/publish-material-finish-eight-1b420f7c",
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
