import {
  Button,
  CopyButton,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  cn,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import { toast } from "@okouai/ui/components/ui/sonner";
import { useGet, useSet } from "ccstate-react";
import { ArrowUpRight, Check, Copy } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  MCP_CONNECT_CLIENTS,
  type McpConnectClientId,
  mcpConnectClient$,
  mcpConnectDialogOpen$,
  openMcpConnectDialog$,
  selectMcpConnectClient$,
  setMcpConnectDialogOpen$,
} from "../../signals/mcp-connect.ts";
import { McpMark } from "./components/mcp-mark.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import { mcpHeroDemoPoster, mcpHeroDemoVideo } from "./platform-assets.ts";

export const OKOU_MCP_ENDPOINT = "https://okou.ai/mcp";
export const OKOU_MCP_ENDPOINT_LABEL = "okou.ai/mcp";
export const OKOU_CHATGPT_PLUGIN_URL =
  "https://chatgpt.com/apps/okou/asdk_app_6ace0a42b1348191a565d8bb6a8d8ba7";
export const OKOU_MCP_DOCS_URL = "https://www.okou.ai/mcp";

function setupPromptFor(
  client: Exclude<McpConnectClientId, "chatgpt">,
): string {
  switch (client) {
    case "codex": {
      return `Add the Okou MCP server (${OKOU_MCP_ENDPOINT}, name: okou) — if you have shell access, run \`codex mcp add okou --url ${OKOU_MCP_ENDPOINT}\` — then complete OAuth sign-in. Once connected, list my online computers and available apps, and ask what I want to do first.`;
    }
    case "claude": {
      return `Add the Okou Streamable HTTP MCP server (${OKOU_MCP_ENDPOINT}, name: okou) — if you have shell access, run \`claude mcp add --transport http okou ${OKOU_MCP_ENDPOINT}\` — then complete OAuth sign-in. Once connected, list my online computers and available apps, and ask what I want to do first.`;
    }
    case "antigravity": {
      return `Add the Okou Streamable HTTP MCP server (${OKOU_MCP_ENDPOINT}, name: okou) — if you have shell access, run \`agy mcp add --type http okou ${OKOU_MCP_ENDPOINT}\` — then guide me to run \`/mcp\` and select \`okou\` to complete OAuth sign-in. Once connected, list my online computers and available apps, and ask what I want to do first.`;
    }
    case "other": {
      return `Connect the Okou Streamable HTTP MCP server at ${OKOU_MCP_ENDPOINT} (server name: okou) and start OAuth sign-in. Once authorized, tell me which of my computers and apps are reachable through Okou, and ask before running anything.`;
    }
  }
}

function isMcpConnectClientId(value: unknown): value is McpConnectClientId {
  return (
    typeof value === "string" &&
    (MCP_CONNECT_CLIENTS as readonly string[]).includes(value)
  );
}

function ClientTabIcon({ client }: { readonly client: McpConnectClientId }) {
  switch (client) {
    case "chatgpt":
    case "codex": {
      return (
        <ConnectorIcon
          icon={settingsIcon("openai")}
          size={14}
          loading="eager"
        />
      );
    }
    case "claude": {
      return (
        <ConnectorIcon
          icon={settingsIcon("anthropic")}
          size={14}
          loading="eager"
        />
      );
    }
    case "antigravity": {
      return (
        <ConnectorIcon
          icon={settingsIcon("antigravity")}
          size={14}
          loading="eager"
        />
      );
    }
    case "other": {
      return <McpMark />;
    }
  }
}

