import { command } from "ccstate";

export const retryMailReview$ = command(() => {
  location.reload();
});
