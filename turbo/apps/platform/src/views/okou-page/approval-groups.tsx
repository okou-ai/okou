import { Collapsible } from "@base-ui/react/collapsible";
import type { ChatActionDialog } from "@okouai/api-contracts/contracts/chat-actions";
import {
  ChevronDown,
  File,
  Link2,
  Monitor,
  Network,
  Server,
  Smartphone,
  Terminal,
} from "lucide-react";
import { useTranslation } from "react-i18next";

type Groups = NonNullable<ChatActionDialog["groups"]>;

const icons = {
  connector: Link2,
  file: File,
  monitor: Monitor,
  network: Network,
  server: Server,
  phone: Smartphone,
  terminal: Terminal,
} as const;

function isIcon(name: string): name is keyof typeof icons {
  return Object.hasOwn(icons, name);
}

function DetailIcon({ name }: { name?: string }) {
  const Icon = name && isIcon(name) && icons[name];
  return Icon ? (
    <Icon
      size={16}
      className="mt-0.5 shrink-0 text-muted-foreground"
      aria-hidden
    />
  ) : null;
}

// Device names and group titles can repeat within the same request.
function keyed<T>(rows: T[]) {
  const occurrences = new Map<string, number>();
  return rows.map((row) => {
    const name = JSON.stringify(row);
    const n = occurrences.get(name) ?? 0;
    occurrences.set(name, n + 1);
    return { row, key: name + ":" + n };
  });
}

function Items({ items }: { items: Groups[number]["items"] }) {
  return (
    <ul>
      {keyed(items).map(({ row: item, key }) => {
        return (
          <li key={key} className="flex gap-2 py-1.5">
            <DetailIcon name={item.icon} />
            <div className="min-w-0">
              {item.label}
              {item.description && (
                <p className="text-muted-foreground">{item.description}</p>
              )}
            </div>
          </li>
        );
      })}
    </ul>
  );
}

export function ApprovalGroups({ groups }: { groups: Groups }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-3 text-sm wrap-anywhere">
      {keyed(groups).map(({ row: group, key }) => {
        const count = group.previewCount || group.items.length;
        return (
          <Collapsible.Root
            key={key}
            defaultOpen={group.previewCount > 0}
            className="rounded-xl border border-border bg-muted/40"
          >
            <Collapsible.Trigger className="flex w-full items-start gap-2.5 rounded-xl p-3 text-left hover:bg-state-hover aria-expanded:[&>svg:last-child]:rotate-180">
              <DetailIcon name={group.icon} />
              <span className="min-w-0 flex-1">
                <span className="font-semibold">{group.title}</span>
                {group.description && (
                  <span className="mt-0.5 block text-muted-foreground">
                    {group.description}
                  </span>
                )}
              </span>
              <ChevronDown
                size={16}
                className="mt-0.5 shrink-0 text-muted-foreground"
                aria-hidden
              />
            </Collapsible.Trigger>
            <Collapsible.Panel className="mx-3 border-t border-border py-1.5">
              <Items items={group.items.slice(0, count)} />
              {group.items.length > count && (
                <Collapsible.Root>
                  <Collapsible.Panel>
                    <Items items={group.items.slice(count)} />
                  </Collapsible.Panel>
                  <Collapsible.Trigger className="group/more flex items-center gap-1 rounded-lg py-1.5 text-xs font-medium text-muted-foreground hover:text-foreground">
                    <span className="group-aria-expanded/more:hidden">
                      {t(($) => {
                        return $.chat.resources.showMore;
                      })}{" "}
                      (+{group.items.length - count})
                    </span>
                    <span className="hidden group-aria-expanded/more:inline">
                      {t(($) => {
                        return $.chat.resources.collapse;
                      })}
                    </span>
                    <ChevronDown
                      size={14}
                      className="group-aria-expanded/more:rotate-180"
                      aria-hidden
                    />
                  </Collapsible.Trigger>
                </Collapsible.Root>
              )}
            </Collapsible.Panel>
          </Collapsible.Root>
        );
      })}
    </div>
  );
}
