import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Command,
  CommandEmpty,
  CommandInput,
  CommandItem,
  CommandList,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { brandName$ } from "../../../../signals/branding.ts";
import { thisMac$ } from "../../../../signals/desktop-computer.ts";
import { featureSwitches$ } from "../../../../signals/external/feature-switch.ts";
import { thirdPartySubscriptions$ } from "../../../../signals/external/third-party-subscriptions.ts";
import { imagePreviewMode$ } from "../../../../signals/image-preview-mode.ts";
import { availableLocalePreferences$ } from "../../../../signals/locale.ts";
import { orgPlanCapabilities$ } from "../../../../signals/okou-page/org-plan-capabilities.ts";
import { dataRouterCatalog$ } from "../../../../signals/okou-page/settings/paid-tools-catalog.ts";
import {
  openSettingsResult$,
  type SettingsDestination,
  type SettingsSection,
} from "../../../../signals/okou-page/settings/settings-dialog.ts";
import {
  inactiveSearchFact$,
  openedSettingsResult$,
  setSettingsSearchQuery$,
  settingsSearchQuery$,
  type ChannelId,
} from "../../../../signals/okou-page/settings/settings-search.ts";
import {
  editableShortcutPlatform$,
  shortcuts$,
} from "../../../../signals/okou-page/settings/user-preferences.ts";
import { isOrgAdmin$ } from "../../../../signals/org.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { PageScrollArea } from "../../../components/page-scroll-area.tsx";
import { personalAccountCard } from "./provider-ui-config.ts";
import {
  settingsOnPage,
  type SettingsFacts,
} from "./settings-search-entries.ts";
import { matchedParts, searchSettings } from "./settings-search-match.ts";

/** One page of Settings, as the navigation and search name it. */
export interface SettingsPage {
  readonly section: SettingsSection;
  readonly icon: (props: { size?: number; className?: string }) => ReactNode;
  readonly title: string;
  /** The title, with its group where two pages share one. */
  readonly label: string;
  readonly englishTitle: string;
  readonly description: string;
}

interface Result {
  readonly key: string;
  readonly page: SettingsPage;
  readonly destination: SettingsDestination;
  readonly title: string;
  readonly names: readonly string[];
  readonly terms: readonly string[];
}

/** Settings that are switched off for this person never show up as a result. */
function useSettingsFacts(searching: boolean): SettingsFacts {
  const features = useLastResolved(featureSwitches$);
  const locales =
    useLastResolved(
      searching ? availableLocalePreferences$ : inactiveSearchFact$,
    ) ?? [];
  const accounts = useLastResolved(
    searching ? thirdPartySubscriptions$ : inactiveSearchFact$,
  );
  const platform = useGet(editableShortcutPlatform$);
  const shortcuts = useGet(shortcuts$);
  const hiddenChannels = new Set<ChannelId>();
  if (!features?.[FeatureSwitchKey.FeishuIntegration]) {
    hiddenChannels.add("feishu");
  }
  if (!features?.[FeatureSwitchKey.LarkIntegration]) {
    hiddenChannels.add("lark");
  }
  if (!features?.[FeatureSwitchKey.WechatIntegration]) {
    hiddenChannels.add("wechat");
  }
  return {
    brandName: useGet(brandName$),
    isAdmin: useLastResolved(isOrgAdmin$) ?? false,
    languages: locales.some((locale) => {
      return locale !== "en-US";
    }),
    imagePreview: useGet(imagePreviewMode$) !== null,
    antigravity:
      personalAccountCard(
        accounts?.subscriptions.filter((account) => {
          return account.type === "antigravity";
        }),
        features?.[FeatureSwitchKey.GeminiAntigravity] === true,
      ) !== null,
    grok:
      personalAccountCard(
        accounts && (accounts.grokAccounts ?? []),
        features?.[FeatureSwitchKey.GrokSubscription] === true,
      ) !== null,
    families:
      useLastResolved(searching ? dataRouterCatalog$ : inactiveSearchFact$) ??
      [],
    hasShortcut: (action) => {
      return Boolean(platform || shortcuts[action].binding);
    },
    mac: useGet(thisMac$),
    billing:
      useLastResolved(searching ? orgPlanCapabilities$ : inactiveSearchFact$) ??
      null,
    hiddenChannels,
  };
}

