import { Badge } from "@okouai/ui";
import {
  Globe,
  HeartPulse,
  LockKeyhole,
  Scale,
  ShieldCheck,
  type LucideIcon,
} from "lucide-react";
import { useTranslation } from "react-i18next";

/**
 * The compliance section of the public security page. Only the English page
 * carries it, so every locale links there rather than to a page without it.
 */
const COMPLIANCE_STATUS_URL =
  "https://www.okou.ai/en/security#security-compliance-title";

/** A framework and its status, as the public security page states them. */
interface ComplianceItem {
  readonly icon: LucideIcon;
  readonly name: string;
  readonly status: string;
}

function useComplianceItems(): readonly ComplianceItem[] {
  const { t } = useTranslation();
  const inProgress = t(($) => {
    return $.shared.compliance.status.inProgress;
  });
  const compliant = t(($) => {
    return $.shared.compliance.status.compliant;
  });
  const aligned = t(($) => {
    return $.shared.compliance.status.aligned;
  });

  return [
    {
      icon: ShieldCheck,
      name: t(($) => {
        return $.shared.compliance.frameworks.soc2;
      }),
      status: inProgress,
    },
    {
      icon: Scale,
      name: t(($) => {
        return $.shared.compliance.frameworks.ccpa;
      }),
      status: compliant,
    },
    {
      icon: Globe,
      name: t(($) => {
        return $.shared.compliance.frameworks.gdpr;
      }),
      status: compliant,
    },
    {
      icon: HeartPulse,
      name: t(($) => {
        return $.shared.compliance.frameworks.hipaa;
      }),
      status: aligned,
    },
    {
      icon: LockKeyhole,
      name: t(($) => {
        return $.shared.compliance.frameworks.iso27001;
      }),
      status: aligned,
    },
  ];
}

function groupByStatus(
  items: readonly ComplianceItem[],
): readonly ComplianceItem[] {
  const groups = new Map<string, ComplianceItem>();
  for (const item of items) {
    const group = groups.get(item.status);
    groups.set(
      item.status,
      group ? { ...group, name: `${group.name}, ${item.name}` } : item,
    );
  }
  return [...groups.values()];
}

/** The heading every compliance block is announced by. */
export function useComplianceTitle(): string {
  const { t } = useTranslation();
  return t(($) => {
    return $.shared.compliance.title;
  });
}

/** Opens the compliance section of the public security page. */
export function SecurityDetailsLink() {
  const { t } = useTranslation();
  return (
    <a
      className="text-xs text-brand-text hover:text-brand-text-hover"
      href={COMPLIANCE_STATUS_URL}
      target="_blank"
      rel="noopener noreferrer"
    >
      {t(($) => {
        return $.shared.compliance.link;
      })}
    </a>
  );
}

/**
 * The five frameworks as status badges. Onboarding and the chat home show the
 * same list, so the claims cannot drift apart between the two surfaces.
 *
 * `quiet` renders compact, unboxed footer text with subdued icons and statuses.
 */
export function ComplianceBadges({
  className,
  quiet = false,
  grouped = false,
}: {
  className?: string;
  quiet?: boolean;
  /** Frameworks that share a status share one item, so a narrow row fits. */
  grouped?: boolean;
}) {
  const all = useComplianceItems();
  const items = grouped ? groupByStatus(all) : all;
  const Item = quiet ? "span" : Badge;

  return (
    <ul className={className}>
      {items.map((item) => {
        return (
          <li key={item.name} className={quiet ? "flex" : undefined}>
            <Item
              className={
                quiet
                  ? "inline-flex items-center gap-1.5 whitespace-nowrap text-[11px] leading-4 text-gray-700"
                  : "text-xs text-muted-foreground"
              }
            >
              <item.icon
                className={
                  quiet
                    ? "size-3 shrink-0 text-muted-foreground"
                    : "text-foreground"
                }
                aria-hidden="true"
              />
              <span className={quiet ? "font-medium text-gray-800" : undefined}>
                {item.name}
              </span>
              <span
                className={quiet ? undefined : "font-medium text-foreground"}
              >
                {item.status}
              </span>
            </Item>
          </li>
        );
      })}
    </ul>
  );
}
