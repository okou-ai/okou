import { mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { join, dirname } from "node:path";
import { tmpdir } from "node:os";
import {
  generatedKotlinArtifactsRelativeDirectory,
  generatedKotlinBrowserRelativeDirectory,
  generatedKotlinCommonRelativeDirectory,
  generatedKotlinComposerRelativeDirectory,
  generatedKotlinConnectorsRelativeDirectory,
  generatedKotlinMailRelativeDirectory,
  generatedKotlinPushRelativeDirectory,
  generatedKotlinRelativeDirectory,
  generatedKotlinRemoteDevicesRelativeDirectory,
  generatedKotlinSettingsRelativeDirectory,
  generatedKotlinUpdatesRelativeDirectory,
  generatedKotlinWorkflowsRelativeDirectory,
  renderKotlinProductionFiles,
} from "../../kotlin-bindings/generate";
import { runRuntimeApiSchemaCli } from "../command";

const productionFiles = renderKotlinProductionFiles();

let root: string;
beforeEach(async () => {
  root = await mkdtemp(join(tmpdir(), "android-consumption-"));
  for (const [file, source] of productionFiles) {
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
    const modelsPath = `${generatedKotlinRelativeDirectory}/ApiModels.kt`;
    const source = productionFiles.get(modelsPath)!;
    const type = "List<String>";
    const formattedType = "List<\n    String,\n  >";
    expect(source).toContain(type);
    const formattedSource = source.replace(type, formattedType);
    await put(modelsPath, `/* formatting */\n${formattedSource}`);
    expect(await lint()).toBe(0);
    await put(
      modelsPath,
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
    const apiPath = `${generatedKotlinRelativeDirectory}/CanonicalApi.kt`;
    const source = productionFiles.get(apiPath)!;
    await put(
      apiPath,
      source.replace('@GET("/api/org")', '@DELETE("/api/org")'),
    );
    expect(await lint()).toBe(1);
  });

  it.each<[string, string, string]>([
    [
      `${generatedKotlinCommonRelativeDirectory}/CommonModels.kt`,
      'SerialName("ANDROID_UPDATE_REQUIRED")',
      'SerialName("DRIFTED")',
    ],
    [
      `${generatedKotlinArtifactsRelativeDirectory}/ArtifactsApi.kt`,
      '@GET("/api/artifacts/sync")',
      '@POST("/api/artifacts/sync")',
    ],
    [
      `${generatedKotlinBrowserRelativeDirectory}/BrowserApi.kt`,
      '@GET("/api/browser/user-actions/{requestToken}")',
      '@POST("/api/browser/user-actions/{requestToken}")',
    ],
    [
      `${generatedKotlinComposerRelativeDirectory}/ComposerApi.kt`,
      '@PATCH("/api/uploads/voice")',
      '@POST("/api/uploads/voice")',
    ],
    [
      `${generatedKotlinConnectorsRelativeDirectory}/ConnectorsApi.kt`,
      '@GET("/api/connector-catalog/discovery")',
      '@POST("/api/connector-catalog/discovery")',
    ],
    [
      `${generatedKotlinMailRelativeDirectory}/MailApi.kt`,
      '@GET("/api/mail/drafts/{mailDraftId}")',
      '@POST("/api/mail/drafts/{mailDraftId}")',
    ],
    [
      `${generatedKotlinPushRelativeDirectory}/PushApi.kt`,
      '@POST("/api/android-push-registrations")',
      '@PUT("/api/android-push-registrations")',
    ],
    [
      `${generatedKotlinRemoteDevicesRelativeDirectory}/RemoteDevicesApi.kt`,
      '@GET("/api/remote-devices/directory")',
      '@DELETE("/api/remote-devices/directory")',
    ],
    [
      `${generatedKotlinSettingsRelativeDirectory}/SettingsApi.kt`,
      '@GET("/api/user-preferences")',
      '@POST("/api/user-preferences")',
    ],
    [
      `${generatedKotlinSettingsRelativeDirectory}/BuiltInToolCatalog.kt`,
      "enum class ImageToolVendor",
      "enum class DriftedImageToolVendor",
    ],
    [
      `${generatedKotlinUpdatesRelativeDirectory}/UpdatesApi.kt`,
      '@GET("/api/android/updates")',
      '@POST("/api/android/updates")',
    ],
    [
      `${generatedKotlinWorkflowsRelativeDirectory}/WorkflowsApi.kt`,
      '@GET("/api/workflow-automations")',
      '@POST("/api/workflow-automations")',
    ],
  ])(
    "rejects drift in generated domain file %s",
    async (file, target, replacement) => {
      const original = productionFiles.get(file)!;
      expect(original).toContain(target);
      const errors = vi.spyOn(console, "error").mockImplementation(() => {});
      await put(file, original.replace(target, replacement));
      expect(await lint()).toBe(1);
      expect(errors.mock.calls.flat().join("\n")).toContain(file);
    },
  );

  it.each([
    "android/core/api/src/main/kotlin/Extra.kt",
    "android/core/database/src/release/kotlin/Extra.kt",
    "android/core/scripts/src/main/kotlin/Extra.kt",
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
