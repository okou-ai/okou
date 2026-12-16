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

const source = "246a8c84dc2f136dde7ace266915f901b8b20dff";
const pins = [
  {
    slug: "swiss-modernism-poster",
    ref: "ref-alpine-express.png",
    storageId: "8276ee2f-46ef-426c-b448-43505d749d50",
    sha256: "6f880f5522ae19ff147b42d9964e6e4e193d46f9308d0aaba4a1229ce93c6cc2",
    versionId:
      "fa4261ce0de945767e4f699f6d249a1d2fe0f99aa8e10ca561e72d51600fd9c8",
    archiveBytes: 3816581,
    totalBytes: 3816061,
  },
  {
    slug: "bauhaus-poster",
    ref: "ref-full-sail.png",
    storageId: "9ba58af2-a7d2-4908-bcac-bb8a5d2c58cd",
    sha256: "78237a91e5d9b787977ffd014e42659aff3930e19b3e8543f5678d61b7b3d580",
    versionId:
      "1f2f7cbcd671ec74d4df0f31184d7e9fed377a57057b3c61e5254036c5301cd0",
    archiveBytes: 3008795,
    totalBytes: 3008337,
  },
  {
    slug: "brutalist-design-poster",
    ref: "ref-defy-gravity.png",
    storageId: "0a50e751-9257-4854-a600-b91efba5da2d",
    sha256: "a7e7dc40afae9d3e38791c2f183ae059cdf63b5df7fb75f405573bd3aebde5c2",
    versionId:
      "99c1458755e7da1fd6fa33946e7ef27b258fdc4084837f82691dd4008c46d64a",
    archiveBytes: 3658832,
    totalBytes: 3658336,
  },
  {
    slug: "risograph-poster",
    ref: "ref-lost-in-sound.png",
    storageId: "f3a81498-159d-46a0-a8d2-8279210139d1",
    sha256: "209415a8bc8b2c818ec250d6c8ff6f041d88fbfbbfede7896a7967fbf4b7b45c",
    versionId:
      "0d7c8efa88c1fea0a2afc405ceff1a3d6462babb11f026d877af328b22d61295",
    archiveBytes: 5388461,
    totalBytes: 5387627,
  },
  {
    slug: "art-deco-poster",
    ref: "ref-ocean-queen.png",
    storageId: "ec65cab1-6854-4109-9f1d-c542cf52bd14",
    sha256: "9a7b44c329b80ce659aaaeeb6e51c3c7f25eda1e614fedf2d6c87155f8cae658",
    versionId:
      "ac1db9de9fc0851a7b9b890a253ee07d5fa50fd41e260db818fdecc4d99d0fa4",
    archiveBytes: 2849087,
    totalBytes: 2848669,
  },
  {
    slug: "mid-century-modern-poster",
    ref: "ref-the-good-life.png",
    storageId: "f7004b02-0d6d-4ebd-a9bd-32d1e87ce2e3",
    sha256: "b977a7238e6c91a0ac8606ad1163e244bdfe7af4533f5ed2bfc6ed86ddca7e0a",
    versionId:
      "459488a6782530f1264d4faf6d4789079c30c547646ae80adc800e33c1ac5853",
    archiveBytes: 3629757,
    totalBytes: 3629203,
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
const outputDir = await mkdtemp(join(tmpdir(), "poster-release-"));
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
  assert.equal(png.readUInt32BE(16), 1440);
  assert.equal(png.readUInt32BE(20), 1920);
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
      "chore/publish-six-posters-246a8c84",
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
    phase = "transactional registration of six archives";
    await sql.begin(async (tx) => {
      await db.registerPublication(tx, releases, state, { archiveOnly: true });
    });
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
