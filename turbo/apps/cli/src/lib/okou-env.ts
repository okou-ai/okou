function environmentValue(name: string): string | undefined {
  return process.env[name] || undefined;
}

function okouEnvironmentValue(suffix: string): string | undefined {
  return environmentValue(`OKOU_${suffix}`);
}

export function workflowAsSkills() {
  return okouEnvironmentValue("WORKFLOW_AS_SKILLS") === "1";
}

export function workspaceMcpOnly() {
  return okouEnvironmentValue("WORKSPACE_MCP_ONLY") === "1";
}

// Run snapshots provide guidance. The API still checks the live rollout.
export function googleAgentRequirements() {
  return {
    gmailMcpOnly: workspaceMcpOnly(),
    driveMcpOnly: okouEnvironmentValue("GOOGLE_DRIVE_MCP_ONLY") === "1",
    slidesMcpOnly: okouEnvironmentValue("GOOGLE_SLIDES_MCP_ONLY") === "1",
    docsMcpOnly: okouEnvironmentValue("GOOGLE_DOCS_MCP_ONLY") === "1",
    sheetsMcpOnly: okouEnvironmentValue("GOOGLE_SHEETS_MCP_ONLY") === "1",
    calendarMcpOnly: okouEnvironmentValue("GOOGLE_CALENDAR_MCP_ONLY") === "1",
    contactsMcpOnly: okouEnvironmentValue("GOOGLE_CONTACTS_MCP_ONLY") === "1",
  };
}

export function getOkouToken(): string | undefined {
  return okouEnvironmentValue("TOKEN");
}

export function getOkouChatThreadId(): string | undefined {
  return okouEnvironmentValue("CHAT_THREAD_ID");
}

export function getOkouCurrentIntegration(): string | undefined {
  return okouEnvironmentValue("CURRENT_INTEGRATION");
}

export function getOkouAppUrl(): string | undefined {
  return okouEnvironmentValue("APP_URL");
}

export function getOkouConnectorAccountContextFile(): string | undefined {
  return okouEnvironmentValue("CONNECTOR_ACCOUNT_CONTEXT_FILE");
}

export function getOkouAntigravityModel(): string | undefined {
  return okouEnvironmentValue("ANTIGRAVITY_MODEL");
}
