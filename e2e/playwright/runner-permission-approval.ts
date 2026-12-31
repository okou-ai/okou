import { readFile } from "node:fs/promises";
import { chromium } from "@playwright/test";
import { expectClerkTestInstance } from "./lib/auth";
import { parseClerkTestEmail } from "./lib/clerk-api";
import { seedPreviewBypassCookie } from "./lib/preview-bypass";
import { signInRunnerWithDiagnostics } from "./lib/runner-sign-in";

async function applyPostmarkPermission() {
  const action = process.argv[2];
  if (action !== "deny" && action !== "allow") {
    throw new Error("Expected an allow or deny action");
  }
  const email = process.env.E2E_RUNNER_MOCK_CLAUDE_EMAIL;
  const organizationId = process.env.E2E_RUNNER_MOCK_CLAUDE_ORG_ID;
  if (
    !email ||
    parseClerkTestEmail(email)?.role !== "runner-mock-claude" ||
    !organizationId
  ) {
    throw new Error("Expected the mock Runner workspace member");
  }
  const credential: { appUrl?: unknown; apiUrl?: unknown } = JSON.parse(
    await readFile("/tmp/e2e-api-credentials-runner-mock-claude.json", "utf8"),
  );
  if (
    typeof credential.appUrl !== "string" ||
    typeof credential.apiUrl !== "string"
  ) {
    throw new Error("Expected the mock Runner preview URLs");
  }
  const bypass = process.env.VERCEL_AUTOMATION_BYPASS_SECRET;
  const browser = await chromium.launch();
  try {
    const context = await browser.newContext();
    await seedPreviewBypassCookie(context, credential.appUrl, bypass);
    const page = await context.newPage();
    // A missing action opens the standalone recovery page without granting access.
    // The workspace sidebar mounts subscription usage reads on `/`, which would
    // probe real upstream OAuth endpoints with this shared mock user's synthetic
    // Codex credentials and mark the account reconnect-required mid-suite.
    const permissionPageUrl = new URL(
      "/actions/41376cd3-118f-426c-b503-024372ad454f",
      credential.appUrl,
    );
    const shardIndex = process.env.E2E_RUNNER_SHARD_INDEX;
    const token = await signInRunnerWithDiagnostics(
      page,
      email,
      credential.appUrl,
      {
        activeOrganizationId: organizationId,
        redirectUrl: permissionPageUrl.toString(),
        diagnosticPath: `results/runner-${shardIndex}/postmark-${action}-sign-in.json`,
      },
    );
    if (new URL(page.url()).pathname !== permissionPageUrl.pathname) {
      throw new Error(
        `Expected runner permission sign-in to land on ${permissionPageUrl.pathname}, got ${new URL(page.url()).pathname}`,
      );
    }
    await expectClerkTestInstance(page);
    const headers = new Headers({
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    });
    if (bypass) {
      headers.set("x-vercel-protection-bypass", bypass);
    }
    const response = await fetch(
      new URL("/api/connector-permissions", credential.apiUrl),
      {
        method: "PUT",
        headers,
        body: JSON.stringify({
          target: { kind: "builtin", connectorSlug: "postmark" },
          mode: "patch",
          grants: [
            {
              permission: "templates.manage",
              action,
              ...(action === "allow" ? { expiresIn: "1h" } : {}),
            },
          ],
        }),
      },
    );
    await response.body?.cancel();
    if (!response.ok) {
      throw new Error(
        `Postmark permission update failed with HTTP ${response.status}`,
      );
    }
  } finally {
    await browser.close();
  }
}

void applyPostmarkPermission().catch((error: unknown) => {
  console.error(
    error instanceof Error ? error.message : "Permission update failed",
  );
  process.exitCode = 1;
});
