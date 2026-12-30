import { useOAuthConsent } from "@clerk/react";
import {
  Button,
  Card,
  CopyButton,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { useSet } from "ccstate-react";
import { ArrowUpRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { settingsIcon } from "../okou-page/components/settings/settings-icon-assets.ts";
import {
  computerUseInstallIllustrationImg,
  emptyAutomationsImg,
  emptySearchImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import { McpIllustration } from "./mcp-illustration.tsx";

const examples = ["computer", "agents", "files", "apps"] as const;

const illustrations = {
  computer: computerUseInstallIllustrationImg,
  agents: emptyAutomationsImg,
  files: emptySearchImg,
  apps: noConnectorImg,
} as const;

export function McpExamples({
  request,
}: {
  readonly request: Parameters<typeof useOAuthConsent>[0];
}) {
  const { t } = useTranslation();
  const { data } = useOAuthConsent({ ...request, keepPreviousData: false });
  const app = data?.clientId === request.oauthClientId ? data : undefined;
  const client =
    app?.oauthApplicationName.trim() ||
    t(($) => {
      return $.auth.mcp.client;
    });
  // The Claude Code metadata document omits the logo. Match its exact ID,
  // never a self-reported display name or a localhost redirect.
  const logo =
    app?.oauthApplicationLogoUrl ||
    (app?.clientId === "https://claude.ai/oauth/claude-code-client-metadata"
      ? settingsIcon("anthropic").url
      : undefined);

  return (
    <aside className="min-w-0 min-[52rem]:col-start-1 min-[52rem]:row-start-2">
      {/* Keep one tab list between the active example and its prompt. The
          panel shares those rows so the list stays mounted and keeps focus. */}
      <Tabs defaultValue="computer" className="@container grid grid-cols-1">
        <TabsList
          variant="plain"
          indicator
          className="relative z-10 col-start-1 row-start-2 flex h-auto w-full flex-wrap items-stretch @max-2xs:grid @max-2xs:grid-cols-2"
          aria-label={t(($) => {
            return $.auth.mcp.examples;
          })}
        >
          {examples.map((id) => {
            return (
              <TabsTrigger
                key={id}
                value={id}
                className="h-auto min-h-8 min-w-0 grow shrink px-2 py-1 text-xs whitespace-normal @sm:min-h-9 @sm:text-sm"
              >
                {t(($) => {
                  return $.auth.mcp[id].tab;
                })}
              </TabsTrigger>
            );
          })}
        </TabsList>
        {examples.map((id) => {
          return (
            <TabsContent
              key={id}
              value={id}
              className="col-start-1 row-span-3 row-start-1 grid min-w-0 grid-rows-subgrid"
            >
              <div className="grid min-w-0 gap-5 pb-5 text-center @sm:gap-6 @sm:pb-6">
                <div className="grid justify-items-center gap-3 @sm:gap-4">
                  <img
                    src={illustrations[id]}
                    alt=""
                    className="h-16 w-auto object-contain sm:h-28"
                  />
                  <div className="grid gap-1.5 @sm:gap-2">
                    <h1 className="text-xl leading-tight font-semibold tracking-tight text-balance @sm:text-[28px]">
                      {t(($) => {
                        return $.auth.mcp[id].title;
                      })}
                    </h1>
                    <p className="text-sm text-muted-foreground @sm:text-base">
                      {t(($) => {
                        return id === "apps"
                          ? $.auth.mcp.approveApp
                          : $.auth.mcp.approveComputer;
                      })}
                    </p>
                  </div>
                </div>
                <McpIllustration
                  client={client}
                  logo={logo}
                  example={id}
                  target={t(($) => {
                    return $.auth.mcp[id].target;
                  })}
                />
              </div>
              <ExamplePrompt
                client={client}
                prompt={t(($) => {
                  return $.auth.mcp[id].prompt;
                })}
              />
            </TabsContent>
          );
        })}
      </Tabs>
    </aside>
  );
}

function ExamplePrompt({
  client,
  prompt,
}: {
  readonly client: string;
  readonly prompt: string;
}) {
  const { t } = useTranslation();
  return (
    <Card
      surface="composer"
      className="row-start-3 mt-2 grid min-w-0 gap-2 p-4 pb-3 @sm:p-5 @sm:pb-3"
    >
      <p className="text-sm leading-relaxed select-text @sm:text-base">
        {prompt}
      </p>
      <div className="flex items-center justify-between gap-3">
        <span className="text-xs wrap-anywhere text-muted-foreground @sm:text-sm">
          {t(
            ($) => {
              return $.auth.mcp.paste;
            },
            { client },
          )}
        </span>
        <CopyButton
          text={prompt}
          onCopyFailed={() => {
            toast.error(
              t(($) => {
                return $.onboarding.sourcesFirst.skills.copyError;
              }),
            );
          }}
          render={({ ref, onClick, children }, { copied }) => {
            return (
              <Button
                ref={ref}
                showTooltip
                variant="quiet"
                size="icon-sm"
                aria-label={t(($) => {
                  return copied ? $.chat.actions.copied : $.chat.actions.copy;
                })}
                onClick={onClick}
                aria-live="polite"
              >
                {children}
              </Button>
            );
          }}
        />
      </div>
    </Card>
  );
}

export function ContinueOnWeb() {
  const { t } = useTranslation();
  const navigate = useSet(detachedNavigateTo$);
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            variant="quiet"
            size="sm"
            className="h-auto min-h-8 max-w-full whitespace-normal"
          />
        }
      >
        {t(($) => {
          return $.auth.mcp.web;
        })}
        <ArrowUpRight aria-hidden />
      </DialogTrigger>
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      >
        <DialogHeader>
          <DialogTitle className="pr-7 max-sm:pl-7">
            {t(($) => {
              return $.auth.mcp.leaveTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.auth.mcp.leaveDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose render={<Button variant="quiet" />}>
            {t(($) => {
              return $.auth.mcp.stay;
            })}
          </DialogClose>
          <Button
            onClick={() => {
              navigate(ROUTES.onboarding, {
                searchParams: new URLSearchParams({ flow: "developer" }),
                replace: true,
              });
            }}
          >
            {t(($) => {
              return $.auth.mcp.leave;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
