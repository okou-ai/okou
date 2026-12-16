import { executableSql } from "./executable-sql.ts";

const CREATE_TRIGGER =
  /\bCREATE\s+(?:OR\s+REPLACE\s+)?(?:(?:CONSTRAINT|EVENT)\s+)?TRIGGER\b/giu;

export function databaseTriggerOffsets(source: string): number[] {
  return Array.from(executableSql(source).matchAll(CREATE_TRIGGER), (match) => {
    return match.index;
  });
}
