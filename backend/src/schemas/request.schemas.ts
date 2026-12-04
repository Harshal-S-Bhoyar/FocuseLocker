import { z } from "zod";

const otpRegex = /^\d{6}$/;

const normalizedEmail = z.string().trim().toLowerCase().email("Invalid email address");

export const verifyContactSchema = z.object({
  body: z.object({
    email: normalizedEmail,
  }),
});

export const confirmContactSchema = z.object({
  body: z.object({
    email: normalizedEmail,
    otp: z.string().regex(otpRegex, "OTP must be exactly 6 digits"),
  }),
});

export const requestUnlockSchema = z.object({
  body: z.object({
    trustedContactEmail: normalizedEmail,
    timeRemaining: z.union([z.string().max(64), z.number().finite().nonnegative()]).optional(),
    blockedCategories: z.array(z.string().max(64)).max(20).optional(),
  }),
});

export const verifyUnlockOtpSchema = z.object({
  body: z.object({
    trustedContactEmail: normalizedEmail,
    otp: z.string().regex(otpRegex, "OTP must be exactly 6 digits"),
  }),
});
