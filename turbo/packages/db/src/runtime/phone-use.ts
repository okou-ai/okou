import { pgTable } from "drizzle-orm/pg-core";
import { phoneUseColumns } from "../columns/phone-use";
export const phoneUseDevices = pgTable("phone_use_devices", phoneUseColumns());
