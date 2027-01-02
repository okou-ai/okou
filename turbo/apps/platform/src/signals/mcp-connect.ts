import { command, computed, state } from "ccstate";

export const MCP_CONNECT_CLIENTS = [
  "chatgpt",
  "codex",
  "claude",
  "antigravity",
  "other",
] as const;

export type McpConnectClientId = (typeof MCP_CONNECT_CLIENTS)[number];

const internalDialogOpen$ = state(false);
const internalClient$ = state<McpConnectClientId>("chatgpt");

export const mcpConnectDialogOpen$ = computed((get) => {
  return get(internalDialogOpen$);
});

export const mcpConnectClient$ = computed((get) => {
  return get(internalClient$);
});

export const openMcpConnectDialog$ = command(({ set }) => {
  set(internalDialogOpen$, true);
});

export const setMcpConnectDialogOpen$ = command(({ set }, open: boolean) => {
  set(internalDialogOpen$, open);
});

export const selectMcpConnectClient$ = command(
  ({ set }, client: McpConnectClientId) => {
    set(internalClient$, client);
  },
);
