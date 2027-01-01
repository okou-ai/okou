import {
  dataRouterFamilyText,
  type DataRouterFamily,
} from "@okouai/api-contracts/contracts/data-router-tools";
import {
  shortcutActions,
  type ShortcutAction,
} from "@okouai/api-contracts/validators/keyboard-shortcuts";
import type { TFunction } from "i18next";
import type { DesktopComputer } from "../../../../lib/desktop-chat.ts";
import type { SettingsSection } from "../../../../signals/okou-page/settings/settings-dialog.ts";
import type {
  ChannelId,
  SettingId,
} from "../../../../signals/okou-page/settings/settings-search.ts";
import { OKOU_PAID_TOOL_IDS } from "../../../../signals/okou-page/settings/paid-tools.ts";
import { personalProviderTitle } from "./provider-ui-config.ts";
import { shortcutActionLabels } from "./shortcut-action-labels.ts";

/** What decides which settings a page shows right now. */
export interface SettingsFacts {
  readonly brandName: string;
  readonly isAdmin: boolean;
  readonly languages: boolean;
  readonly imagePreview: boolean;
  readonly antigravity: boolean;
  readonly grok: boolean;
  readonly families: readonly DataRouterFamily[];
  readonly hasShortcut: (action: ShortcutAction) => boolean;
  readonly mac: DesktopComputer | null | undefined;
  readonly billing: {
    readonly canBuyCredits: boolean;
    readonly canBuyConcurrency: boolean;
    readonly autoRechargeAllowed: boolean;
  } | null;
  readonly hiddenChannels: ReadonlySet<ChannelId>;
}

interface SearchableSetting {
  /** The row to land on. A tab has no row of its own. */
  readonly id: SettingId | null;
  readonly tab?: "instructions" | "proactive";
  readonly title: string;
  readonly terms?: readonly string[];
}

type PageSettings = (
  t: TFunction<"common">,
  locale: string,
  facts: SettingsFacts,
) => readonly (SearchableSetting | false)[];

const preference: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  return [
    {
      id: "theme",
      title: t(($) => {
        return $.settings.preferences.appearance.theme.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.appearance.theme.light;
        }),
        t(($) => {
          return $.settings.preferences.appearance.theme.dark;
        }),
        t(($) => {
          return $.settings.preferences.appearance.theme.system;
        }),
      ],
    },
    {
      id: "color-theme",
      title: t(($) => {
        return $.settings.preferences.appearance.colorTheme.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.appearance.colorTheme.description;
        }),
        ...Object.values(
          t(
            ($) => {
              return $.settings.preferences.appearance.colorTheme.options;
            },
            { returnObjects: true },
          ),
        ),
      ],
    },
    facts.languages && {
      id: "language",
      title: t(($) => {
        return $.settings.preferences.language.title;
      }),
      terms: Object.values(
        t(
          ($) => {
            return $.settings.preferences.language.options;
          },
          { returnObjects: true },
        ),
      ),
    },
    {
      id: "timezone",
      title: t(($) => {
        return $.settings.preferences.timezone.rowTitle;
      }),
    },
    {
      id: "email-updates",
      title: t(($) => {
        return $.settings.preferences.emailSubscription.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.emailSubscription.description;
        }),
      ],
    },
  ];
};

