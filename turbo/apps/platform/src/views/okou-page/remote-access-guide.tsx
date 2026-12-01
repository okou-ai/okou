import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowRight,
  BookOpenText,
  Cable,
  ChevronDown,
  ChevronRight,
  KeyRound,
  MessageSquareText,
  Network,
  ShieldCheck,
  type LucideIcon,
} from "lucide-react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  CopyButton,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  surfaceVariants,
} from "@okouai/ui";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import {
  remoteAccessGuideTab$,
  selectRemoteAccessGuideTab$,
} from "../../signals/remote-access-guide.ts";
import { RemoteDialogFooter } from "./remote-form-footer.tsx";

function GuideStep({
  number,
  title,
  description,
  children,
}: {
  readonly number: number;
  readonly title: string;
  readonly description: string;
  readonly children?: ReactNode;
}) {
  return (
    <li className="flex items-start gap-3">
      <span
        aria-hidden
        className="grid size-6 shrink-0 place-items-center rounded-full border border-divider bg-gray-50 text-xs font-medium"
      >
        {number}
      </span>
      <div className="min-w-0">
        <h3 className="text-sm font-semibold leading-6">{title}</h3>
        <p className="text-sm text-muted-foreground">{description}</p>
        {children}
      </div>
    </li>
  );
}

function GuidePrompt({
  label,
  text,
}: {
  readonly label: string;
  readonly text: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="group"
      aria-label={label}
      className="flex items-center justify-between gap-3 rounded-xl border border-divider bg-gray-50 p-3"
    >
      <div className="min-w-0">
        <p className="mb-1 flex items-center gap-2 text-xs text-muted-foreground">
          <MessageSquareText size={14} aria-hidden />
          {label}
        </p>
        <p className="text-sm wrap-anywhere">{text}</p>
      </div>
      <CopyButton
        text={text}
        showTooltip={false}
        aria-label={t(($) => {
          return $.onboarding.sourcesFirst.skills.copyPrompt;
        })}
      />
    </div>
  );
}

function QuickStart() {
  const { t } = useTranslation();
  const selectTab = useSet(selectRemoteAccessGuideTab$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const device = devices?.find((item) => {
    return item.connections.some((connection) => {
      return connection.kind === "ssh";
    });
  });
  const example = t(
    ($) => {
      return $.remoteAccessGuide.example;
    },
    {
      device:
        device?.displayName ??
        t(($) => {
          return $.remoteAccessGuide.exampleDevice;
        }),
    },
  );
  return (
    <div className="grid gap-4">
      <GuidePrompt
        label={t(($) => {
          return $.remoteAccessGuide.setupPromptLabel;
        })}
        text={t(($) => {
          return $.remoteAccessGuide.setupPrompt;
        })}
      />
      <ol className="grid gap-4">
        <GuideStep
          number={1}
          title={t(($) => {
            return $.remoteAccessGuide.addDevice;
          })}
          description={t(
            ($) => {
              return $.remoteAccessGuide.addDeviceHelp;
            },
            {
              devices: t(($) => {
                return $.remoteAccessDirectory.devices;
              }),
              add: t(($) => {
                return $.remoteDevices.add;
              }),
            },
          )}
        />
        <GuideStep
          number={2}
          title={t(($) => {
            return $.remoteAccessGuide.chooseConnection;
          })}
          description={t(
            ($) => {
              return $.remoteAccessGuide.connectionHelp;
            },
            {
              add: t(($) => {
                return $.remoteDevices.addConnection;
              }),
            },
          )}
        >
          <Button
            variant="quiet"
            size="sm"
            className="mt-1 -ml-2 h-auto gap-1 px-2 py-1 text-xs"
            onClick={() => {
              return selectTab("reference");
            }}
          >
            {t(($) => {
              return $.remoteAccessGuide.seeConnections;
            })}
            <ChevronRight aria-hidden />
          </Button>
        </GuideStep>
        <GuideStep
          number={3}
          title={t(($) => {
            return $.remoteAccessGuide.askInChat;
          })}
          description={t(
            ($) => {
              return $.remoteAccessGuide.chatHelp;
            },
            {
              allow: t(($) => {
                return $.remoteDevices.allowOneHour;
              }),
            },
          )}
        />
      </ol>
      <GuidePrompt
        label={t(($) => {
          return $.remoteAccessGuide.exampleLabel;
        })}
        text={example}
      />
    </div>
  );
}

function Topic({
  icon: Icon,
  title,
  children,
  open,
}: {
  readonly icon: LucideIcon;
  readonly title: string;
  readonly children: ReactNode;
  readonly open?: boolean;
}) {
  return (
    <details className="group" open={open}>
      <summary className="flex min-h-11 list-none items-center gap-3 rounded-lg px-2 py-2 text-sm font-medium hover:bg-gray-50 [&::-webkit-details-marker]:hidden">
        <Icon size={16} aria-hidden />
        {title}
        <ChevronDown
          size={14}
          aria-hidden
          className="ml-auto shrink-0 text-muted-foreground group-open:rotate-180"
        />
      </summary>
      <div className="pb-4 pl-9 pr-2 text-sm text-muted-foreground">
        {children}
      </div>
    </details>
  );
}

function Reference() {
  const { t } = useTranslation();
  const phoneUse =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.PhoneUse];
  const methods = [
    [
      t(($) => {
        return $.ssh.label;
      }),
      t(($) => {
        return $.remoteControlSetup.sshDescription;
      }),
    ],
    [
      t(($) => {
        return $.vnc.label;
      }),
      t(($) => {
        return $.remoteControlSetup.vncDescription;
      }),
    ],
    [
      t(($) => {
        return $.remoteControlSetup.computerUse;
      }),
      t(($) => {
        return $.remoteControlSetup.computerUseDescription;
      }),
    ],
  ];
  if (phoneUse) {
    methods.push([
      t(($) => {
        return $.remoteDevices.ios;
      }),
      t(($) => {
        return $.chat.phoneUse.setupDescription;
      }),
    ]);
  }
  return (
    <div className="divide-y divide-divider">
      <Topic
        icon={Cable}
        title={t(($) => {
          return $.remoteAccessGuide.connectionTypes;
        })}
        open
      >
        <dl className="grid gap-3 sm:grid-cols-2">
          {methods.map(([label, description]) => {
            return (
              <div key={label}>
                <dt className="font-medium text-foreground">{label}</dt>
                <dd>{description}</dd>
              </div>
            );
          })}
        </dl>
      </Topic>
      <Topic
        icon={ShieldCheck}
        title={t(($) => {
          return $.remoteAccessGuide.deviceAccess;
        })}
      >
        {t(
          ($) => {
            return $.remoteAccessGuide.accessHelp;
          },
          {
            always: t(($) => {
              return $.authorization.permission.durationOptions.always;
            }),
            off: t(($) => {
              return $.remoteDevices.off;
            }),
          },
        )}
      </Topic>
      <Topic
        icon={Network}
        title={t(($) => {
          return $.remoteControlSetup.networkTitle;
        })}
      >
        {t(
          ($) => {
            return $.remoteAccessGuide.networkHelp;
          },
          {
            add: t(($) => {
              return $.remoteControlSetup.addNetwork;
            }),
            networks: t(($) => {
              return $.remoteControlSetup.networkTitle;
            }),
            direct: t(($) => {
              return $.remoteControlSetup.direct;
            }),
          },
        )}
      </Topic>
      <Topic
        icon={KeyRound}
        title={t(($) => {
          return $.connectors.catalog.remoteControl.credentials;
        })}
      >
        {t(($) => {
          return $.remoteAccessGuide.credentialHelp;
        })}
      </Topic>
    </div>
  );
}

