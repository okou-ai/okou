import type { ScopeDiffResponse } from "@okouai/api-contracts/contracts/connector-schemas";
import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { useLoadable } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { PlatformConnectorCatalogStatusItem } from "../../../../signals/connector-domain.ts";

function ScopeDiffSection({
  label,
  marker,
  toneClassName,
  scopes,
}: {
  readonly label: string;
  readonly marker: "+" | "-";
  readonly toneClassName: string;
  readonly scopes: readonly string[];
}) {
  if (scopes.length === 0) {
    return null;
  }
  return (
    <div className="flex flex-col gap-1.5">
      <span className="text-xs font-medium text-muted-foreground">{label}</span>
      <ul className="flex flex-col gap-1">
        {scopes.map((scope) => {
          return (
            <li
              key={scope}
              className={`flex items-center gap-2 text-sm ${toneClassName}`}
            >
              <span>{marker}</span>
              <code className="rounded bg-muted px-1.5 py-0.5 text-xs">
                {scope}
              </code>
            </li>
          );
        })}
      </ul>
    </div>
  );
}

export function ScopeChanges({
  scopeDiff,
}: {
  readonly scopeDiff: ScopeDiffResponse;
}) {
  const { t } = useTranslation();
  return (
    <>
      <ScopeDiffSection
        label={t(($) => {
          return $.connectors.permissions.scopeReview.added;
        })}
        marker="+"
        toneClassName="text-emerald-600 dark:text-emerald-400"
        scopes={scopeDiff.addedScopes}
      />
      <ScopeDiffSection
        label={t(($) => {
          return $.connectors.permissions.scopeReview.removed;
        })}
        marker="-"
        toneClassName="text-red-600 dark:text-red-400"
        scopes={scopeDiff.removedScopes}
      />
    </>
  );
}

export function ScopeReview({
  diff$,
  children,
}: {
  readonly diff$: NonNullable<PlatformConnectorCatalogStatusItem["scopeDiff$"]>;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const scopeDiffLoadable = useLoadable(diff$);
  const scopeDiff =
    scopeDiffLoadable.state === "hasData" ? scopeDiffLoadable.data : null;
  return (
    <>
      {scopeDiffLoadable.state === "loading" ? (
        <LoadingSkeleton
          label={t(($) => {
            return $.connectors.permissions.scopeReview.loading;
          })}
          variant="rows"
        />
      ) : scopeDiff ? (
        <div className="flex flex-col gap-4">
          <p className="text-sm text-muted-foreground mac-window:select-text">
            {t(($) => {
              return $.connectors.permissions.scopeReview.description;
            })}
          </p>
          <ScopeChanges scopeDiff={scopeDiff} />
          {children}
        </div>
      ) : (
        <p className="text-sm text-muted-foreground mac-window:select-text">
          {t(($) => {
            return $.connectors.permissions.scopeReview.failed;
          })}
        </p>
      )}
    </>
  );
}
