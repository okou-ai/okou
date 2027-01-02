import {
  array,
  object,
  string,
  union,
  number,
  tuple,
  enum as zEnum,
} from "zod";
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
  renderKotlinDomainFiles,
  renderKotlinFiles,
  renderKotlinProductionFiles,
  renderKotlinTypes,
} from "../generate";
import { mailContract } from "../../contracts/mail";
import { androidPushRegistrationsContract } from "../../contracts/android-push-registrations";
import { remoteDevicesContract } from "../../contracts/remote-devices";

describe("selected Kotlin wire generation", () => {
  it("keeps a nullable reflection inside a non-null Retrofit response", () => {
    const files = renderKotlinFiles();
    expect(files.get("CanonicalApi.kt")).toContain(
      "Response<ForYouReflection>",
    );
    expect(files.get("ApiModels.kt")).toContain(
      "value class ForYouReflection(val value: ForYouReflectionValue?)",
    );
  });

  it("retains explicitly raw envelopes as JSON values inside typed responses", () => {
    const row = object({ id: string(), payload: object({ text: string() }) });
    const source = renderKotlinTypes([
      {
        name: "Page",
        direction: "output",
        schema: object({ rows: array(row), cursor: string() }),
      },
      {
        name: "RawRow",
        direction: "output",
        schema: row,
        representation: "raw-object",
      },
    ]);
    expect(source).toContain("val `rows`: List<Map<String, JsonElement>>");
    expect(source).toContain("val `cursor`: String");
    expect(source).toContain("typealias RawRow = Map<String, JsonElement>");
  });

  it("preserves fixed tuple position types", () => {
    const source = renderKotlinTypes([
      {
        name: "Cursor",
        direction: "input",
        schema: tuple([string(), number().int()]),
      },
    ]);
    expect(source).toContain("val item1: String");
    expect(source).toContain("val item2: Long");
  });

  it("preserves required nullable values, optional input fields and wire enums", () => {
    const source = renderKotlinTypes([
      {
        name: "Fixture",
        direction: "output",
        schema: object({
          timezone: string().nullable(),
          name: string().optional(),
          locale: zEnum(["en-US", "zh-Hant"]),
        }),
      },
    ]);
    expect(source).toContain("val `timezone`: String?,");
    expect(source).toContain("val `name`: String? = null");
    expect(source).toContain('@SerialName("zh-Hant")');
    expect(source).toContain("enum class FixtureLocale");
  });

  it("fails on unrepresented unions instead of silently weakening a reader", () => {
    expect(() => {
      return renderKotlinTypes([
        {
          name: "Fixture",
          direction: "output",
          schema: object({ value: union([string(), number()]) }),
        },
      ]);
    }).toThrow(/unsupported.*union/u);
  });

  it("represents a consumed empty request body as a serializable singleton", () => {
    const files = renderKotlinFiles();
    expect(files.get("ApiModels.kt")).toContain(
      "@Serializable\ndata object MarkAllReadRequest",
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      '@POST("/api/chat-thread-unreads/mark-read")',
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      "@Body body: MarkAllReadRequest",
    );
  });

  it("binds the selected bootstrap methods to generated DTOs", () => {
    const files = renderKotlinFiles();
    expect(files.get("CanonicalApi.kt")).toContain('@GET("/api/org")');
    expect(files.get("CanonicalApi.kt")).toContain(
      '@GET("/api/realtime/token")',
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      "suspend fun `realtimeJwt`(",
    );
    expect(files.get("ApiModels.kt")).toContain("data class RealtimeJwt(");
    expect(files.get("CanonicalApi.kt")).toContain(
      '@POST("/api/user-preferences/initialize")',
    );
    expect(files.get("CanonicalApi.kt")).toContain(
      "@Body body: InitializePreferencesRequest",
    );
    expect(files.get("ApiHeaders.kt")).toContain('CLIENT_TYPE = "Android"');
    expect(files.get("ApiHeaders.kt")).toContain(
      'CHAT_UPLOADED_FILE_PATH = "/api/web/file-url"',
    );
    expect(files.get("ApiHeaders.kt")).toContain(
      'DESKTOP_DMG_PATH = "/api/desktop/updates/stable/darwin/arm64/dmg"',
    );
    expect(files.get("ApiModels.kt")).toContain(
      'SerialName("ANDROID_UPDATE_REQUIRED")',
    );
  });

  it("uses a body-capable Retrofit annotation only for a DELETE with a request body", () => {
    const files = renderKotlinFiles();
    const api = files.get("CanonicalApi.kt");
    expect(api).toContain("import retrofit2.http.HTTP");
    expect(api).toContain(
      '@HTTP(method = "DELETE", path = "/api/projects/{id}", hasBody = true)',
    );
    expect(api).toContain("@Body body: DeleteProjectRequest");
    expect(api).toContain('@DELETE("/api/chat-threads/{id}")');
  });

  it("keeps mixed success bodies status-discriminated and checks the 202 type", () => {
    const files = renderKotlinFiles();
    expect(files.get("CanonicalApi.kt")).toContain(
      '@POST("/api/mail/drafts/{mailDraftId}/send-reviewed")',
    );
    expect(files.get("CanonicalApi.kt")).toContain("): Response<JsonObject>");
    expect(files.get("ApiModels.kt")).toContain("data class GmailApproval(");
    expect(() => {
      return renderKotlinFiles({
        routes: [
          {
            name: "invalidApproval",
            request: "ReviewedSendRequest",
            response: "MailDraftResponse",
            alternateResponse: { status: 202, type: "MailDraftResponse" },
            route: mailContract.sendReviewedDraft,
          },
        ],
      });
    }).toThrow(/expected a canonical 202 response DTO/u);
  });

  it("emits streaming Call<ResponseBody> bindings for binary and NDJSON GET routes and rejects mismatches", () => {
    const files = renderKotlinFiles();
    const api = files.get("CanonicalApi.kt");
    expect(api).toContain("import okhttp3.ResponseBody");
    expect(api).toContain("import retrofit2.Call");
    expect(api).toContain("import retrofit2.http.Headers");
    expect(api).toContain("import retrofit2.http.Streaming");
    expect(api).toContain(
      '@Streaming\n    @GET("/api/mail/drafts/{mailDraftId}/attachments/{partId}")\n    fun `mailDraftPart`(',
    );
    expect(api).toContain(
      '@Streaming\n    @Headers("Accept: application/x-ndjson")\n    @GET("/api/mail/batches/{batchId}/review")\n    fun `reviewMailDraftBatch`(',
    );
    expect(api).toContain("): Call<ResponseBody>");
    const models = files.get("ApiModels.kt");
    expect(models).toContain("data class MailReviewDraft(");
    expect(models).toContain("data class MailReviewItem(");
    expect(() => {
      return renderKotlinFiles({
        types: [],
        routes: [
          {
            name: "badBinary",
            response: "Unit",
            route: mailContract.getAttachment,
          },
        ],
      });
    }).toThrow(/DTO binding does not match/u);
    expect(() => {
      return renderKotlinFiles({
        types: [],
        routes: [
          {
            name: "badNdjson",
            response: "Unit",
            route: mailContract.reviewBatch,
          },
        ],
      });
    }).toThrow(/DTO binding does not match/u);
  });

  it("emits ImageToolVendor metadata for built-in image models", () => {
    const files = renderKotlinProductionFiles();
    const catalog = files.get(
      `${generatedKotlinSettingsRelativeDirectory}/BuiltInToolCatalog.kt`,
    );
    expect(catalog).toBeDefined();
    expect(catalog).toContain("package ai.okou.android.api.generated.settings");
    expect(catalog).toContain("\nenum class ImageToolVendor {");
    for (const vendor of [
      "OPEN_AI",
      "GOOGLE",
      "BYTE_DANCE",
      "RECRAFT",
      "ALIBABA",
      "BLACK_FOREST_LABS",
    ]) {
      expect(catalog).toContain(`    ${vendor},`);
    }
    expect(catalog).toContain("val vendor: ImageToolVendor?,");
    expect(catalog).toContain(
      'ImageToolOption("openai/gpt-image-2.6-sunburst", "GPT Image 2.6 Sunburst", "\\$\\$\\$", true, true, ImageToolVendor.OPEN_AI),',
    );
    expect(catalog).toContain(
      'ImageToolOption("google/gemini-nano-banana-3", "Nano Banana 3", "\\$\\$", false, true, ImageToolVendor.GOOGLE),',
    );
    expect(catalog).toContain(
      'ImageToolOption("bytedance-seed/seedream-5-5", "Seedream 5.5", "\\$\\$", false, true, ImageToolVendor.BYTE_DANCE),',
    );
    expect(catalog).toContain(
      'ImageToolOption("recraft/recraft-v4.1-vector", "Recraft V4.1 Vector", "\\$\\$\\$", true, true, ImageToolVendor.RECRAFT),',
    );
    expect(catalog).toContain(
      'ImageToolOption("alibaba/qwen-image-3.5", "Qwen Image 3.5", "\\$", false, true, ImageToolVendor.ALIBABA),',
    );
    expect(catalog).toContain(
      'ImageToolOption("black-forest-labs/flux-3-1-image", "FLUX 3.1 Image", "\\$\\$", false, true, ImageToolVendor.BLACK_FOREST_LABS),',
    );
    expect(catalog).toContain(
      'ImageToolOption("fal-ai/flux-pro/v1.1", "Flux Pro v1.1", "\\$\\$\\$", true, true, ImageToolVendor.BLACK_FOREST_LABS),',
    );
    expect(catalog).toContain(
      'ImageToolOption("ideogram/v4", "Ideogram 4", "\\$", false, false, null),',
    );
    expect(catalog).toContain(
      'ImageToolOption("krea/krea-2-large", "Krea 2 Large", "\\$\\$\\$", true, false, null),',
    );
  });

  it("splits production Kotlin bindings by domain without duplication", () => {
    const files = renderKotlinProductionFiles();
    const commonModels = files.get(
      `${generatedKotlinCommonRelativeDirectory}/CommonModels.kt`,
    )!;
    const commonHeaders = files.get(
      `${generatedKotlinCommonRelativeDirectory}/ApiHeaders.kt`,
    )!;
    const artifactsApi = files.get(
      `${generatedKotlinArtifactsRelativeDirectory}/ArtifactsApi.kt`,
    )!;
    const artifactsModels = files.get(
      `${generatedKotlinArtifactsRelativeDirectory}/ArtifactsModels.kt`,
    )!;
    const browserApi = files.get(
      `${generatedKotlinBrowserRelativeDirectory}/BrowserApi.kt`,
    )!;
    const browserModels = files.get(
      `${generatedKotlinBrowserRelativeDirectory}/BrowserModels.kt`,
    )!;
    const composerApi = files.get(
      `${generatedKotlinComposerRelativeDirectory}/ComposerApi.kt`,
    )!;
    const composerModels = files.get(
      `${generatedKotlinComposerRelativeDirectory}/ComposerModels.kt`,
    )!;
    const connectorsApi = files.get(
      `${generatedKotlinConnectorsRelativeDirectory}/ConnectorsApi.kt`,
    )!;
    const connectorsModels = files.get(
      `${generatedKotlinConnectorsRelativeDirectory}/ConnectorsModels.kt`,
    )!;
    const mailApi = files.get(
      `${generatedKotlinMailRelativeDirectory}/MailApi.kt`,
    )!;
    const mailModels = files.get(
      `${generatedKotlinMailRelativeDirectory}/MailModels.kt`,
    )!;
    const pushApi = files.get(
      `${generatedKotlinPushRelativeDirectory}/PushApi.kt`,
    )!;
    const pushModels = files.get(
      `${generatedKotlinPushRelativeDirectory}/PushModels.kt`,
    )!;
    const remoteApi = files.get(
      `${generatedKotlinRemoteDevicesRelativeDirectory}/RemoteDevicesApi.kt`,
    )!;
    const remoteModels = files.get(
      `${generatedKotlinRemoteDevicesRelativeDirectory}/RemoteDevicesModels.kt`,
    )!;
    const settingsApi = files.get(
      `${generatedKotlinSettingsRelativeDirectory}/SettingsApi.kt`,
    )!;
    const settingsModels = files.get(
      `${generatedKotlinSettingsRelativeDirectory}/SettingsModels.kt`,
    )!;
    const updatesApi = files.get(
      `${generatedKotlinUpdatesRelativeDirectory}/UpdatesApi.kt`,
    )!;
    const updatesModels = files.get(
      `${generatedKotlinUpdatesRelativeDirectory}/UpdatesModels.kt`,
    )!;
    const workflowsApi = files.get(
      `${generatedKotlinWorkflowsRelativeDirectory}/WorkflowsApi.kt`,
    )!;
    const workflowsModels = files.get(
      `${generatedKotlinWorkflowsRelativeDirectory}/WorkflowsModels.kt`,
    )!;
    const coreApi = files.get(
      `${generatedKotlinRelativeDirectory}/CanonicalApi.kt`,
    )!;
    const coreModels = files.get(
      `${generatedKotlinRelativeDirectory}/ApiModels.kt`,
    )!;

    expect(commonHeaders).toContain("package ai.okou.android.api.generated");
    expect(commonHeaders).toContain('CLIENT_TYPE = "Android"');

    expect(commonModels).toContain("data class ApiError(");
    expect(commonModels).toContain("data class AndroidUpgradeRequired(");
    expect(commonModels).toContain("data class SessionOutputDelta(");
    expect(commonModels).toContain("data object CanonicalTrue");
    expect(commonModels).toContain("sealed interface CanonicalOptional<out T>");

    expect(artifactsApi).toContain(
      "package ai.okou.android.api.generated.artifacts",
    );
    expect(artifactsApi).toContain("interface ArtifactsApi {");
    expect(artifactsApi).toContain('@GET("/api/artifacts/sync")');
    expect(artifactsApi).toContain(
      '@GET("/api/artifact-references/{reference}/download")',
    );
    expect(artifactsApi).toContain(
      '@GET("/api/host/sites/{publicSlug}/preview")',
    );
    expect(artifactsApi).toContain(
      '@PATCH("/api/artifacts/{artifactId}/visibility")',
    );
    expect(artifactsModels).toContain(
      "package ai.okou.android.api.generated.artifacts",
    );
    expect(artifactsModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(artifactsModels).toContain("sealed interface ArtifactDownload");
    expect(artifactsModels).toContain("data class ArtifactSyncPage(");
    expect(artifactsModels).not.toContain("data object CanonicalTrue");

    expect(browserApi).toContain(
      "package ai.okou.android.api.generated.browser",
    );
    expect(browserApi).toContain("interface BrowserApi {");
    expect(browserApi).toContain(
      '@GET("/api/browser/user-actions/{requestToken}")',
    );
    expect(browserApi).toContain(
      '@POST("/api/browser/user-actions/{requestToken}/preflight")',
    );
    expect(browserApi).toContain(
      '@POST("/api/browser/user-actions/{requestToken}/files/prepare")',
    );
    expect(browserApi).toContain(
      '@POST("/api/browser/user-actions/{requestToken}/apply")',
    );
    expect(browserApi).toContain(
      '@POST("/api/browser/user-actions/{requestToken}/cancel")',
    );
    expect(browserApi).toContain(
      '@GET("/api/chat-threads/{threadId}/browser")',
    );
    expect(browserModels).toContain(
      "package ai.okou.android.api.generated.browser",
    );
    expect(browserModels).toContain("data class BrowserUserActionResponse(");
    expect(browserModels).toContain(
      "data class BrowserUserActionApplyRequest(",
    );
    expect(browserModels).toContain("data class BrowserSessionResponse(");
    expect(browserModels).toContain("data class BrowserSessionQuery(");
    expect(browserModels).not.toContain("data object CanonicalTrue");

    expect(composerApi).toContain("interface ComposerApi {");
    expect(composerApi).toContain('@PATCH("/api/uploads/voice")');
    expect(composerApi).toContain('@POST("/api/uploads/prepare")');
    expect(composerApi).toContain('@POST("/api/uploads/complete")');
    expect(composerApi).toContain('@POST("/api/uploads/multipart/complete")');
    expect(composerApi).toContain('@POST("/api/uploads/multipart/abort")');
    expect(composerModels).toContain("data class VoicePacketRequest(");
    expect(composerModels).toContain(
      "sealed interface PrepareChatUploadResult",
    );
    expect(composerModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(coreApi).not.toContain("/api/uploads/");
    expect(coreModels).not.toContain("VoicePacketRequest");
    expect(coreModels).not.toContain("PrepareChatUploadResult");

    expect(connectorsApi).toContain(
      "package ai.okou.android.api.generated.connectors",
    );
    expect(connectorsApi).toContain("interface ConnectorsApi {");
    expect(connectorsApi).toContain('@GET("/api/connector-catalog/discovery")');
    expect(connectorsApi).toContain('@PUT("/api/connector-permissions")');
    expect(connectorsApi).toContain('@GET("/api/custom-connectors")');
    expect(connectorsApi).toContain(
      '@POST("/api/custom-connectors/{id}/oauth2/start")',
    );
    expect(connectorsApi).toContain(
      '@PUT("/api/custom-connectors/{id}/values")',
    );
    expect(connectorsModels).toContain(
      "package ai.okou.android.api.generated.connectors",
    );
    expect(connectorsModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(connectorsModels).toContain(
      "sealed interface CustomConnectorOauthStart",
    );
    expect(connectorsModels).toContain("data class ConnectorDiscovery(");
    expect(connectorsModels).not.toContain("data object CanonicalTrue");

    expect(mailApi).toContain("package ai.okou.android.api.generated.mail");
    expect(mailApi).toContain("interface MailApi {");
    expect(mailApi).toContain('@GET("/api/mail/drafts/{mailDraftId}")');
    expect(mailApi).toContain('@GET("/api/mail/batches/{batchId}")');
    expect(mailApi).toContain(
      '@Streaming\n    @Headers("Accept: application/x-ndjson")\n    @GET("/api/mail/batches/{batchId}/review")',
    );
    expect(mailApi).toContain('@POST("/api/mail/drafts/{mailDraftId}/send")');
    expect(mailApi).toContain('@POST("/api/mail/drafts/send")');
    expect(mailApi).toContain('@DELETE("/api/mail/drafts/{mailDraftId}")');
    expect(mailApi).toContain(
      '@Streaming\n    @GET("/api/mail/drafts/{mailDraftId}/attachments/{partId}")',
    );
    expect(mailModels).toContain("package ai.okou.android.api.generated.mail");
    expect(mailModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(mailModels).toContain("data class MailDraftResponse(");
    expect(mailModels).toContain("data class MailDraftBatch(");
    expect(mailModels).toContain("data class MailReviewDraft(");
    expect(mailModels).toContain("data class MailReviewItem(");
    expect(mailModels).toContain("data class SendMailDraftsRequest(");
    expect(mailModels).toContain("data class SendMailDraftsResponse(");
    expect(mailModels).not.toContain("data object CanonicalTrue");

    expect(pushApi).toContain("package ai.okou.android.api.generated.push");
    expect(pushApi).toContain("interface PushApi {");
    expect(pushApi).toContain('@POST("/api/android-push-registrations")');
    expect(pushApi).toContain(
      '@HTTP(method = "DELETE", path = "/api/android-push-registrations", hasBody = true)',
    );
    expect(pushApi).toContain('@POST("/api/android-notifications/reconcile")');
    expect(pushModels).toContain("package ai.okou.android.api.generated.push");
    expect(pushModels).toContain("data class RegisterAndroidPushRequest(");
    expect(pushModels).not.toContain("data object CanonicalTrue");

    expect(remoteApi).toContain(
      "package ai.okou.android.api.generated.remotedevices",
    );
    expect(remoteApi).toContain("interface RemoteDevicesApi {");
    expect(remoteApi).toContain('@GET("/api/remote-devices/directory")');
    expect(remoteApi).toContain(
      '@PUT("/api/remote-devices/{deviceId}/service-access")',
    );
    expect(remoteModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(remoteModels).toContain("data class RemoteDeviceDirectory(");
    expect(remoteModels).not.toContain("data object CanonicalTrue");

    expect(settingsApi).toContain(
      "package ai.okou.android.api.generated.settings",
    );
    expect(settingsApi).toContain("interface SettingsApi {");
    expect(settingsApi).toContain('@GET("/api/user-preferences")');
    expect(settingsApi).toContain('@POST("/api/user-preferences/initialize")');
    expect(settingsApi).toContain('@POST("/api/user-preferences")');
    expect(settingsApi).toContain('@GET("/api/instructions")');
    expect(settingsApi).toContain('@GET("/api/v2/models")');
    expect(settingsApi).toContain('@PUT("/api/user-model-preference")');
    expect(settingsApi).toContain('@PATCH("/api/user-model-preference")');
    expect(settingsApi).toContain('@GET("/api/paid-tools")');
    expect(settingsApi).toContain(
      '@GET("/api/preferences/email-subscription")',
    );
    expect(settingsApi).toContain('@GET("/api/feature-switches/enabled")');
    expect(settingsApi).toContain('@DELETE("/api/feature-switches")');
    expect(settingsApi).toContain('@GET("/api/preferences/morning-brief")');
    expect(settingsApi).toContain('@GET("/api/feed/sources")');
    expect(settingsApi).toContain('@GET("/api/me/3rd-party-subscriptions")');
    expect(settingsApi).toContain('@GET("/api/me/subscriptions/{id}")');
    expect(settingsApi).toContain('@GET("/api/me/model-providers")');
    expect(settingsApi).toContain(
      '@POST("/api/model-providers/grok/device-auth/sessions/complete")',
    );
    expect(settingsApi).toContain('@GET("/api/billing/status")');
    expect(settingsApi).toContain('@GET("/api/billing/usage-pack-credits")');
    expect(settingsApi).toContain('@GET("/api/usage/subscription-tokens")');
    expect(settingsApi).toContain('@GET("/api/usage/record")');
    expect(settingsApi).toContain('@GET("/api/usage/members")');
    expect(settingsApi).toContain(
      '@POST("/api/me/model-provider-accounts/{id}/activate")',
    );
    expect(settingsApi).toContain(
      '@PUT("/api/me/model-provider-accounts/{id}/active")',
    );
    expect(settingsApi).toContain(
      '@POST("/api/me/model-provider-accounts/{id}/subscription-reset")',
    );
    expect(settingsModels).toContain(
      "package ai.okou.android.api.generated.settings",
    );
    expect(settingsModels).toContain(
      "import ai.okou.android.api.generated.CanonicalOptional",
    );
    expect(settingsModels).toContain(
      "import ai.okou.android.api.generated.CanonicalTrue",
    );
    expect(settingsModels).toContain("data class UserPreferences(");
    expect(settingsModels).toContain("data class PersonalInstructions(");
    expect(settingsModels).toContain("data class DeletedFeatureSwitches(");
    expect(settingsModels).toContain(
      "data class RecoverySubscriptionsSubscriptionsItem(",
    );
    expect(settingsModels).toContain("data class PersonalModelAccount(");
    expect(settingsModels).not.toContain("data object CanonicalTrue");
    expect(settingsModels).not.toContain(
      "sealed interface CanonicalOptional<out T>",
    );

    expect(updatesApi).toContain('@GET("/api/android/updates")');
    expect(updatesApi).toContain(
      "suspend fun `androidUpdates`(): Response<AndroidUpdates>",
    );
    expect(updatesModels).toContain("data class AndroidUpdates(");
    expect(updatesModels).toContain("data class AndroidUpdatesRelease(");
    expect(coreApi).not.toContain("/api/android/updates");
    expect(coreModels).not.toContain("data class AndroidUpdates");

    expect(workflowsApi).toContain(
      "package ai.okou.android.api.generated.workflows",
    );
    expect(workflowsApi).toContain("interface WorkflowsApi {");
    expect(workflowsApi).toContain('@GET("/api/connectors/connected")');
    expect(workflowsApi).toContain('@GET("/api/workflows")');
    expect(workflowsApi).toContain('@GET("/api/workflows/for-composer")');
    expect(workflowsApi).toContain('@GET("/api/workflows/recent")');
    expect(workflowsApi).toContain('@POST("/api/workflows/recent/use")');
    expect(workflowsApi).toContain('@PATCH("/api/workflows/{workflowId}")');
    expect(workflowsApi).toContain('@GET("/api/workflow-automations")');
    expect(workflowsApi).toContain(
      '@GET("/api/chat-threads/{threadId}/workflow-automations")',
    );
    expect(workflowsApi).toContain(
      '@POST("/api/workflow-automations/{id}/run")',
    );
    expect(workflowsModels).toContain(
      "typealias ChatWorkflowAutomations = List<WorkflowAutomation>",
    );
    expect(workflowsModels).toContain("val `workflow`: ChatWorkflow?");
    expect(workflowsApi).toContain('@GET("/api/workflow-automations/{id}")');
    expect(workflowsApi).toContain(
      '@POST("/api/workflows/{workflowId}/automations")',
    );
    expect(workflowsApi).toContain('@PATCH("/api/workflow-automations/{id}")');
    expect(workflowsApi).toContain(
      '@POST("/api/workflow-automations/{id}/enable")',
    );
    expect(workflowsApi).toContain(
      '@POST("/api/workflow-automations/{id}/disable")',
    );
    expect(workflowsModels).toContain(
      "package ai.okou.android.api.generated.workflows",
    );
    expect(workflowsModels).toContain(
      "import ai.okou.android.api.generated.CanonicalOptional",
    );
    expect(workflowsModels).toContain("data class ConnectedConnectors(");
    expect(workflowsModels).toContain("data class WorkflowSummary(");
    expect(workflowsModels).toContain("typealias ComposerWorkflows =");
    expect(workflowsModels).toContain("data class RecentComposerWorkflows(");
    expect(workflowsModels).toContain(
      "data class RecordComposerWorkflowUseRequest(",
    );
    expect(workflowsModels).toContain(
      "data class RecordedComposerWorkflowUse(",
    );
    expect(workflowsModels).toContain("sealed interface WorkflowAutomation");
    expect(workflowsModels).toContain("data class WorkflowDetail(");
    expect(workflowsModels).not.toContain("data object CanonicalTrue");
    expect(workflowsModels).not.toContain(
      "sealed interface CanonicalOptional<out T>",
    );

    expect(coreApi).toContain('@GET("/api/web/file-url")');
    expect(coreModels).toContain("data class ChatUploadedFile(");
    expect(coreModels).not.toContain("data object CanonicalTrue");
  });

  it("rejects routes placed in the common domain or referencing DTOs from another domain", () => {
    expect(() => {
      return renderKotlinDomainFiles({
        types: [
          {
            name: "RegisterAndroidPushRequest",
            domain: "push",
            schema: androidPushRegistrationsContract.register.body,
            direction: "input",
          },
        ],
        routes: [
          {
            name: "registerAndroidPush",
            domain: "common",
            request: "RegisterAndroidPushRequest",
            response: "Unit",
            route: androidPushRegistrationsContract.register,
          },
        ],
      });
    }).toThrow(/common domain/u);

    expect(() => {
      return renderKotlinDomainFiles({
        types: [
          {
            name: "RemoteDeviceDirectory",
            domain: "core",
            schema: remoteDevicesContract.list.responses[200],
            direction: "output",
          },
        ],
        routes: [
          {
            name: "remoteDeviceDirectory",
            domain: "remote-devices",
            response: "RemoteDeviceDirectory",
            route: remoteDevicesContract.list,
          },
        ],
      });
    }).toThrow(/DTO binding does not match/u);
  });

  it("rejects reusable or raw-object modifiers in the common domain", () => {
    expect(() => {
      return renderKotlinDomainFiles({
        types: [
          {
            name: "SharedPayload",
            domain: "common",
            schema: remoteDevicesContract.list.responses[200],
            direction: "output",
            reusableOutput: true,
          },
        ],
        routes: [],
      });
    }).toThrow(/common domain bindings cannot use reusable or raw-object/u);
  });
});
