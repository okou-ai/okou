import {
  RUNNER_BROWSER_CDP_URL_MAX_LENGTH,
  runnerBrowserContract,
} from "../contracts/runner-browser";
import type { RustTypeBinding, RustTypeDeclarationDoc } from "./types";

function identityDocs(rustTypeName: string): RustTypeDeclarationDoc {
  return {
    rustTypeName,
    rustDoc: ["Exact official Runner process assigned to the active Run."],
    fields: {
      runnerId: ["Assigned Runner UUID."],
      heartbeatGeneration: ["Assigned Runner process generation."],
    },
  };
}

const rustModulePath = ["runners", "browser"] as const;

export const browserTypeBindings = [
  {
    schema: runnerBrowserContract.use.body,
    rustModulePath,
    rustTypeName: "UseRequest",
    direction: "request",
    declarations: [
      {
        rustTypeName: "UseRequest",
        rustDoc: ["Open or reuse the current Run's Browser window."],
        fields: { runnerIdentity: ["Current Run assignment."] },
      },
      identityDocs("UseRequestRunnerIdentity"),
    ],
  },
  {
    schema: runnerBrowserContract.create.body,
    rustModulePath,
    rustTypeName: "CreateRequest",
    direction: "request",
    declarations: [
      {
        rustTypeName: "CreateRequest",
        rustDoc: [
          "Open or reuse the current Run's Browser window with a name.",
        ],
        fields: {
          runnerIdentity: ["Current Run assignment."],
          name: ["Optional Browser display name."],
        },
      },
      identityDocs("CreateRequestRunnerIdentity"),
    ],
  },
  {
    schema: runnerBrowserContract.restart.body,
    rustModulePath,
    rustTypeName: "RestartRequest",
    direction: "request",
    declarations: [
      {
        rustTypeName: "RestartRequest",
        rustDoc: ["Stop the exact Browser instance for the current Run."],
        fields: {
          runnerIdentity: ["Current Run assignment."],
          instanceId: ["Active Browser instance UUID to stop."],
        },
      },
      identityDocs("RestartRequestRunnerIdentity"),
    ],
  },
  {
    schema: runnerBrowserContract.restart.responses[200],
    rustModulePath,
    rustTypeName: "RestartResponse",
    direction: "response",
    declarations: [
      {
        rustTypeName: "RestartResponse",
        rustDoc: ["The API confirmed the Browser instance stopped."],
        fields: { ok: ["True on successful confirmation."] },
      },
    ],
  },
  {
    schema: runnerBrowserContract.use.responses[200],
    rustModulePath,
    rustTypeName: "ConnectionResponse",
    direction: "response",
    sensitive: true,
    fieldTypeOverrides: {
      cdpUrl: `crate::SecretUtf8Text<${RUNNER_BROWSER_CDP_URL_MAX_LENGTH}>`,
    },
    declarations: [
      {
        rustTypeName: "ConnectionResponse",
        rustDoc: [
          "Private Browser connection. Keep the upstream credential on the Runner host.",
        ],
        fields: {
          browser: ["Active Browser and the Run's chat window."],
          cdpUrl: ["Bounded, zeroizing upstream Browser Use CDP credential."],
          extension: ["Identity of the installed Okou Browser extension."],
        },
      },
      {
        rustTypeName: "ConnectionResponseBrowser",
        rustDoc: [
          "Browser presentation and exact window binding returned on connection.",
        ],
        fields: {
          threadId: ["Chat thread UUID."],
          name: ["Browser display name."],
          status: ["Active Browser status."],
          viewerUrl: ["Signed-in Okou Browser viewer page."],
          liveUrl: ["Null for official Runner responses."],
          screenshotUrl: ["Optional last saved Browser screenshot."],
          timeoutMinutes: ["Provider Browser lifetime in minutes."],
          idleExpiresAt: ["Current window idle deadline."],
          suspendedAt: ["Null for an active Browser."],
          suspensionReason: ["Null for an active Browser."],
          createdAt: ["Browser metadata creation time."],
          updatedAt: ["Browser metadata update time."],
          window: ["Exact authorized Browser window binding."],
        },
      },
      {
        rustTypeName: "ConnectionResponseBrowserWindow",
        rustDoc: ["Window admitted for the selected chat thread."],
        fields: {
          instanceId: ["Active Browser instance UUID."],
          primaryWindowId: ["Native Chromium window ID."],
        },
      },
      {
        rustTypeName: "ConnectionResponseExtension",
        rustDoc: ["Installed Okou Browser extension identity."],
        fields: {
          id: ["Browser Use extension upload UUID."],
          runtimeId: ["Installed Chrome extension runtime ID."],
          version: ["Installed Okou Browser extension version."],
        },
      },
    ],
  },
] as const satisfies readonly RustTypeBinding[];