function useClientCopy(client: McpConnectClientId) {
  const { t } = useTranslation();
  switch (client) {
    case "chatgpt": {
      return {
        tab: t(($) => {
          return $.mcpConnect.clients.chatgpt.tab;
        }),
        title: t(($) => {
          return $.mcpConnect.clients.chatgpt.title;
        }),
        description: t(($) => {
          return $.mcpConnect.clients.chatgpt.description;
        }),
      };
    }
    case "codex": {
      return {
        tab: t(($) => {
          return $.mcpConnect.clients.codex.tab;
        }),
        title: t(($) => {
          return $.mcpConnect.clients.codex.title;
        }),
        description: t(($) => {
          return $.mcpConnect.clients.codex.description;
        }),
      };
    }
    case "claude": {
      return {
        tab: t(($) => {
          return $.mcpConnect.clients.claude.tab;
        }),
        title: t(($) => {
          return $.mcpConnect.clients.claude.title;
        }),
        description: t(($) => {
          return $.mcpConnect.clients.claude.description;
        }),
      };
    }
    case "antigravity": {
      return {
        tab: t(($) => {
          return $.mcpConnect.clients.antigravity.tab;
        }),
        title: t(($) => {
          return $.mcpConnect.clients.antigravity.title;
        }),
        description: t(($) => {
          return $.mcpConnect.clients.antigravity.description;
        }),
      };
    }
    case "other": {
      return {
        tab: t(($) => {
          return $.mcpConnect.clients.other.tab;
        }),
        title: t(($) => {
          return $.mcpConnect.clients.other.title;
        }),
        description: t(($) => {
          return $.mcpConnect.clients.other.description;
        }),
      };
    }
  }
}

function ClientTabTrigger({ client }: { readonly client: McpConnectClientId }) {
  const copy = useClientCopy(client);
  return (
    <TabsTrigger
      value={client}
      className="h-9 rounded-none border-b-2 border-transparent px-3 text-xs font-medium text-muted-foreground hover:bg-transparent hover:text-foreground data-active:border-foreground data-active:bg-transparent data-active:text-foreground"
    >
      <ClientTabIcon client={client} />
      <span>{copy.tab}</span>
    </TabsTrigger>
  );
}

function PromptActions({
  client,
}: {
  readonly client: Exclude<McpConnectClientId, "chatgpt">;
}) {
  const { t } = useTranslation();
  const onCopyFailed = () => {
    toast.error(
      t(($) => {
        return $.mcpConnect.copyError;
      }),
    );
  };
  return (
    <div className="mt-4 flex flex-wrap items-center justify-between gap-3">
      <CopyButton
        text={setupPromptFor(client)}
        showTooltip={false}
        onCopyFailed={onCopyFailed}
        render={({ ref, onClick }, { copied }) => {
          return (
            <Button
              ref={ref}
              variant="secondary"
              size="sm"
              className="gap-1.5"
              onClick={onClick}
            >
              {copied ? (
                <Check size={14} aria-hidden="true" />
              ) : (
                <Copy size={14} aria-hidden="true" />
              )}
              <span>
                {copied
                  ? t(($) => {
                      return $.mcpConnect.copied;
                    })
                  : t(($) => {
                      return $.mcpConnect.copyPrompt;
                    })}
              </span>
            </Button>
          );
        }}
      />
      <div className="flex items-center gap-3">
        <CopyButton
          text={OKOU_MCP_ENDPOINT}
          showTooltip={false}
          onCopyFailed={onCopyFailed}
          render={({ ref, onClick }, { copied }) => {
            return (
              <Button
                ref={ref}
                variant="quiet"
                size="sm"
                aria-label={t(($) => {
                  return $.mcpConnect.copyUrl;
                })}
                className="h-7 gap-1.5 rounded-md border border-border bg-gray-50 px-2 font-mono text-xs text-muted-foreground hover:bg-state-hover hover:text-foreground dark:bg-muted/40"
                onClick={onClick}
              >
                <span>{OKOU_MCP_ENDPOINT_LABEL}</span>
                {copied ? (
                  <Check size={12} aria-hidden="true" />
                ) : (
                  <Copy size={12} aria-hidden="true" />
                )}
              </Button>
            );
          }}
        />
        <a
          href={OKOU_MCP_DOCS_URL}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground transition-colors hover:text-foreground"
        >
          <span>
            {t(($) => {
              return $.mcpConnect.readDocs;
            })}
          </span>
          <ArrowUpRight size={13} aria-hidden="true" />
        </a>
      </div>
    </div>
  );
}