const guideTabClassName =
  "rounded-none border-b border-transparent px-0 data-active:border-foreground data-active:bg-transparent data-active:shadow-none not-data-active:hover:bg-transparent focus-visible:ring-inset";

export function RemoteAccessGuide() {
  const { t } = useTranslation();
  const tab = useGet(remoteAccessGuideTab$);
  const selectTab = useSet(selectRemoteAccessGuideTab$);
  const title = t(($) => {
    return $.remoteAccessGuide.title;
  });
  return (
    <Dialog
      onOpenChange={(open) => {
        if (open) {
          selectTab("start");
        }
      }}
    >
      <DialogTrigger
        className={surfaceVariants({
          interactive: true,
          className:
            "flex min-h-12 w-full items-center gap-3 px-3 py-2 text-left focus-visible:ring-2 focus-visible:ring-ring",
        })}
      >
        <span className="grid size-8 shrink-0 place-items-center rounded-lg bg-nested-fill">
          <BookOpenText size={18} aria-hidden />
        </span>
        <span className="min-w-0 text-sm font-semibold">
          {t(($) => {
            return $.remoteAccessGuide.bannerTitle;
          })}
        </span>
        <span className="hidden text-sm text-muted-foreground @2xl:inline">
          {t(($) => {
            return $.remoteAccessGuide.bannerDescription;
          })}
        </span>
        <span className="ml-auto flex shrink-0 items-center gap-1.5 text-sm font-medium">
          {t(($) => {
            return $.remoteAccessGuide.viewGuide;
          })}
          <ArrowRight size={14} aria-hidden />
        </span>
      </DialogTrigger>
      <DialogContent
        maxWidth={560}
        height={600}
        scrollable={false}
        contentClassName="flex flex-col p-4 sm:p-6"
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      >
        <DialogHeader className="shrink-0 pr-7 text-left">
          <DialogTitle className="flex items-center gap-2">
            <span className="grid size-8 shrink-0 place-items-center rounded-lg bg-gray-50">
              <BookOpenText size={18} aria-hidden />
            </span>
            {title}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteAccessGuide.intro;
            })}
          </DialogDescription>
        </DialogHeader>
        <Tabs
          className="flex min-h-0 flex-1 flex-col gap-3"
          value={tab}
          onValueChange={selectTab}
        >
          <TabsList
            aria-label={title}
            className="w-full shrink-0 justify-start gap-5 rounded-none border-b border-divider bg-transparent p-0"
          >
            <TabsTrigger value="start" className={guideTabClassName}>
              {t(($) => {
                return $.remoteAccessGuide.quickStart;
              })}
            </TabsTrigger>
            <TabsTrigger value="reference" className={guideTabClassName}>
              {t(($) => {
                return $.remoteAccessGuide.reference;
              })}
            </TabsTrigger>
          </TabsList>
          <TabsContent
            value="start"
            render={<DialogBody />}
            className="[scrollbar-gutter:stable]"
          >
            <QuickStart />
          </TabsContent>
          <TabsContent
            value="reference"
            render={<DialogBody />}
            className="[scrollbar-gutter:stable]"
          >
            <Reference />
          </TabsContent>
        </Tabs>
        <RemoteDialogFooter>
          <DialogClose render={<Button size="sm" />}>
            {t(($) => {
              return $.remoteAccessGuide.done;
            })}
          </DialogClose>
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
