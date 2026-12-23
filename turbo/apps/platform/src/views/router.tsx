import { ViewLifetime } from "@okouai/ui/components/ui/view-lifetime";
import { pageSignal$, pageVersion$ } from "../signals/page-signal.ts";
import type { ReactNode } from "react";
import { useGet } from "ccstate-react";
import { page$, pageLayout$ } from "../signals/react-router.ts";
import { AppLayout, Workspace } from "./okou-page/sidebar-layout.tsx";
import { StandaloneLayout } from "./okou-page/directed-shared.tsx";

function PageSlot() {
  const page = useGet(page$);
  return page ?? null;
}

function LayoutHost({ children }: { children: ReactNode }) {
  const layout = useGet(pageLayout$);
  if (layout === "sidebar" || layout === "chat") {
    return (
      <AppLayout>
        <Workspace chat={layout === "chat"}>{children}</Workspace>
      </AppLayout>
    );
  }
  if (layout === "standalone") {
    return <StandaloneLayout>{children}</StandaloneLayout>;
  }
  return <>{children}</>;
}

export function PageLifetime({ children }: { children: ReactNode }) {
  const signal = useGet(pageSignal$);
  return <ViewLifetime value={signal}>{children}</ViewLifetime>;
}
export function Router() {
  const initialized = useGet(pageVersion$) > 0;
  const layout = (
    <LayoutHost>
      <PageSlot />
    </LayoutHost>
  );
  return initialized ? <PageLifetime>{layout}</PageLifetime> : layout;
}