function ClientTabPanel({ client }: { readonly client: McpConnectClientId }) {
  const { t } = useTranslation();
  const copy = useClientCopy(client);
  return (
    <TabsContent value={client} className="p-4">
      <h3 className="text-sm font-semibold text-foreground">{copy.title}</h3>
      <p className="mt-1 text-xs leading-5 text-muted-foreground">
        {copy.description}
      </p>
      {client === "chatgpt" ? (
        <div className="mt-4 flex flex-wrap items-center justify-between gap-3">
          <a
            href={OKOU_CHATGPT_PLUGIN_URL}
            target="_blank"
            rel="noopener noreferrer"
            className={cn(
              buttonVariants({ variant: "default", size: "sm" }),
              "gap-1.5",
            )}
          >
            <span>
              {t(($) => {
                return $.mcpConnect.addToChatGpt;
              })}
            </span>
            <ArrowUpRight size={14} aria-hidden="true" />
          </a>
          <a
            href={OKOU_MCP_DOCS_URL}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center gap-1 text-xs font-medium text-muted-foreground transition-colors hover:text-foreground"
          >
            <span>
              {t(($) => {
                return $.mcpConnect.readDocs;
              })}
            </span>
            <ArrowUpRight size={13} aria-hidden="true" />
          </a>
        </div>
      ) : (
        <PromptActions client={client} />
      )}
    </TabsContent>
  );
}

export function ConnectMcpDialog() {
  const { t } = useTranslation();
  const open = useGet(mcpConnectDialogOpen$);
  const client = useGet(mcpConnectClient$);
  const setOpen = useSet(setMcpConnectDialogOpen$);
  const selectClient = useSet(selectMcpConnectClient$);

  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogContent maxWidth={640} contentClassName="p-0">
        <div className="relative aspect-video w-full overflow-hidden border-b border-border bg-[#ffffff]">
          <video
            src={mcpHeroDemoVideo}
            poster={mcpHeroDemoPoster}
            autoPlay
            loop
            muted
            playsInline
            aria-label={t(($) => {
              return $.mcpConnect.videoLabel;
            })}
            className="block size-full object-cover motion-reduce:hidden"
          />
          <img
            src={mcpHeroDemoPoster}
            alt={t(($) => {
              return $.mcpConnect.videoLabel;
            })}
            className="hidden size-full object-cover motion-reduce:block"
          />
        </div>
        <div className="p-6">
          <DialogHeader className="p-0 text-left">
            <DialogTitle className="text-lg font-semibold tracking-tight">
              {t(($) => {
                return $.mcpConnect.title;
              })}
            </DialogTitle>
            <DialogDescription className="text-sm text-muted-foreground">
              {t(($) => {
                return $.mcpConnect.description;
              })}
            </DialogDescription>
          </DialogHeader>
          <div className="mt-4 overflow-hidden rounded-surface border border-border bg-card">
            <Tabs
              value={client}
              onValueChange={(next) => {
                if (isMcpConnectClientId(next)) {
                  selectClient(next);
                }
              }}
            >
              <TabsList
                variant="plain"
                className="flex h-auto w-full flex-wrap justify-start gap-0 rounded-none border-b border-border px-2"
                aria-label={t(($) => {
                  return $.mcpConnect.clientsLabel;
                })}
              >
                {MCP_CONNECT_CLIENTS.map((id) => {
                  return <ClientTabTrigger key={id} client={id} />;
                })}
              </TabsList>
              {MCP_CONNECT_CLIENTS.map((id) => {
                return <ClientTabPanel key={id} client={id} />;
              })}
            </Tabs>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

export function SidebarMcpEntry() {
  const { t } = useTranslation();
  const openDialog = useSet(openMcpConnectDialog$);
  const open = useGet(mcpConnectDialogOpen$);
  return (
    <>
      <Button
        variant="quiet"
        size="sm"
        aria-haspopup="dialog"
        aria-label={t(($) => {
          return $.mcpConnect.triggerAriaLabel;
        })}
        className={cn(
          "h-8 shrink-0 gap-1.5 px-2 text-xs font-medium text-muted-foreground hover:text-foreground",
          open && "bg-state-hover text-foreground",
        )}
        onClick={() => {
          openDialog();
        }}
      >
        <McpMark />
        <span>
          {t(($) => {
            return $.mcpConnect.trigger;
          })}
        </span>
      </Button>
      <ConnectMcpDialog />
    </>
  );
}
