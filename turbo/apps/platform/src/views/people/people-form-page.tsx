import { useTranslation } from "react-i18next";

import type { PeopleFormSignals } from "../../signals/chat-page/people-form-block.ts";
import { PeopleFormCard } from "../okou-page/people-form-card.tsx";

export function PeopleFormPage({
  signals,
}: {
  readonly signals: PeopleFormSignals | null;
}) {
  const { t } = useTranslation();
  return (
    <main className="flex min-h-viewport w-full items-start justify-center bg-background px-4 py-8 sm:py-12">
      {signals ? (
        <PeopleFormCard signals={signals} variant="standalone" />
      ) : (
        <div className="text-sm text-muted-foreground">
          {t(($) => {
            return $.people.form.unavailable;
          })}
        </div>
      )}
    </main>
  );
}
