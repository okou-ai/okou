import { type infer as zInfer } from "zod";

import { triggerSourceSchema } from "../validators/logs";

export { triggerSourceSchema } from "../validators/logs";

export type TriggerSource = zInfer<typeof triggerSourceSchema>;
