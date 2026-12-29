import { RuleTester } from "@typescript-eslint/rule-tester";
import { afterAll, describe, it } from "vitest";
import rule from "../rules/icon-button-style.ts";

RuleTester.afterAll = afterAll;
RuleTester.describe = describe;
RuleTester.it = it;

const tester = new RuleTester({
  languageOptions: { parserOptions: { ecmaFeatures: { jsx: true } } },
});

const imports =
  'import { Download, Loader2, BellOff as Muted } from "lucide-react";';
const button = '<Button variant="quiet" size="icon-sm"';
const errors = [{ messageId: "iconStyle" as const }];

tester.run("icon-button-style", rule, {
  valid: [
    `${imports} ${button} iconSize="md">{busy ? <Loader2 className="animate-spin" /> : <Download />}</Button>`,
    `${imports} ${button} className="opacity-0 group-hover:opacity-100 aria-pressed:text-selected-foreground pointer-coarse:size-11"><Download /></Button>`,
    `${imports} <ChatHeaderIconButton icon={<Muted />} />`,
    `${imports} <Button variant="destructive" size="icon-xs"><Download size={14} /></Button>`,
    `${imports} <Button variant="quiet" size="sm"><Download size={16} />Save</Button>`,
    `${imports} ${button} className="[&_svg]:size-7"><ProgressRing /></Button>`,
    `${imports} ${button}><span role="status"><Download size={12} /></span></Button>`,
    `${button}><Logo size={24} /></Button>`,
  ],
  invalid: [
    { code: `${imports} ${button}><Download size={17} /></Button>`, errors },
    {
      code: `${imports} <ChatHeaderIconButton icon={<Muted strokeWidth={1.75} />} />`,
      errors,
    },
    {
      code: `${imports} <PanelAction><Download className="opacity-60" /></PanelAction>`,
      errors,
    },
    {
      code: `${imports} <Button variant={"quiet"} size="icon-xs" className="text-gray-600"><Download /></Button>`,
      errors,
    },
    {
      code: `${imports} <Trigger render={${button} className="[&_svg]:size-5" />}><Download /></Trigger>`,
      errors,
    },
    {
      code: `${imports} ${button} className={cn("gap-1", active && "[&_svg]:size-[17px]")}>{busy ? <Loader2 /> : <Download />}</Button>`,
      errors,
    },
    {
      code: `${imports} <Button variant="quiet" size="icon"><Download color="red" /></Button>`,
      errors,
    },
    {
      code: `${imports} ${button}><Download className={cn("shrink-0", wide && "size-5")} /></Button>`,
      errors,
    },
  ],
});