function useSettingsResults(
  pages: readonly SettingsPage[],
  query: string,
): readonly Result[] {
  const { t, i18n } = useTranslation();
  const facts = useSettingsFacts(query.length > 0);
  if (!query) {
    return [];
  }
  const locale = i18n.resolvedLanguage ?? i18n.language;
  // Guides and teammates often use the English name, so it works in every
  // language.
  const english = i18n.getFixedT("en-US", "common");
  const results = pages.flatMap((page): Result[] => {
    const { section } = page;
    const englishSettings = settingsOnPage(section, english, "en-US", facts);
    return [
      {
        key: section,
        page,
        destination: { section },
        title: page.label,
        names: [page.title, page.englishTitle],
        terms: [page.label, page.description],
      },
      ...settingsOnPage(section, t, locale, facts).map(
        ({ id, tab, title, terms = [] }) => {
          const englishTitles = englishSettings
            .filter((setting) => {
              return setting.id === id && setting.tab === tab;
            })
            .map((setting) => {
              return setting.title;
            });
          return {
            key: `${section}/${id ?? tab}`,
            page,
            destination: { section, setting: id, tab },
            title,
            names: [title, ...englishTitles],
            terms,
          };
        },
      ),
    ];
  });
  return searchSettings(results, query);
}

function MatchedName({
  name,
  query,
}: {
  readonly name: string;
  readonly query: string;
}) {
  return matchedParts(name, query).map(({ start, text, matched }) => {
    return matched ? (
      <mark key={start} className="bg-transparent font-medium text-foreground">
        {text}
      </mark>
    ) : (
      text
    );
  });
}

function SettingsResults({
  results,
  currentSection,
  query,
}: {
  readonly results: readonly Result[];
  readonly currentSection: SettingsSection;
  readonly query: string;
}) {
  const { t } = useTranslation();
  const open = useSet(openSettingsResult$);
  const opened = useGet(openedSettingsResult$);
  const signal = useGet(pageSignal$);
  return (
    <CommandList
      aria-label={t(($) => {
        return $.settings.dialog.search;
      })}
      className="flex max-h-none flex-col gap-1 overflow-visible"
    >
      {results.map(({ key, page, destination, title }) => {
        const Icon = page.icon;
        // The page can change under the results, through a link on it.
        const current =
          opened === key && destination.section === currentSection;
        return (
          <CommandItem
            key={key}
            value={key}
            aria-current={current ? "true" : undefined}
            className={cn(
              "gap-2 px-2 py-1.5 text-sidebar-foreground",
              current && "bg-state-selected",
            )}
            onClick={() => {
              detach(open(key, destination, signal), Reason.DomCallback);
            }}
          >
            <Icon size={16} className="mt-0.5 shrink-0 self-start opacity-50" />
            <span className="flex min-w-0 flex-col">
              <span className="line-clamp-2 leading-5 wrap-anywhere">
                <MatchedName name={title} query={query} />
              </span>
              {key !== destination.section && (
                <span className="truncate text-xs text-muted-foreground">
                  {page.label}
                </span>
              )}
            </span>
          </CommandItem>
        );
      })}
      {results.length === 0 && (
        <CommandEmpty className="px-2 text-left">
          {t(($) => {
            return $.sidebar.noResults;
          })}
        </CommandEmpty>
      )}
    </CommandList>
  );
}

/**
 * The left column of Settings on a wide frame. The field stays put, and what it
 * finds takes the place of the navigation under it.
 */
export function SettingsSearch({
  pages,
  currentSection,
  children,
}: {
  readonly pages: readonly SettingsPage[];
  readonly currentSection: SettingsSection;
  /** The navigation, shown while there is nothing to search for. */
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const value = useGet(settingsSearchQuery$);
  const setValue = useSet(setSettingsSearchQuery$);
  const query = value.trim();
  const results = useSettingsResults(pages, query);
  const label = t(($) => {
    return $.settings.dialog.search;
  });
  return (
    <Command
      mode="none"
      filteredItems={results.map((result) => {
        return result.key;
      })}
      autoHighlight="always"
      loopFocus
      value={value}
      onValueChange={(next, details) => {
        // Opening a result keeps the search, so the next one is a click away.
        if (details.reason === "item-press") {
          details.cancel();
          return;
        }
        setValue(next);
      }}
      className="hidden h-auto w-52 shrink-0 rounded-none border-r border-r-gray-400 bg-background sm:flex"
    >
      <div className="shrink-0 px-3 pt-4 pb-1">
        <CommandInput
          aria-label={label}
          placeholder={label}
          wrapperClassName="pl-[7px]"
          className="text-ellipsis"
          clearLabel={t(($) => {
            return $.workflows.list.clearSearch;
          })}
          onKeyDown={(event) => {
            // The first Escape clears the search, the next one closes Settings.
            if (event.key === "Escape" && value) {
              event.stopPropagation();
              setValue("");
            }
          }}
        />
      </div>
      {query ? (
        <PageScrollArea key="results" className="scroll-py-6 px-3 pt-2 pb-4">
          <SettingsResults
            results={results}
            currentSection={currentSection}
            query={query}
          />
        </PageScrollArea>
      ) : (
        <PageScrollArea key="navigation" className="px-3 pt-2 pb-4">
          {children}
        </PageScrollArea>
      )}
    </Command>
  );
}
