import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { useLastResolved, useLoadable } from "ccstate-react";
import { Button } from "@okouai/ui";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { useTranslation } from "react-i18next";
import { ConnectorIcon } from "./connector-icons.tsx";
import {
  builtinConnectorScopeDiff$,
  builtinConnectorScopeReviewCatalogItem$,
  type BuiltinConnectorScopeReviewSelection,
} from "../../../../signals/okou-page/settings/connectors.ts";

interface ScopeReviewModalProps {
  selection: BuiltinConnectorScopeReviewSelection;
  onClose: () => void;
  onReconnect: (selection: BuiltinConnectorScopeReviewSelection) => void;
}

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

export function ScopeReviewModal({
  selection,
  onClose,
  onReconnect,
}: ScopeReviewModalProps) {
  const { t } = useTranslation();
  const scopeDiffLoadable = useLoadable(builtinConnectorScopeDiff$);
  const catalogItem = useLastResolved(builtinConnectorScopeReviewCatalogItem$);
  const scopeDiff =
    scopeDiffLoadable.state === "hasData" ? scopeDiffLoadable.data : null;
  const connector =
    catalogItem?.slug === selection.connectorSlug ? catalogItem : undefined;

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        return !open && onClose();
      }}
    >
      <DialogContent maxWidth="md" aria-describedby={undefined}>
        <DialogHeader>
          <div className="flex items-center gap-3">
            <div className="flex h-5 w-5 shrink-0 items-center justify-center">
              <ConnectorIcon icon={connector?.icon} size={20} />
            </div>
            <DialogTitle>
              {t(
                ($) => {
                  return $.connectors.permissions.scopeReview.title;
                },
                { connector: connector?.label ?? selection.connectorSlug },
              )}
            </DialogTitle>
          </div>
        </DialogHeader>

        {scopeDiffLoadable.state === "loading" ? (
          <LoadingSkeleton
            label={t(($) => {
              return $.connectors.permissions.scopeReview.loading;
            })}
            variant="rows"
          />
        ) : scopeDiff ? (
          <div className="flex flex-col gap-4">
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return $.connectors.permissions.scopeReview.description;
              })}
            </p>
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
            <div className="flex gap-2 pt-2">
              <Button
                type="button"
                onClick={() => {
                  return onReconnect(selection);
                }}
                className="flex-1"
              >
                {t(($) => {
                  return $.connectors.actions.reconnect;
                })}
              </Button>
              <Button type="button" variant="outline" onClick={onClose}>
                {t(($) => {
                  return $.connectors.actions.close;
                })}
              </Button>
            </div>
          </div>
        ) : (
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.connectors.permissions.scopeReview.failed;
            })}
          </p>
        )}
      </DialogContent>
    </Dialog>
  );
}
