import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { join, dirname } from "node:path";
import { tmpdir } from "node:os";
import {
  renderKotlinFiles,
  renderKotlinProductionFiles,
  generatedKotlinRelativeDirectory,
} from "../../kotlin-bindings/generate";
import { runRuntimeApiSchemaCli } from "../command";

let root: string;
beforeEach(async () => {
  root = await mkdtemp(join(tmpdir(), "android-consumption-"));
  for (const [file, source] of renderKotlinProductionFiles()) {
    await put(file, source);
  }
});
afterEach(async () => {
  vi.restoreAllMocks();
  await rm(root, { recursive: true, force: true });
});
async function put(file: string, source: string) {
  const path = join(root, file);
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, source);
}
function lint() {
  return runRuntimeApiSchemaCli(["lint-android-consumption", "--root", root]);
}

describe("Android generated consumption CLI", () => {
  it("accepts formatting/comments but rejects stale generated response types", async () => {
    expect(await lint()).toBe(0);
    const source = renderKotlinFiles().get("ApiModels.kt")!;
    const type = "List<String>";
    const formattedType = "List<\n    String,\n  >";
    expect(source).toContain(type);
    const formattedSource = source.replace(type, formattedType);
    await put(
      `${generatedKotlinRelativeDirectory}/ApiModels.kt`,
      `/* formatting */\n${formattedSource}`,
    );
    expect(await lint()).toBe(0);
    await put(
      `${generatedKotlinRelativeDirectory}/ApiModels.kt`,
      formattedSource.replace(formattedType, "List<\n    Boolean,\n  >"),
    );
    expect(await lint()).toBe(1);
  });

  it.each([
    'import retrofit2.http.GET as Fetch\ninterface Extra { @Fetch("/api/unknown") suspend fun get(): String }',
    'interface Extra { @retrofit2.http.DELETE("/api/org") suspend fun delete(): String }',
    'val path = "/api/unregistered"',
  ])(
    "rejects uninventoried methods/paths including aliases and qualified annotations",
    async (source) => {
      const errors = vi.spyOn(console, "error").mockImplementation(() => {});
      await put("android/app/src/main/kotlin/Extra.kt", source);
      expect(await lint()).toBe(1);
      expect(errors.mock.calls.flat().join("\n")).toContain(
        "android/app/src/main/kotlin/Extra.kt,line=1",
      );
    },
  );

  it("rejects route drift even when the path already belongs to another method", async () => {
    const source = renderKotlinFiles().get("CanonicalApi.kt")!;
    await put(
      `${generatedKotlinRelativeDirectory}/CanonicalApi.kt`,
      source.replace('@GET("/api/org")', '@DELETE("/api/org")'),
    );
    expect(await lint()).toBe(1);
  });

  it.each([
    "android/core/api/src/main/kotlin/Extra.kt",
    "android/core/database/src/release/kotlin/Extra.kt",
    "android/core/design/src/main/kotlin/Extra.kt",
  ])(
    "rejects uninventoried methods/paths in nested Android module %s",
    async (file) => {
      const errors = vi.spyOn(console, "error").mockImplementation(() => {});
      await put(
        file,
        'import retrofit2.http.GET\ninterface Extra { @GET("/api/unregistered") suspend fun get(): String }',
      );
      expect(await lint()).toBe(1);
      expect(errors.mock.calls.flat().join("\n")).toContain(`${file},line=1`);
    },
  );

  it.each(["test", "sharedTest", "testFixtures", "src"])(
    "checks production packages named %s instead of confusing them with test source sets or module roots",
    async (name) => {
      await put(
        `android/app/src/main/kotlin/ai/okou/android/${name}/Connection.kt`,
        'import retrofit2.http.GET\ninterface Extra { @GET("/api/unregistered") suspend fun get(): String }',
      );
      expect(await lint()).toBe(1);
    },
  );

  it("does not interpret comments, nested test fixtures, or build outputs as production API consumers", async () => {
    await put(
      "android/app/src/main/kotlin/Comment.kt",
      '/* outer /* retrofit2.http.GET */ comment */\n// val path = "/api/ignored"',
    );
    await put(
      "android/app/src/test/kotlin/Fixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/app/src/sharedTest/kotlin/ApiFixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/core/api/src/test/kotlin/Fixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/core/api/src/androidTest/kotlin/Fixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/core/api/src/sharedTest/kotlin/ApiFixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/core/api/src/testFixtures/kotlin/ApiFixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/feature/connectors/src/testFixtures/kotlin/ConnectorApiFixture.kt",
      'val path = "/api/fixture"',
    );
    await put(
      "android/design/src/main/kotlin/SpecExample.kt",
      'val path = "/api/spec-example"',
    );
    await put(
      "android/scripts/src/main/kotlin/ToolExample.kt",
      'val path = "/api/tool-example"',
    );
    await put(
      "android/core/api/build/generated/src/main/kotlin/Generated.kt",
      'val path = "/api/generated"',
    );
    expect(await lint()).toBe(0);
  });
});
