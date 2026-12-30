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
import { ArrowUpRight, Bot, Folder, LayoutGrid, Monitor } from "lucide-react";
import { useTranslation } from "react-i18next";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { settingsIcon } from "../okou-page/components/settings/settings-icon-assets.ts";
import { McpIllustration } from "./mcp-illustration.tsx";

const examples = [
  { id: "computer", Icon: Monitor },
  { id: "agents", Icon: Bot },
  { id: "files", Icon: Folder },
  { id: "apps", Icon: LayoutGrid },
] as const;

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
    <aside className="relative isolate flex min-w-0 flex-col justify-center border-b border-border bg-gray-50 p-4 sm:p-6 min-[52rem]:border-r min-[52rem]:border-b-0 lg:px-9 lg:py-8">
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-0 -z-10 bg-[radial-gradient(ellipse_72%_50%_at_55%_5%,#fff4caab,transparent),radial-gradient(ellipse_93%_80%_at_0_5%,#daeaff,transparent),radial-gradient(ellipse_70%_55%_at_100%_17%,#ffe3cf,transparent)] dark:opacity-15"
      />
      <div
        aria-hidden="true"
        className="pointer-events-none absolute inset-x-0 top-0 -z-10 h-1/2 bg-[radial-gradient(currentColor_0.75px,transparent_0.85px)] bg-[size:14px_14px] opacity-15 mask-b-from-0%"
      />
      <Tabs
        defaultValue="computer"
        className="grid min-w-0 grid-cols-1 gap-3 sm:gap-6"
      >
        <TabsList
          className="row-start-2 h-auto min-h-10 w-full flex-wrap"
          aria-label={t(($) => {
            return $.auth.mcp.examples;
          })}
        >
          {examples.map(({ id, Icon }) => {
            return (
              <TabsTrigger
                key={id}
                value={id}
                className="h-8 grow gap-1 px-1 text-xs sm:px-2 sm:text-[13px]"
              >
                <Icon aria-hidden className="max-lg:hidden" />
                {t(($) => {
                  return $.auth.mcp[id].tab;
                })}
              </TabsTrigger>
            );
          })}
        </TabsList>
        {examples.map(({ id }) => {
          return (
            <TabsContent key={id} value={id} className="contents">
              <McpIllustration
                client={client}
                logo={logo}
                example={id}
                target={t(($) => {
                  return $.auth.mcp[id].target;
                })}
              />
              <div className="row-start-3">
                <h1 className="text-xl font-semibold tracking-tight text-balance sm:text-[26px]">
                  {t(($) => {
                    return $.auth.mcp[id].title;
                  })}
                </h1>
                <p className="mt-1 text-[13px] text-muted-foreground sm:mt-2 sm:text-sm">
                  {t(($) => {
                    return id === "apps"
                      ? $.auth.mcp.approveApp
                      : $.auth.mcp.approveComputer;
                  })}
                </p>
                <ExamplePrompt
                  client={client}
                  prompt={t(($) => {
                    return $.auth.mcp[id].prompt;
                  })}
                />
              </div>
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
    <Card className="mt-3 px-3 py-2 sm:mt-5 sm:px-4 sm:py-3.5">
      <div className="mb-1 flex items-center justify-between gap-2">
        <span className="line-clamp-3 text-xs font-medium wrap-anywhere text-muted-foreground sm:text-[13px]">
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
                variant="quiet"
                size="xs"
                className="-mr-2 shrink-0 gap-1 text-xs"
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
      <p className="text-sm leading-relaxed select-text sm:text-[15px]">
        {prompt}
      </p>
    </Card>
  );
}

export function ContinueOnWeb() {
  const { t } = useTranslation();
  const navigate = useSet(detachedNavigateTo$);
  return (
    <Dialog>
      <DialogTrigger
        render={<Button variant="quiet" size="sm" className="self-center" />}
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
          <DialogTitle>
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
          <DialogClose render={<Button variant="outline" />}>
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
