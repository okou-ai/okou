import { syncBuiltinESMExports } from "node:module";
import { server } from "../mocks/server";
import { afterAll, afterEach, beforeAll, beforeEach, vi } from "vitest";

// Start MSW server before all tests
beforeAll(() => {
  server.listen({ onUnhandledRequest: "error" });
  // SDK transports can import named HTTP exports instead of the CJS module.
  syncBuiltinESMExports();
});

// Commander builds help text when the command modules load.
vi.stubEnv("OKOU_WORKFLOW_AS_SKILLS", undefined);

// Baseline: no auth, no API URL. Test files override in their own beforeEach.
beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", undefined);
  vi.stubEnv("OKOU_APP_URL", undefined);
  vi.stubEnv("OKOU_TOKEN", "");
  vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_DRIVE_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_SLIDES_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_DOCS_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_SHEETS_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_CALENDAR_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_GOOGLE_CONTACTS_MCP_ONLY", undefined);
  vi.stubEnv("OKOU_CHAT_THREAD_ID", "");
  vi.stubEnv("OKOU_CONNECTOR_ACCOUNT_CONTEXT_FILE", undefined);
  vi.stubEnv("VERCEL_AUTOMATION_BYPASS_SECRET", undefined);

  vi.stubEnv("SENTRY_DSN", "");
});

// Reset handlers after each test
afterEach(() => {
  return server.resetHandlers();
});

// Close server after all tests
afterAll(() => {
  server.close();
  syncBuiltinESMExports();
});