const myOkou: PageSettings = (t: TFunction<"common">) => {
  const sources = t(
    ($) => {
      return $.chat.agentSuggestions.forYou.sources;
    },
    { returnObjects: true },
  );
  return [
    {
      id: "morning-brief",
      tab: "proactive",
      title: t(($) => {
        return $.settings.preferences.morningBrief.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.morningBrief.description;
        }),
      ],
    },
    {
      id: "proactive-suggestions",
      tab: "proactive",
      title: t(($) => {
        return $.settings.preferences.proactiveSuggestions.title;
      }),
      terms: [
        t(($) => {
          return $.settings.dialog.sections.proactiveLearning.title;
        }),
        t(($) => {
          return $.myOkou.proactiveSettings.suggestions;
        }),
      ],
    },
    ...(["whatsNew", "offers", "systemUpdates"] as const).map((source) => {
      return {
        id: `source:${source}`,
        tab: "proactive",
        title: sources[source],
        terms: [
          t(($) => {
            return $.myOkou.proactiveSettings[source];
          }),
        ],
      } as const;
    }),
    {
      id: null,
      tab: "instructions",
      title: t(($) => {
        return $.myOkou.instructions;
      }),
      terms: [
        t(($) => {
          return $.myOkou.placeholder;
        }),
      ],
    },
  ];
};

const chat: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  return [
    {
      id: "default-model",
      title: t(($) => {
        return $.settings.preferences.chat.defaultModel.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.chat.defaultModel.description;
        }),
      ],
    },
    {
      id: "send-mode",
      title: t(($) => {
        return $.settings.preferences.send.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.send.enterDescription;
        }),
      ],
    },
    facts.imagePreview && {
      id: "image-preview",
      title: t(($) => {
        return $.settings.preferences.chat.imagePreview.title;
      }),
      terms: [
        t(($) => {
          return $.settings.preferences.chat.imagePreview.dialog;
        }),
        t(($) => {
          return $.settings.preferences.chat.imagePreview.sidebar;
        }),
      ],
    },
  ];
};

const tools: PageSettings = (t: TFunction<"common">, locale, facts) => {
  return [
    {
      id: "tool:image-generation",
      title: t(($) => {
        return $.settings.paidTools.tools["image-generation"].name;
      }),
      terms: [
        t(($) => {
          return $.settings.paidTools.tools["image-generation"].description;
        }),
        t(($) => {
          return $.settings.paidTools.imageModel.label;
        }),
      ],
    },
    {
      id: "tool:web-search",
      title: t(($) => {
        return $.settings.paidTools.tools["web-search"].name;
      }),
      terms: [
        t(($) => {
          return $.settings.paidTools.tools["web-search"].description;
        }),
      ],
    },
    ...facts.families
      .filter((family) => {
        return !OKOU_PAID_TOOL_IDS.has(family.id);
      })
      .map((family) => {
        return {
          id: `tool:${family.id}`,
          title: dataRouterFamilyText(family.title, locale, family.id),
          terms: [dataRouterFamilyText(family.description, locale, "")],
        } as const;
      }),
  ];
};

const debug: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  return [
    {
      id: "build-info",
      title: t(($) => {
        return $.settings.buildInfo.title;
      }),
    },
    {
      id: "connector-catalog",
      title: t(($) => {
        return $.settings.connectorCatalog.title;
      }),
    },
    facts.isAdmin && {
      id: "openrouter-preset",
      title: t(($) => {
        return $.settings.preferences.debug.openrouterPreset.title;
      }),
    },
    {
      id: "welcome-thread",
      title: t(($) => {
        return $.settings.preferences.debug.welcomeThread.title;
      }),
    },
    {
      id: "run-logs",
      title: t(($) => {
        return $.settings.preferences.debug.runLogs.title;
      }),
    },
    {
      id: "indexed-db",
      title: t(($) => {
        return $.settings.preferences.debug.indexedDb.title;
      }),
    },
  ];
};

const wallet: PageSettings = (t: TFunction<"common">) => {
  return [
    {
      id: "wallet-connection",
      title: t(($) => {
        return $.connectors.callback.linkLabel;
      }),
      terms: [
        t(($) => {
          return $.settings.wallet.description;
        }),
        t(($) => {
          return $.settings.wallet.cards.title;
        }),
      ],
    },
    {
      id: "wallet-transactions",
      title: t(($) => {
        return $.settings.wallet.transactions.title;
      }),
      terms: [
        t(($) => {
          return $.settings.wallet.transactions.requestsTitle;
        }),
      ],
    },
  ];
};

