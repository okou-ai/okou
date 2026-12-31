import { Drawer as DrawerPrimitive } from "@base-ui/react/drawer";
import {
  Drawer,
  DrawerContent,
  DrawerHeader,
  DrawerTitle,
} from "@okouai/ui/components/ui/drawer";
import type { ReactElement, ReactNode } from "react";
import { useTranslation } from "react-i18next";

export type ComposerOptionLayout = "inline" | "popover" | "drawer";

export function ComposerOptionsDrawer({
  trigger,
  label,
  children,
  onOpenChange,
}: {
  readonly trigger: ReactElement;
  readonly label: string;
  readonly children: ReactNode;
  readonly onOpenChange?: (open: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <Drawer onOpenChange={onOpenChange}>
      <DrawerPrimitive.Trigger render={trigger} />
      <DrawerContent
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      >
        <DrawerHeader className="justify-center">
          <DrawerTitle>{label}</DrawerTitle>
        </DrawerHeader>
        {children}
      </DrawerContent>
    </Drawer>
  );
}
