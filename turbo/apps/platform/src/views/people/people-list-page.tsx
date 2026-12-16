import { useTranslation } from "react-i18next";

import type { PeopleListSignals } from "../../signals/chat-page/people-list-block.ts";
import { PeopleListPanel } from "../okou-page/people-list-panel.tsx";

export function PeopleListPage({
  signals,
}: {
  readonly signals: PeopleListSignals | null;
}) {
  const { t } = useTranslation();
  return (
    <main className="flex h-viewport min-h-0 w-full flex-col bg-background">
      {signals ? (
        <PeopleListPanel signals={signals} standalone />
      ) : (
        <div className="flex flex-1 items-center justify-center p-6 text-sm text-muted-foreground">
          {t(($) => {
            return $.people.list.unavailable;
          })}
        </div>
      )}
    </main>
  );
}