const shortcuts: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  const labels = shortcutActionLabels(t);
  return [
    ...shortcutActions.filter(facts.hasShortcut).map((action) => {
      return { id: `shortcut:${action}`, title: labels[action] } as const;
    }),
    { id: "shortcut:sendMessage", title: labels.sendMessage },
  ];
};

const appGeneral: PageSettings = (t: TFunction<"common">) => {
  return [
    {
      id: "keep-awake",
      title: t(($) => {
        return $.thisMac.keepAwake;
      }),
      terms: [
        t(($) => {
          return $.thisMac.awakeHint;
        }),
      ],
    },
    {
      id: "command-logs",
      title: t(($) => {
        return $.thisMac.commands;
      }),
      terms: [
        t(($) => {
          return $.thisMac.commandsHint;
        }),
      ],
    },
    {
      id: "app-version",
      title: t(($) => {
        return $.thisMac.about;
      }),
      terms: [
        t(($) => {
          return $.thisMac.product;
        }),
        t(($) => {
          return $.thisMac.updates;
        }),
      ],
    },
  ];
};

const computerUse: PageSettings = (
  t: TFunction<"common">,
  _locale,
  { mac },
) => {
  return [
    Boolean(
      mac?.permissionsReady && (mac.status !== "online" || mac.access),
    ) && {
      id: "computer-access",
      title: t(($) => {
        return $.remoteDevices.quickAccess;
      }),
      terms: [
        t(($) => {
          return $.thisMac.accessHint;
        }),
      ],
    },
    {
      id: "accessibility",
      title: t(($) => {
        return $.thisMac.accessibility;
      }),
      terms: [
        t(($) => {
          return $.thisMac.permissions;
        }),
        t(($) => {
          return $.thisMac.accessibilityHint;
        }),
      ],
    },
    {
      id: "screen-recording",
      title: t(($) => {
        return $.thisMac.recording;
      }),
      terms: [
        t(($) => {
          return $.thisMac.permissions;
        }),
        t(($) => {
          return $.thisMac.recordingHint;
        }),
      ],
    },
  ];
};

const general: PageSettings = (t: TFunction<"common">) => {
  const { profile, security, danger } = t(
    ($) => {
      return $.settings.workspace;
    },
    { returnObjects: true },
  );
  return [
    {
      id: "workspace-logo",
      title: profile.logo.title,
      terms: [profile.sectionTitle, profile.logo.description],
    },
    {
      id: "workspace-name",
      title: profile.name.title,
      terms: [profile.sectionTitle, profile.name.description],
    },
    {
      id: "verification",
      title: security.title,
      terms: [security.sectionTitle],
    },
    {
      id: "computer-limit",
      title: security.computerLimit,
      terms: [security.sectionTitle],
    },
    {
      id: "workspace-exit",
      title: danger.delete.title,
      terms: [danger.sectionTitle],
    },
  ];
};

const model: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  const terms = [
    t(($) => {
      return $.settings.models.personal.autoDescription;
    }),
    personalProviderTitle("claude-code-oauth-token", t),
    personalProviderTitle("codex-oauth-token", t),
  ];
  if (facts.antigravity) {
    terms.push(
      personalProviderTitle("antigravity", t),
      "Antigravity",
      "agy",
      "Gemini",
    );
  }
  if (facts.grok) {
    terms.push(personalProviderTitle("grok", t));
  }
  return [
    {
      id: "model-accounts",
      title: t(($) => {
        return $.settings.models.personal.autoTitle;
      }),
      terms,
    },
  ];
};

