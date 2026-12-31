import type { ReactNode } from "react";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { finishPhoneOnboarding$ } from "../../signals/onboarding/onboarding-actions.ts";
import { useTranslation } from "react-i18next";
import {
  Button,
  IconButton,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  surfaceVariants,
} from "@okouai/ui";
import { Laptop, Play, RefreshCw, Smartphone } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import type { RemoteDeviceConnection } from "@okouai/api-contracts/contracts/remote-devices";
import { ROUTES } from "../../signals/route-paths.ts";
import { invalidateRemoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { reloadBuiltinConnectors$ } from "../../signals/external/connectors.ts";
import {
  chooseDeveloperTarget$,
  developerApps,
  showingTaskPreview$,
  showTaskPreview$,
  type DeveloperApp,
  developerComputers$,
  developerConnectors$,
  developerGuide$,
  developerTarget$,
  finishDeveloperGuide$,
  navigateDeveloperGuide$,
} from "../../signals/onboarding/developer-guide.ts";
import { OnboardingConnectorSetup } from "../onboarding/onboarding-connectors.tsx";
import { ClientTabs, GuidePath } from "./developer-guide-visual.tsx";
import { PairingDemo, PhoneDemo } from "./developer-pairing.tsx";
import { TaskExamples } from "./developer-examples.tsx";
import {
  channelIosAppIllustrationImg,
  computerUseInstallIllustrationImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import { LinuxInstall } from "../okou-page/linux-install.tsx";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { DesktopDownload } from "../okou-page/computer-use-download-dialog.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import { useDeviceHost } from "../okou-page/remote-device-directory.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import {
  GuideRow,
  GuideDisclosure,
  SwitchDevice,
} from "./developer-guide-parts.tsx";

function TargetLayout({
  title,
  hint,
  ready,
  children,
}: {
  readonly title: string;
  readonly hint: string;
  readonly ready: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const { goal, client } = useGet(developerGuide$);
  const target = useGet(developerTarget$);
  const choose = useSet(chooseDeveloperTarget$);
  const go = useSet(navigateDeveloperGuide$);
  const finish = useSet(finishDeveloperGuide$);
  const preview = useGet(showingTaskPreview$) && ready;
  const show = useSet(showTaskPreview$);
  const phone = goal === "phone";
  const demo = target?.kind === "demo";
  const end = () => {
    if (demo) {
      choose(null);
    } else {
      finish();
    }
  };
  const endLabel = t(($) => {
    return demo
      ? $.onboarding.developer.endDemo
      : ready
        ? $.onboarding.developer.finish
        : $.onboarding.developer.later;
  });
  const scene = phone
    ? channelIosAppIllustrationImg
    : goal === "apps"
      ? noConnectorImg
      : computerUseInstallIllustrationImg;
  return (
    <OnboardingStepLayout
      currentStep={phone ? 1 : preview ? 4 : ready ? 3 : 2}
      totalSteps={phone ? 2 : 4}
      illustration={<GuidePath scene={scene} />}
      title={title}
      description={hint}
      onBack={() => {
        if (preview) {
          show(false);
        } else if (target) {
          choose(null);
        } else {
          go(goal === "phone" ? null : goal);
        }
      }}
      primaryLabel={
        preview
          ? t(($) => {
              return $.onboarding.developer.tryAnother;
            })
          : endLabel
      }
      onPrimary={
        preview
          ? () => {
              show(false);
            }
          : end
      }
      secondaryLabel={preview ? endLabel : undefined}
      onSecondary={preview ? end : undefined}
      primaryAction={
        preview ? undefined : (
          <Button
            type="button"
            variant="quiet"
            size="lg"
            className="max-sm:w-full"
            onClick={end}
          >
            {endLabel}
          </Button>
        )
      }
    >
      <div className="mx-auto grid w-full max-w-[640px] grid-cols-1 gap-3 wrap-anywhere sm:gap-4">
        {!phone && !target ? (
          <ClientTabs client={client}>
            <div className="grid min-w-0 grid-cols-1 gap-3 sm:gap-4">
              {children}
            </div>
          </ClientTabs>
        ) : (
          children
        )}
        {ready && !preview && (
          <Button
            size="lg"
            className="h-auto min-h-10 w-full py-2 whitespace-normal"
            onClick={() => {
              show(true);
            }}
          >
            <Play aria-hidden />
            {t(
              ($) => {
                return $.onboarding.developer.preview;
              },
              {
                client: t(($) => {
                  return $.onboarding.developer.clients[client];
                }),
              },
            )}
          </Button>
        )}
      </div>
    </OnboardingStepLayout>
  );
}

function Refresh({
  busy,
  refresh,
}: {
  readonly busy: boolean;
  readonly refresh: () => void;
}) {
  const { t } = useTranslation();
  return (
    <IconButton
      showTooltip
      aria-label={t(($) => {
        return $.onboarding.developer.refresh;
      })}
      className="-my-1.5 -mr-2.5 shrink-0 text-muted-foreground hover:text-foreground"
      onClick={refresh}
      aria-busy={busy}
      disabled={busy}
    >
      <RefreshCw
        aria-hidden
        size={16}
        className={busy ? "animate-spin" : undefined}
      />
    </IconButton>
  );
}

function TargetHeader({
  title,
  children,
}: {
  readonly title: string;
  readonly children: ReactNode;
}) {
  return (
    <div className="flex items-center justify-between gap-3">
      <h2 className="text-lg leading-6 font-medium">{title}</h2>
      {children}
    </div>
  );
}

function ComputerRow({
  id,
  name,
  connection,
  phone,
}: {
  readonly id: string;
  readonly name: string;
  readonly connection: RemoteDeviceConnection;
  readonly phone: boolean;
}) {
  const { t } = useTranslation();
  const host = useDeviceHost(connection);
  const choose = useSet(chooseDeveloperTarget$);
  const offline = host?.status === "offline";
  const unsupported =
    phone && !(connection.supportsAgent && connection.supportsTerminal);
  const online = host?.status === "online";
  return (
    <GuideRow
      inline
      icon={<Laptop size={22} />}
      title={name}
      hint={
        unsupported ? (
          t(($) => {
            return $.onboarding.developer.update;
          })
        ) : offline ? (
          t(($) => {
            return $.onboarding.developer.offline;
          })
        ) : online ? (
          <ConnectorEntryStatus
            tone="success"
            label={t(($) => {
              return $.remoteDevices.online;
            })}
          />
        ) : (
          t(($) => {
            return $.onboarding.developer.unknown;
          })
        )
      }
      onClick={
        unsupported || !online
          ? undefined
          : () => {
              return choose({ kind: "computer", id });
            }
      }
    />
  );
}

function PhoneHandoff({ name }: { readonly name: string }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const choose = useSet(chooseDeveloperTarget$);
  const navigate = useSet(detachedNavigateTo$);
  const [completion, complete] = useLoadableSet(finishPhoneOnboarding$);
  const busy = completion.state === "loading";
  const ready = completion.state === "hasData";
  const url = new URL(ROUTES.computers, window.location.origin).href;
  return (
    <OnboardingStepLayout
      currentStep={2}
      totalSteps={2}
      illustration={<GuidePath scene={channelIosAppIllustrationImg} />}
      title={t(($) => {
        return $.onboarding.developer.switchPhone;
      })}
      description={t(
        ($) => {
          return $.onboarding.developer.phoneSteps;
        },
        { name },
      )}
      primaryLabel={t(($) => {
        return ready
          ? $.onboarding.sourcesFirst.common.continue
          : $.onboarding.developer.finishPhone;
      })}
      primaryBusy={busy}
      primaryDisabled={busy}
      onBack={
        ready || busy
          ? undefined
          : () => {
              choose(null);
            }
      }
      onPrimary={() => {
        if (ready) {
          navigate(ROUTES.home, { replace: true });
        } else {
          detach(complete(signal), Reason.DomCallback);
        }
      }}
    >
      <div
        className={surfaceVariants({
          className:
            "mx-auto grid w-full max-w-[540px] justify-items-center gap-5 p-6 text-center sm:gap-6 sm:p-10",
        })}
      >
        {ready ? (
          <>
            <QRCodeSVG
              value={url}
              size={224}
              className="size-44 sm:size-56"
              marginSize={4}
              title={t(($) => {
                return $.remoteDevices.title;
              })}
            />
            <a
              href={url}
              className="text-sm font-medium wrap-anywhere underline"
            >
              {url}
            </a>
          </>
        ) : (
          <>
            <span className="grid size-16 place-items-center rounded-xl bg-nested-fill sm:size-20">
              <Laptop aria-hidden className="size-8 sm:size-10" />
            </span>
            <p className="max-w-full text-xl font-medium wrap-anywhere">
              {name}
            </p>
            <SwitchDevice disabled={busy} />
          </>
        )}
        <p className="max-w-sm text-sm leading-6 text-muted-foreground sm:text-base">
          {t(($) => {
            return $.onboarding.developer.phoneAccess;
          })}
        </p>
        {completion.state === "hasError" && (
          <p role="alert">
            {t(($) => {
              return $.shared.errorBoundary.title;
            })}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}

function ClientPrompt({
  name,
  icon,
  app,
}: {
  readonly name: string;
  readonly icon: ReactNode;
  readonly app?: DeveloperApp;
}) {
  const { t } = useTranslation();
  const { client: key } = useGet(developerGuide$);
  const client = t(($) => {
    return $.onboarding.developer.clients[key];
  });
  const preview = useGet(showingTaskPreview$);
  const demo = useGet(developerTarget$)?.kind === "demo";
  return (
    <TargetLayout
      ready
      title={t(
        ($) => {
          return preview
            ? $.onboarding.developer.example
            : demo
              ? $.onboarding.developer.demoTask
              : $.onboarding.developer.back;
        },
        { client },
      )}
      hint={t(
        ($) => {
          return preview || demo
            ? $.onboarding.developer.exampleHint
            : $.onboarding.developer.send;
        },
        { client },
      )}
    >
      <TaskExamples name={name} icon={icon} app={app} />
    </TargetLayout>
  );
}

function DeveloperInstall({ last = false }: { readonly last?: boolean }) {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 grid-cols-1 gap-4 sm:gap-5">
      <Tabs
        defaultValue="mac"
        className="min-w-0 [&_a]:h-auto [&_a]:min-h-9 [&_a]:max-w-full [&_a]:py-1.5 [&_a]:whitespace-normal [&_button]:max-w-full [&_button]:whitespace-normal"
      >
        <TabsList className="w-full">
          <TabsTrigger value="mac" className="grow">
            {t(($) => {
              return $.remoteDevices.mac;
            })}
          </TabsTrigger>
          <TabsTrigger value="linux" className="grow">
            {t(($) => {
              return $.remoteDevices.linux;
            })}
          </TabsTrigger>
        </TabsList>
        <TabsContent value="mac" className="mt-4 min-w-0">
          <div className="flex min-w-0 flex-wrap items-center gap-3 rounded-xl bg-nested-fill p-4">
            <div className="flex min-w-[180px] flex-1 items-center gap-3">
              <span
                aria-hidden
                className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border bg-card"
              >
                <Laptop size={18} />
              </span>
              <div className="min-w-0 flex-1">
                <p className="text-sm font-medium text-foreground">
                  {t(($) => {
                    return $.works.apps.desktop.macos;
                  })}
                </p>
                <p className="mt-0.5 text-xs leading-4 text-muted-foreground">
                  {t(($) => {
                    return $.works.apps.desktop.description;
                  })}
                </p>
              </div>
            </div>
            <DesktopDownload
              downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL}
              size="default"
            />
          </div>
          <PairingDemo platform="mac" />
        </TabsContent>
        <TabsContent value="linux" className="mt-4 min-w-0">
          <div className="rounded-xl bg-nested-fill p-4 [&_button]:h-auto [&_button]:min-h-8 [&_button]:py-1 [&_code]:border [&_code]:border-border [&_code]:bg-card">
            <LinuxInstall />
          </div>
          <PairingDemo platform="linux" />
        </TabsContent>
      </Tabs>
      <GuideDisclosure
        last={last}
        title={t(($) => {
          return $.onboarding.developer.accessQuestion;
        })}
      >
        {t(($) => {
          return $.onboarding.developer.access;
        })}
      </GuideDisclosure>
    </div>
  );
}

export function DeveloperComputerStep() {
  const { t } = useTranslation();
  const { goal } = useGet(developerGuide$);
  const target = useGet(developerTarget$);
  const computers = useLastLoadable(developerComputers$);
  const refresh = useSet(invalidateRemoteDeviceDirectory$);
  const go = useSet(navigateDeveloperGuide$);
  const phone = goal === "phone";
  if (target?.kind === "demo") {
    return phone ? (
      <PhoneDemo name={target.name} />
    ) : (
      <ClientPrompt name={target.name} icon={<Laptop size={22} />} />
    );
  }
  const rows = computers.state === "hasData" ? computers.data : [];
  const selected = rows.find((row) => {
    return target?.kind === "computer" && row.id === target.id;
  });
  if (selected) {
    return phone ? (
      <PhoneHandoff name={selected.name} />
    ) : (
      <ClientPrompt name={selected.name} icon={<Laptop size={22} />} />
    );
  }
  const phoneLink = !phone && (
    <div className="grid min-w-0 border-t border-divider pt-4">
      <Button
        variant="quiet"
        className="h-auto min-h-0 max-w-full justify-self-start gap-2 p-0 text-left whitespace-normal underline-offset-4 hover:bg-transparent hover:underline"
        onClick={() => {
          go("phone");
        }}
      >
        <Smartphone aria-hidden className="shrink-0" />
        {t(($) => {
          return $.onboarding.developer.oneComputer;
        })}
      </Button>
    </div>
  );
  return (
    <TargetLayout
      ready={false}
      title={t(($) => {
        return phone
          ? $.onboarding.sourcesFirst.computer.title
          : $.onboarding.developer.otherComputer;
      })}
      hint={t(($) => {
        return phone
          ? $.onboarding.developer.ownSetup
          : $.onboarding.developer.otherSetup;
      })}
    >
      <div
        className={surfaceVariants({
          className: "grid min-w-0 grid-cols-1 p-5 sm:p-6",
        })}
      >
        <TargetHeader
          title={t(($) => {
            return $.remoteDevices.title;
          })}
        >
          <Refresh busy={computers.state === "loading"} refresh={refresh} />
        </TargetHeader>
        {rows.length ? (
          <>
            <div className="-mx-2 grid min-w-0 grid-cols-1 divide-y divide-divider py-2">
              {rows.map((row) => {
                return <ComputerRow key={row.id} {...row} phone={phone} />;
              })}
            </div>
            <GuideDisclosure
              last={phone}
              title={t(($) => {
                return $.onboarding.developer.addComputer;
              })}
            >
              <div className="pt-1">
                <DeveloperInstall last />
              </div>
            </GuideDisclosure>
          </>
        ) : (
          <div className="mt-4 min-w-0 sm:mt-5">
            {computers.state === "hasError" && (
              <p role="alert" className="mb-4 text-sm text-muted-foreground">
                {t(($) => {
                  return $.remoteDevices.loadFailed;
                })}
              </p>
            )}
            <DeveloperInstall last={phone} />
          </div>
        )}
        {phoneLink}
      </div>
    </TargetLayout>
  );
}

export function DeveloperAppStep() {
  const { t } = useTranslation();
  const apps = useLastLoadable(developerConnectors$);
  const reload = useSet(reloadBuiltinConnectors$);
  const choose = useSet(chooseDeveloperTarget$);
  const target = useGet(developerTarget$);
  const items = apps.state === "hasData" ? apps.data : [];
  const slug = target?.kind === "app" ? target.slug : undefined;
  const selected = items.find((item) => {
    return item.slug === slug;
  });
  const refresh = <Refresh busy={apps.state === "loading"} refresh={reload} />;
  if (slug && selected?.connected) {
    return (
      <ClientPrompt
        name={selected.label}
        icon={<ConnectorIcon icon={selected.icon} size={24} />}
        app={slug}
      />
    );
  }
  return (
    <TargetLayout
      title={
        selected
          ? t(
              ($) => {
                return $.connectors.card.connectAria;
              },
              { connector: selected.label },
            )
          : t(($) => {
              return $.onboarding.developer.chooseApp;
            })
      }
      hint={t(($) => {
        return slug && selected
          ? $.onboarding.developer.tasks[slug]
          : $.onboarding.developer.appAccess;
      })}
      ready={false}
    >
      {!selected && (
        <TargetHeader
          title={t(($) => {
            return $.onboarding.developer.appsLabel;
          })}
        >
          {refresh}
        </TargetHeader>
      )}
      {apps.state !== "loading" && items.length === 0 && (
        <p role="alert">
          {t(($) => {
            return $.connectors.catalog.directory.builtinLoadFailed;
          })}
        </p>
      )}
      {selected && slug ? (
        <div
          className={surfaceVariants({
            className: "grid min-w-0 grid-cols-1 gap-4 p-5 sm:gap-5 sm:p-6",
          })}
        >
          <div>
            <TargetHeader
              title={t(($) => {
                return $.connectors.card.reviewPermissions;
              })}
            >
              {refresh}
            </TargetHeader>
            <p className="mt-1 text-sm leading-6 text-muted-foreground">
              {t(($) => {
                return $.onboarding.developer.permission;
              })}
            </p>
          </div>
          <OnboardingConnectorSetup
            variant="inline"
            catalog$={developerConnectors$}
            connectorSlugs={[slug]}
          />
        </div>
      ) : (
        developerApps.map((app) => {
          const item = items.find((candidate) => {
            return candidate.slug === app;
          });
          if (!item) {
            return null;
          }
          return (
            <GuideRow
              key={app}
              icon={<ConnectorIcon icon={item.icon} size={24} />}
              title={item.label}
              hint={
                <>
                  {t(($) => {
                    return $.onboarding.developer.tasks[app];
                  })}
                  {item.connected && (
                    <ConnectorEntryStatus
                      tone="success"
                      label={t(($) => {
                        return $.connectors.card.connected;
                      })}
                    />
                  )}
                </>
              }
              onClick={() => {
                return choose({ kind: "app", slug: app });
              }}
            />
          );
        })
      )}
    </TargetLayout>
  );
}
