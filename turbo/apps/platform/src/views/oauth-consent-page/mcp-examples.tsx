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
import { McpIllustration } from "./mcp-illustration.tsx";

const examples = ["computer", "agents", "files", "apps"] as const;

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
    <aside className="flex min-w-0 flex-col justify-center border-b border-border bg-gray-50 p-4 sm:p-6 min-[52rem]:border-r min-[52rem]:border-b-0 lg:p-8">
      <Tabs
        defaultValue="computer"
        className="@container grid min-w-0 grid-cols-1 gap-4 sm:gap-6"
      >
        <TabsList
          indicator
          className="flex h-auto w-full flex-wrap items-stretch @max-2xs:grid @max-2xs:grid-cols-2"
          aria-label={t(($) => {
            return $.auth.mcp.examples;
          })}
        >
          {examples.map((id) => {
            return (
              <TabsTrigger
                key={id}
                value={id}
                className="h-auto min-h-8 min-w-0 grow shrink px-2 py-1 text-xs whitespace-normal sm:text-sm"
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
              className="grid min-w-0 gap-4 sm:gap-6"
            >
              <McpIllustration
                client={client}
                logo={logo}
                example={id}
                target={t(($) => {
                  return $.auth.mcp[id].target;
                })}
              />
              <div className="grid gap-1.5">
                <h1 className="text-xl font-semibold tracking-tight text-balance sm:text-2xl">
                  {t(($) => {
                    return $.auth.mcp[id].title;
                  })}
                </h1>
                <p className="text-sm text-muted-foreground">
                  {t(($) => {
                    return id === "apps"
                      ? $.auth.mcp.approveApp
                      : $.auth.mcp.approveComputer;
                  })}
                </p>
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
    <Card className="grid gap-2 p-3 sm:p-4">
      <div className="flex items-center justify-between gap-3">
        <span className="text-sm font-medium wrap-anywhere">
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
                variant="neutral"
                size="sm"
                onClick={onClick}
                aria-live="polite"
              >
                {children}
                {t(($) => {
                  return copied ? $.chat.actions.copied : $.chat.actions.copy;
                })}
              </Button>
            );
          }}
        />
      </div>
      <p className="text-sm leading-relaxed select-text">{prompt}</p>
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
