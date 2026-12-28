import { RemoteBatchContent } from "./remote-batch-content.tsx";
import { useTranslation } from "react-i18next";
import { useGet, useLoadable } from "ccstate-react";
import {
  remoteBatchPage$,
  permissionBatchPageSignals$,
} from "../../signals/permission-allow/permission-batch-page-signals.ts";
import { ProductBrandMark } from "../components/product-brand-mark.tsx";
import { PermissionBatchContent } from "./permission-batch-content.tsx";

export function PermissionBatchPage() {
  const remote = useLoadable(remoteBatchPage$);
  const signals = useGet(permissionBatchPageSignals$);
  const { t } = useTranslation();
  return (
    <div className="fixed inset-0 flex h-viewport flex-col items-center overflow-y-auto pt-safe-offset-8 pr-safe-offset-6 pb-safe-offset-8 pl-safe-offset-6">
      <main className="my-auto flex w-[600px] max-w-full shrink-0 flex-col items-center gap-10 rounded-[20px] border border-border bg-background px-6 py-12">
        <ProductBrandMark />
        {remote.state === "loading" ? (
          <p role="status">
            {t(($) => {
              return $.authorization.permissionBatch.loading;
            })}
          </p>
        ) : remote.state === "hasData" && remote.data ? (
          <RemoteBatchContent signals={remote.data} />
        ) : signals ? (
          <PermissionBatchContent signals={signals} />
        ) : (
          <p role="alert" className="text-center text-sm text-destructive">
            {remote.state === "hasError"
              ? t(($) => {
                  return $.authorization.permissionBatch.loadFailed;
                })
              : t(($) => {
                  return $.authorization.permissionBatch.invalid;
                })}
          </p>
        )}
      </main>
    </div>
  );
}
