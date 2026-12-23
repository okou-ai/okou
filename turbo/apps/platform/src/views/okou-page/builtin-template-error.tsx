import { Button } from "@okouai/ui";
import { useLoadableState, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  builtinTemplateCatalog$,
  refreshBuiltinTemplateCatalog$,
} from "../../signals/external/builtin-template-catalog.ts";

export function BuiltinTemplateError() {
  const { t } = useTranslation();
  const status = useLoadableState(builtinTemplateCatalog$);
  const retry = useSet(refreshBuiltinTemplateCatalog$);
  if (status !== "hasError") {
    return null;
  }
  return (
    <div
      role="status"
      className="flex items-center justify-center gap-2 py-2 text-sm text-muted-foreground"
    >
      {t(($) => {
        return $.templates.loadFailed;
      })}
      <Button
        type="button"
        size="sm"
        variant="neutral"
        onClick={() => {
          retry();
        }}
      >
        {t(($) => {
          return $.chat.workspace.retry;
        })}
      </Button>
    </div>
  );
}
