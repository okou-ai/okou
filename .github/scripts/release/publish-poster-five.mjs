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

const source = "17ce4505ee4e9a75c1991a28f4d1aab17a60c239";
const pins = [
  {
    slug: "ukiyo-e-poster",
    ref: "ref-red-sail.png",
    storageId: "4f5ab90f-18c6-45bd-9e36-e696998a3fce",
    sha256: "c38234d44d152538c68f82b2a94a626b3b6077a0d3dbf8d1af0869db8e56138f",
    versionId:
      "ef3b18ef96d4b6af9ecf8161f8f6c4b6351a14089ff90f825744667d415af002",
    archiveBytes: 3402911,
    totalBytes: 3472073,
    png: "845170c146da5405f117e66a3dc378a3f07e403f49fcc92acb5b3bf8875388a2",
  },
  {
    slug: "surrealism-poster",
    ref: "ref-elsewhere.png",
    storageId: "64d3bd4f-0b0d-4942-b6cd-7c903f5b3f59",
    sha256: "6301e3ca6bc820f2024d7c8d7f611989cd9962b75a16b447e1445eb822640ae6",
    versionId:
      "3afa97ba991d65483c82e9cb74cfa983c8517776c0f56e943bf40e4b1727093b",
    archiveBytes: 2430465,
    totalBytes: 2504616,
    png: "c8ef825eaa3d1c9beb7d42b4919a56682b1084eb51ca480e780e7dcedfed0baa",
  },
  {
    slug: "dark-gothic-poster",
    ref: "ref-nocturne.png",
    storageId: "aab74844-35e2-46d5-95bb-164c9053b37c",
    sha256: "33592e61cefe15c46246f24de07d98b7ded87fc15085cfd5ea7c811d740e4bd3",
    versionId:
      "2528fb2727dd889c180dc409e98ac4b47f2d532ee4c73f2bf6e290f9040d64b0",
    archiveBytes: 2445112,
    totalBytes: 2517916,
    png: "ca331962c3c38b937d2a2268b95c818072922d26ed89e3a0d132b045c8d5169f",
  },
  {
    slug: "kinetic-type-poster",
    ref: "ref-speed.png",
    storageId: "de842765-db6c-41f3-aeff-6daf6cf68839",
    sha256: "04135fbbca7f5da3e415ae7c3c19ba2fa9b7f2a3dc00eb830a08fe4e26f74734",
    versionId:
      "553c48664299f5d9e59ec55e1bc2e04de2a897facff8f4df4055ed2623177334",
    archiveBytes: 1504923,
    totalBytes: 1664434,
    png: "fcec82a7626dcbc3734fe760cb0612f6a304502e0464e14886076a4ea62a6bb1",
  },
  {
    slug: "cyanotype-poster",
    ref: "ref-fern-studies.png",
    storageId: "9c373a5c-96a3-4739-9de6-d05513621bb7",
    sha256: "7a527e4addbb30be8ec7318e1b169940fbe530ac4050775e25d11d58058fac94",
    versionId:
      "d5c14ca2a0e9d616229c789e79ef134b8d67fcc18c273185faad088b4341c1c7",
    archiveBytes: 3007586,
    totalBytes: 3041083,
    png: "dbfc898c108fd7656172b3314529ca1510d3c85156e750570906aee07a0c209e",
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
    ? await mkdtemp(join(tmpdir(), "poster-release-"))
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
    md.includes("name: " + slug + "\n") && md.includes("](" + ref + ")"),
  );
  const png = await readFile(join(checkout, folder, ref));
  assert.equal(sha256(png), pngHash);
  assert.equal(png.readUInt32BE(16), 1086);
  assert.equal(png.readUInt32BE(20), 1448);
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
      "chore/publish-poster-five-17ce4505",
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