const billing: PageSettings = (
  t: TFunction<"common">,
  _locale,
  { billing: plan },
) => {
  const recharge = t(
    ($) => {
      return $.billing.autoRecharge;
    },
    { returnObjects: true },
  );
  return [
    {
      id: "current-plan",
      title: t(($) => {
        return $.billing.plans.sectionTitle;
      }),
    },
    {
      id: "payment-methods",
      title: t(($) => {
        return $.billing.paymentMethods.title;
      }),
      terms: [
        t(($) => {
          return $.billing.paymentMethods.description;
        }),
      ],
    },
    Boolean(plan?.canBuyCredits) && {
      id: "buy-credits",
      title: t(($) => {
        return $.billing.credits.title;
      }),
    },
    Boolean(plan?.autoRechargeAllowed) && {
      id: "auto-recharge",
      title: recharge.title,
      terms: [recharge.automaticTopUps, recharge.description],
    },
    Boolean(plan?.canBuyConcurrency) && {
      id: "concurrency",
      title: t(($) => {
        return $.computers.okou;
      }),
      terms: [
        t(($) => {
          return $.computers.limit;
        }),
        t(($) => {
          return $.computers.purchase;
        }),
      ],
    },
  ];
};

function channelNames(t: TFunction<"common">): Record<ChannelId, string> {
  return {
    slack: t(($) => {
      return $.works.slack.title;
    }),
    teams: t(($) => {
      return $.works.teams.title;
    }),
    discord: t(($) => {
      return $.works.discord.title;
    }),
    github: t(($) => {
      return $.works.github.title;
    }),
    feishu: t(($) => {
      return $.chat.origins.feishu;
    }),
    lark: t(($) => {
      return $.chat.origins.lark;
    }),
    telegram: t(($) => {
      return $.works.telegram.title;
    }),
    agentphone: t(($) => {
      return $.connectors.providerSettings.agentphone.phoneLabel;
    }),
    email: t(($) => {
      return $.works.email.title;
    }),
    whatsapp: t(($) => {
      return $.works.whatsapp.name;
    }),
    wechat: t(($) => {
      return $.works.wechat.name;
    }),
  };
}

const CHANNELS = [
  "slack",
  "teams",
  "discord",
  "github",
  "feishu",
  "lark",
  "telegram",
  "agentphone",
  "email",
  "whatsapp",
  "wechat",
] as const satisfies readonly ChannelId[];

const channels: PageSettings = (t: TFunction<"common">, _locale, facts) => {
  const { brandName } = facts;
  const names = channelNames(t);
  return [
    {
      id: "ios-app",
      title: t(
        ($) => {
          return $.works.apps.ios.title;
        },
        { brandName },
      ),
    },
    {
      id: "desktop-app",
      title: t(
        ($) => {
          return $.works.apps.desktop.title;
        },
        { brandName },
      ),
      terms: [
        t(($) => {
          return $.works.apps.desktop.macos;
        }),
      ],
    },
    ...CHANNELS.filter((channel) => {
      return !facts.hiddenChannels.has(channel);
    }).map((channel) => {
      return { id: `channel:${channel}`, title: names[channel] } as const;
    }),
  ];
};

/** A page that is one list or one table is found by its own name. */
const pageOnly: PageSettings = () => {
  return [];
};

/** The settings of each page, in the order the page shows them. */
const PAGE_SETTINGS = {
  preference,
  "my-okou": myOkou,
  chat,
  tools,
  debug,
  wallet,
  shortcuts,
  "app-general": appGeneral,
  "computer-use": computerUse,
  general,
  model,
  billing,
  channels,
  "this-mac": pageOnly,
  "chrome-extension": pageOnly,
  "access-history": pageOnly,
  people: pageOnly,
  computers: pageOnly,
  usage: pageOnly,
  "usage-records": pageOnly,
  invoices: pageOnly,
  skills: pageOnly,
} as const satisfies Record<SettingsSection, PageSettings>;

export function settingsOnPage(
  section: SettingsSection,
  t: TFunction<"common">,
  locale: string,
  facts: SettingsFacts,
): readonly SearchableSetting[] {
  const settings: PageSettings = PAGE_SETTINGS[section];
  return settings(t, locale, facts).filter((setting) => {
    return setting !== false;
  });
}
