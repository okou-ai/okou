import { surfaceVariants } from "@okouai/ui";

// Device rows extend 8px past the card inset. Keep their corner radius
// aligned with the card at both padding sizes.
export const computerSectionClassName = surfaceVariants({
  className: "@container grid min-w-0 grid-cols-1 gap-4 p-4 sm:p-5",
});

export const computerRowRadius = "rounded-xl sm:rounded-lg";
