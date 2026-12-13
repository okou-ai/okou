import { phoneUseOperations as operations } from "@okouai/db/schema/phone-use";
import { eq, isNull, lte, or } from "drizzle-orm";

export function phoneOperationGenerationMatches(generation: number) {
  return eq(operations.deviceGeneration, generation);
}

export function phoneOperationRegistrationEnded(generation: number) {
  return or(
    isNull(operations.deviceGeneration),
    lte(operations.deviceGeneration, generation),
  );
}
