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

const source = "5beaa49175013b9f0a5e4d3e77947ccee04e1918";
const pins = [
  {
    slug: "point-cloud",
    ref: "ref-sailboat.png",
    storageId: "78475162-cab5-4074-a1e8-fdba08080077",
    sha256: "1ddd55b2bf6d07ac46b8174c40365f5869c26f53a9e51c36f95fe0ca54e49e14",
    versionId:
      "1881f7a14a1c4f8493dd300831aa7bbd6577e8d3da1a14bb0ba59f2024046f84",
    archiveBytes: 1648323,
    totalBytes: 1795832,
    png: "2a6e7cd3b4a9bb84bc3d48345e2e3fec1b4df84b6fcc84e397618504834cd2a4",
  },
  {
    slug: "clay-render",
    ref: "ref-coupe.png",
    storageId: "92251172-f3d2-4bc9-8db7-bf7bf41b13d0",
    sha256: "e2849c4f1168cbd0b2d62b593c99bfad230cb440887aefbe341a2826710b792a",
    versionId:
      "402126a8c56143bf69bf3cbe1ed574242780d31a186f847e69b3118b51062b05",
    archiveBytes: 1762626,
    totalBytes: 1930404,
    png: "f37a514fc0bfc58889d21e0987738bf9fc728b0316d7a0ea978abd5795daba3f",
  },
  {
    slug: "x-ray-view",
    ref: "ref-film-camera.png",
    storageId: "e291dc9a-a366-4f10-8797-d42c291a6a18",
    sha256: "e89c1b833549ceda584ec014302e9869bcb2376440afb073b4f75168150699e1",
    versionId:
      "5b5f9c43119a0b58698086661334076a6e16c3ce663915c0be822f718306ea7b",
    archiveBytes: 2520863,
    totalBytes: 2608429,
    png: "a16ab91d45c89ffab6035bf86dd7fc7fcaa1a11d30182e55d0f3c6e14bdebb78",
  },
  {
    slug: "parametric-design",
    ref: "ref-pavilion.png",
    storageId: "5d033681-7bfb-4f08-a0d5-560f17748fbc",
    sha256: "4eeb0d675e8bcc7add425cf20edce0e40cc6ebe7c373a9ef24ee881d6973c52e",
    versionId:
      "fefa3cbe26be0b13d4f1595de281aa6c10198dae38ae7f518f957dc08becd6a5",
    archiveBytes: 2341280,
    totalBytes: 2420610,
    png: "dbc02cc5583d580131453e504a1c6b3e6929e128993e802afaaa20efcc780160",
  },
  {
    slug: "low-poly",
    ref: "ref-fox.png",
    storageId: "3d3c4d35-8cdb-43a3-9133-41bbe624a055",
    sha256: "f4b0010800b1d274004f187d810b23fe2e1b85d6cbcecda912a62f5c6c88c929",
    versionId:
      "b13601b81ee0272423a40575479081565bbdc14451bbc4e5e81dff5d72132796",
    archiveBytes: 1529225,
    totalBytes: 1722603,
    png: "42f343d9f5a787fe7674818588a8c82d6631b9c74f189a26f3bdd8cadbd03dfc",
  },
  {
    slug: "voxel-art",
    ref: "ref-island.png",
    storageId: "dd95fbcb-9efd-4df6-b654-de27a91ac9f1",
    sha256: "3f8fce5ce04c55df4943df2dc07d0c3d168da162b0da5978dea2878e4892dcac",
    versionId:
      "1a5d4046dd5b0164537cdfe604878c3a6f184f27eb79a83fb04c2528136df45f",
    archiveBytes: 2047345,
    totalBytes: 2123894,
    png: "5f63e4e372a689c719ce23b12344c61b8f705ed40eae7173ff294234cfe8b5f1",
  },
  {
    slug: "topographic-map",
    ref: "ref-alpine-lake.png",
    storageId: "bfb8e270-2534-4129-a6ef-266ed7448c3e",
    sha256: "fe6bd2b9dc44ce5d12aa208f6b14fb0d301b3a0dd8702c7ef69038dd57f01a73",
    versionId:
      "7b574c0aa5891384a5abe2d6c9728fd2bf00fa1accb31b281d221ada62b22006",
    archiveBytes: 4359261,
    totalBytes: 4532586,
    png: "fa3befe7f2ee708b90c906a87d2bc7d925d7b2983afa2acbd6a0d2d758a5aea9",
  },
];

const [, , mode, checkout] = process.argv;
assert.ok(["verify", "publish"].includes(mode));
assert.equal(pins.length, 7);
assert.equal(new Set(pins.map((p) => p.slug)).size, 7);
const git = (...args) =>
  execFileSync("git", ["-C", checkout, ...args], {
    maxBuffer: 12 * 1024 * 1024,
  });
assert.equal(git("rev-parse", "HEAD").toString().trim(), source);
const outputDir =
  mode === "publish"
    ? await mkdtemp(join(tmpdir(), "3d-technical-release-"))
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
    md.includes("name: " + slug + "\n") && md.includes("](./" + ref + ")"),
  );
  const png = await readFile(join(checkout, folder, ref));
  assert.equal(sha256(png), pngHash);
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
      "chore/3d-technical-seven-archives",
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
