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
  generatedKotlinBankingRelativeDirectory,
  generatedKotlinBrowserRelativeDirectory,
  generatedKotlinCommonRelativeDirectory,
  generatedKotlinConnectorsRelativeDirectory,
  generatedKotlinMailRelativeDirectory,
  generatedKotlinPushRelativeDirectory,
  generatedKotlinRelativeDirectory,
  generatedKotlinRemoteDevicesRelativeDirectory,
  generatedKotlinSettingsRelativeDirectory,
  generatedKotlinWorkflowsRelativeDirectory,
  renderKotlinDomainFiles,
  renderKotlinFiles,
  renderKotlinProductionFiles,
  renderKotlinTypes,
} from "../generate";
import { webFilesContract } from "../../contracts/web-files";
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

  it("binds native banking status and mutations to the current workspace contract", () => {
    const files = renderKotlinFiles();
    const api = files.get("CanonicalApi.kt");
    for (const path of [
      "/api/banking/access-requests/current",
      "/api/banking/workspace/connect-sessions",
      "/api/banking/workspace/grant",
      "/api/banking/workspace/grant/revoke",
    ]) {
      expect(api).toContain(path);
    }
    const models = files.get("ApiModels.kt");
    expect(models).toContain("val `grant`: BankingWorkspaceStatusGrant?");
    expect(models).toContain("val `repairRequired`: Boolean");
    expect(models).toContain('SerialName("superseded")');
    expect(models).toContain('SerialName("30d")');
    expect(models).toContain("data object RevokeBankingGrantRequest");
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
    expect(source).not.toContain("val `timezone`: String? = null");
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
    expect(files.get("CanonicalApi.kt")).toContain(
      "suspend fun `androidUpdates`(): Response<AndroidUpdates>",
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

  it("checks the attachment input receipt separately from HTTP 200 requiring connection", () => {
    const files = renderKotlinFiles();
    expect(files.get("CanonicalApi.kt")).toContain(
      '@POST("/api/web/chats/{threadId}/gmail-attachments/{sourceEventId}")',
    );
    expect(files.get("ApiModels.kt")).toContain(
      "data class GmailAttachmentReceipt(",
    );
    expect(() => {
      return renderKotlinFiles({
        routes: [
          {
            name: "invalidReceipt",
            request: "GmailAttachmentApproval",
            response: "GmailAttachmentConnect",
            alternateResponse: { status: 201, type: "GmailAttachmentConnect" },
            route: webFilesContract.continueWithGmailAttachments,
          },
        ],
      });
    }).toThrow(/expected a canonical 201 response DTO/u);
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
    expect(
      files.has(`${generatedKotlinRelativeDirectory}/BuiltInToolCatalog.kt`),
    ).toBe(false);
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
      'ImageToolOption("alibaba/qwen-image-3/text-to-image", "Qwen Image 3", "\\$\\$", false, true, ImageToolVendor.ALIBABA),',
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

  it("splits production Kotlin bindings into common, artifacts, connectors, mail, push, remote-devices, settings, workflows, and core domains without duplication", () => {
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
    const bankingApi = files.get(
      `${generatedKotlinBankingRelativeDirectory}/BankingApi.kt`,
    )!;
    const bankingModels = files.get(
      `${generatedKotlinBankingRelativeDirectory}/BankingModels.kt`,
    )!;
    const browserApi = files.get(
      `${generatedKotlinBrowserRelativeDirectory}/BrowserApi.kt`,
    )!;
    const browserModels = files.get(
      `${generatedKotlinBrowserRelativeDirectory}/BrowserModels.kt`,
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
    expect(files.has(`${generatedKotlinRelativeDirectory}/ApiHeaders.kt`)).toBe(
      false,
    );

    expect(commonModels).toContain("data class ApiError(");
    expect(commonModels).toContain("data class AndroidUpgradeRequired(");
    expect(commonModels).toContain("data class SessionOutputDelta(");
    expect(commonModels).toContain("data object CanonicalTrue");
    expect(commonModels).toContain("sealed interface CanonicalOptional<out T>");

    expect(artifactsApi).toContain(
      "package ai.okou.android.api.generated.artifacts",
    );
    expect(artifactsApi).toContain("interface ArtifactsApi {");
    expect(artifactsApi).toContain('@GET("/api/artifacts/catalog")');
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
    expect(artifactsModels).toContain("data class ArtifactCatalog(");
    expect(artifactsModels).not.toContain("data object CanonicalTrue");

    expect(bankingApi).toContain(
      "package ai.okou.android.api.generated.banking",
    );
    expect(bankingApi).toContain("interface BankingApi {");
    expect(bankingApi).toContain(
      '@GET("/api/banking/access-requests/current")',
    );
    expect(bankingApi).toContain(
      '@POST("/api/banking/workspace/connect-sessions")',
    );
    expect(bankingApi).toContain('@POST("/api/banking/workspace/grant")');
    expect(bankingApi).toContain(
      '@POST("/api/banking/workspace/grant/revoke")',
    );
    expect(bankingModels).toContain(
      "package ai.okou.android.api.generated.banking",
    );
    expect(bankingModels).toContain("data class BankingWorkspaceStatus(");
    expect(bankingModels).toContain(
      "data class CreateBankingConnectSessionRequest(",
    );
    expect(bankingModels).toContain("data class BankingConnectSession(");
    expect(bankingModels).toContain("data class SaveBankingGrantRequest(");
    expect(bankingModels).toContain("data object RevokeBankingGrantRequest");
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
    expect(browserApi).toContain(
      '@GET("/api/browser/authorization-requests/{requestToken}")',
    );
    expect(browserApi).toContain(
      '@POST("/api/browser/authorization-requests/{requestToken}/apply")',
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
    expect(browserModels).toContain("data class BrowserAuthorizationRequest(");
    expect(browserModels).toContain("data class BrowserAuthorizationResult(");
    expect(browserModels).not.toContain("data object CanonicalTrue");

    expect(connectorsApi).toContain(
      "package ai.okou.android.api.generated.connectors",
    );
    expect(connectorsApi).toContain("interface ConnectorsApi {");
    expect(connectorsApi).toContain('@GET("/api/connector-catalog/discovery")');
    expect(connectorsApi).toContain('@PUT("/api/connector-permissions")');
    expect(connectorsApi).toContain('@GET("/api/custom-connectors")');
    expect(connectorsApi).toContain('@GET("/api/mcp-connectors/tools/form")');
    expect(connectorsApi).toContain(
      '@POST("/api/mcp-connectors/tools/answer")',
    );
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
    expect(connectorsModels).toContain("sealed interface McpToolConfirmation");
    expect(connectorsModels).toContain("data class McpToolCallback(");
    expect(connectorsModels).toContain("data class McpToolAnswerRequest(");
    expect(connectorsModels).toContain(
      "typealias McpToolConfirmationPayload = Map<String, JsonElement>",
    );
    expect(connectorsModels).toContain(
      "typealias McpToolAnswerContent = Map<String, JsonElement>",
    );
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
      '@POST("/api/chat-threads/{threadId}/remote-connection-approval")',
    );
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
    expect(settingsApi).toContain('@GET("/api/billing/status")');
    expect(settingsApi).toContain('@GET("/api/billing/usage-pack-credits")');
    expect(settingsApi).toContain('@GET("/api/usage/subscription-tokens")');
    expect(settingsApi).toContain('@GET("/api/usage/record")');
    expect(settingsApi).toContain('@GET("/api/usage/members")');
    expect(settingsApi).toContain(
      '@POST("/api/me/model-provider-accounts/{id}/activate")',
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
    expect(settingsModels).not.toContain("data object CanonicalTrue");
    expect(settingsModels).not.toContain(
      "sealed interface CanonicalOptional<out T>",
    );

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
    expect(coreApi).toContain('@POST("/api/wallet/connect/status")');
    expect(coreApi).toContain('@POST("/api/wallet/spend/status")');
    expect(coreApi).not.toContain("/api/user-preferences");
    expect(coreApi).not.toContain("/api/instructions");
    expect(coreApi).not.toContain("/api/v2/models");
    expect(coreApi).not.toContain("/api/user-model-preference");
    expect(coreApi).not.toContain("/api/paid-tools");
    expect(coreApi).not.toContain("/api/preferences/email-subscription");
    expect(coreApi).not.toContain("/api/feature-switches");
    expect(coreApi).not.toContain("/api/preferences/morning-brief");
    expect(coreApi).not.toContain("/api/preferences/proactive-suggestions");
    expect(coreApi).not.toContain("/api/feed/sources");
    expect(coreApi).not.toContain("/api/me/3rd-party-subscriptions");
    expect(coreApi).not.toContain("/api/me/subscriptions/{id}");
    expect(coreApi).not.toContain("/api/billing/status");
    expect(coreApi).not.toContain("/api/billing/usage-pack-credits");
    expect(coreApi).not.toContain("/api/usage/subscription-tokens");
    expect(coreApi).not.toContain("/api/usage/record");
    expect(coreApi).not.toContain("/api/usage/members");
    expect(coreApi).not.toContain("/api/me/model-provider-accounts");
    expect(coreApi).not.toContain("/api/connectors/connected");
    expect(coreApi).not.toContain("/api/workflows");
    expect(coreApi).not.toContain("/api/workflow-automations");
    expect(coreApi).not.toContain("/api/artifacts/catalog");
    expect(coreApi).not.toContain("/api/artifacts/{artifactId}/visibility");
    expect(coreApi).not.toContain("/api/artifact-references");
    expect(coreApi).not.toContain("/api/host/sites");
    expect(coreApi).not.toContain("/api/banking/");
    expect(coreApi).not.toContain("/api/browser/");
    expect(coreApi).not.toContain("/api/chat-threads/{threadId}/browser");
    expect(coreApi).not.toContain("/api/connector-catalog");
    expect(coreApi).not.toContain("/api/connector-accounts");
    expect(coreApi).not.toContain("/api/connector-account-access");
    expect(coreApi).not.toContain("/api/connector-permissions");
    expect(coreApi).not.toContain("/api/custom-connectors");
    expect(coreApi).not.toContain("/api/mcp-connectors/tools/");
    expect(coreApi).not.toContain("/api/mail/");
    expect(coreApi).not.toContain("/api/android-push-registrations");
    expect(coreApi).not.toContain("/api/android-notifications/reconcile");
    expect(coreApi).not.toContain("/api/remote-devices");
    expect(coreApi).not.toContain("/remote-connection-approval");
    expect(coreModels).not.toContain("ComposerWorkflow");
    expect(coreModels).toContain("data class ChatUploadedFile(");
    expect(coreModels).not.toContain("data class ConnectedConnectors(");
    expect(coreModels).not.toContain("data class WorkflowSummary(");
    expect(coreModels).not.toContain("sealed interface WorkflowAutomation");
    expect(coreModels).not.toContain("data class WorkflowDetail(");
    expect(coreModels).not.toContain("data class ApiError(");
    expect(coreModels).not.toContain("data class AndroidUpgradeRequired(");
    expect(coreModels).not.toContain("data class SessionOutputDelta(");
    expect(coreModels).not.toContain("data object CanonicalTrue");
    expect(coreModels).not.toContain("data class ArtifactCatalog(");
    expect(coreModels).not.toContain("sealed interface ArtifactDownload");
    expect(coreModels).not.toContain("data class BankingWorkspaceStatus(");
    expect(coreModels).not.toContain(
      "data class CreateBankingConnectSessionRequest(",
    );
    expect(coreModels).not.toContain("data class BankingConnectSession(");
    expect(coreModels).not.toContain("data class SaveBankingGrantRequest(");
    expect(coreModels).not.toContain("data object RevokeBankingGrantRequest");
    expect(coreModels).not.toContain("data class BrowserUserActionResponse(");
    expect(coreModels).not.toContain("data class BrowserSessionResponse(");
    expect(coreModels).not.toContain("data class BrowserAuthorizationRequest(");
    expect(coreModels).not.toContain("data class BrowserAuthorizationResult(");
    expect(coreModels).not.toContain("data class BrowserSessionQuery(");
    expect(coreModels).not.toContain("data class ConnectorDiscovery(");
    expect(coreModels).not.toContain("McpTool");
    expect(coreModels).not.toContain(
      "sealed interface CustomConnectorOauthStart",
    );
    expect(coreModels).not.toContain("data class MailDraftResponse(");
    expect(coreModels).not.toContain("data class MailDraftBatch(");
    expect(coreModels).not.toContain("data class MailReviewDraft(");
    expect(coreModels).not.toContain("data class MailReviewItem(");
    expect(coreModels).not.toContain("data class SendMailDraftsRequest(");
    expect(coreModels).not.toContain("data class SendMailDraftsResponse(");
    expect(coreModels).not.toContain("data class RegisterAndroidPushRequest(");
    expect(coreModels).not.toContain("data class RemoteDeviceDirectory(");
    expect(coreModels).not.toContain("data class UserPreferences(");
    expect(coreModels).not.toContain("data class PersonalInstructions(");
    expect(coreModels).not.toContain("data class DeletedFeatureSwitches(");
    expect(coreModels).not.toContain(
      "data class RecoverySubscriptionsSubscriptionsItem(",
    );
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
