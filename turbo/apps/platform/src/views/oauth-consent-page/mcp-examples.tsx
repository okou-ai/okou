import { useOAuthConsent } from "@clerk/react";
import {
  Button,
  cn,
  CopyButton,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  surfaceVariants,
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

const CLAUDE_CODE_CLIENT_ID =
  "https://claude.ai/oauth/claude-code-client-metadata";

// Clerk renders its OAuth consent header badges with crossOrigin="anonymous",
// which fails against static.okou.io on preview and staging origins where
// Access-Control-Allow-Origin is pinned to app.okou.ai. Use an inline SVG data
// URI of the same Anthropic mark so Clerk's badge renders on every origin.
const CLAUDE_CODE_CLERK_LOGO_DATA_URI = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(
  '<svg width="32" height="32" viewBox="0 0 32 32" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M6.27726 21.2801L12.574 17.7492L12.6799 17.4426L12.574 17.272H12.2671L11.2148 17.2072L7.61699 17.11L4.49672 16.9804L1.4737 16.8185L0.71308 16.6565L0 15.7171L0.0734697 15.2485L0.71308 14.8187L1.62928 14.8986L3.65399 15.0368L6.69215 15.2463L8.89621 15.3759L12.1613 15.7149H12.6799L12.7533 15.5055L12.5761 15.3759L12.4378 15.2463L9.29381 13.117L5.89047 10.8668L4.10777 9.57106L3.14403 8.91456L2.65784 8.29909L2.44824 6.95587L3.32338 5.99271L4.49889 6.07261L4.79924 6.15252L5.98987 7.06816L8.53319 9.0355L11.8544 11.4801L12.3406 11.8839L12.5351 11.7457L12.5588 11.6485L12.3406 11.2836L10.5341 8.02052L8.60666 4.70131L7.7488 3.32568L7.52191 2.50074C7.44196 2.16169 7.38362 1.87664 7.38362 1.52895L8.37977 0.177081L8.93078 0L10.2597 0.177081L10.8194 0.662978L11.6448 2.55041L12.9824 5.52193L15.0568 9.56242L15.664 10.761L15.9881 11.871L16.1091 12.21H16.3187V12.0157L16.4894 9.73951L16.8049 6.94507L17.1118 3.34944L17.2176 2.33662L17.719 1.12296L18.7151 0.46646L19.493 0.837899L20.1326 1.75354L20.044 2.34525L19.6637 4.81576L18.9182 8.68565L18.432 11.2771H18.7151L19.0392 10.9532L20.3509 9.21258L22.5549 6.45917L23.5273 5.36645L24.6618 4.15926L25.39 3.58483H26.7664L27.7799 5.09003L27.3261 6.64489L25.9086 8.44162L24.7331 9.9641L23.0476 12.2316L21.9953 14.0456L22.0925 14.1903L22.3432 14.1666L26.1506 13.3567L28.2077 12.9853L30.6624 12.5642L31.7731 13.0825L31.8941 13.6094L31.4576 14.687L28.8322 15.3349L25.753 15.9503L21.1677 17.0344L21.1115 17.0755L21.1763 17.1554L23.2421 17.3497L24.1259 17.3972H26.2889L30.3167 17.6974L31.369 18.3928L32 19.2436L31.8941 19.8915L30.2735 20.7164L28.0867 20.1981L22.9828 18.9845L21.2325 18.5483H20.9905V18.6929L22.4491 20.1182L25.122 22.5304L28.4692 25.6402L28.6399 26.409L28.2099 27.0158L27.7561 26.951L24.8152 24.7396L23.6807 23.7441L21.1115 21.5824H20.9408V21.8091L21.5329 22.6751L24.6596 27.3721L24.8217 28.8125L24.5948 29.2811L23.7845 29.564L22.8942 29.4021L21.0639 26.8344L19.1754 23.9428L17.652 21.3513L17.4661 21.4572L16.5672 31.134L16.1459 31.6286L15.1735 32L14.3632 31.3845L13.9331 30.389L14.3632 28.4217L14.8818 25.854L15.3031 23.8132L15.6834 21.2779L15.9103 20.4357L15.8952 20.3795L15.7094 20.4033L13.797 23.0271L10.8885 26.9553L8.58721 29.4172L8.03619 29.6353L7.0811 29.1408L7.16969 28.2575L7.70342 27.4715L10.8885 23.4223L12.8095 20.9129L14.0498 19.4639L14.0412 19.2544H13.9677L5.508 24.744L4.00189 24.9383L3.35364 24.3315L3.43359 23.3359L3.74043 23.012L6.28375 21.2628L6.2751 21.2714L6.27726 21.2801Z" fill="#C97D5D"/></svg>',
)}`;

const examples = ["computer", "agents", "files", "apps"] as const;

/**
 * The Claude Code metadata document omits the logo. Match its exact ID,
 * never a self-reported display name or a localhost redirect.
 */
export function fallbackMcpClientLogo(
  clientId: string | null | undefined,
): string | undefined {
  return clientId === CLAUDE_CODE_CLIENT_ID
    ? CLAUDE_CODE_CLERK_LOGO_DATA_URI
    : undefined;
}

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
  const logo =
    app?.oauthApplicationLogoUrl ||
    (app?.clientId === CLAUDE_CODE_CLIENT_ID
      ? settingsIcon("anthropic").url
      : undefined);

  return (
    <aside className="min-w-0 min-[52rem]:col-start-1 min-[52rem]:row-start-2">
      <Tabs
        defaultValue="computer"
        className="@container flex min-w-0 flex-col"
      >
        <TabsList
          variant="plain"
          indicator
          className="inline-flex h-auto w-fit max-w-full flex-wrap justify-start gap-1 @max-xs:grid @max-xs:w-full @max-xs:grid-cols-2"
          aria-label={t(($) => {
            return $.auth.mcp.examples;
          })}
        >
          {examples.map((id) => {
            return (
              <TabsTrigger
                key={id}
                value={id}
                className="h-auto min-h-8 min-w-0 px-2.5 py-1 text-sm font-normal whitespace-normal @sm:px-3"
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
              className="mt-5 flex min-w-0 flex-col gap-4"
            >
              <McpIllustration
                client={client}
                logo={logo}
                example={id}
                target={t(($) => {
                  return $.auth.mcp[id].target;
                })}
              />
              <h1 className="text-2xl leading-tight font-semibold tracking-tight text-balance text-foreground">
                {t(($) => {
                  return $.auth.mcp[id].title;
                })}
              </h1>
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
    <div
      className={cn(
        surfaceVariants(),
        "flex min-w-0 flex-col gap-2.5 rounded-2xl p-4",
      )}
    >
      <p className="text-sm leading-relaxed font-normal text-foreground select-text">
        {prompt}
      </p>
      <div className="flex items-center justify-between gap-3">
        <span className="text-sm leading-normal font-normal wrap-anywhere text-muted-foreground">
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
    </div>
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
            className="h-auto min-h-8 max-w-full text-sm font-normal whitespace-normal text-muted-foreground hover:text-foreground min-[52rem]:-ml-2.5"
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
