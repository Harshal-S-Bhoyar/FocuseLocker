import crypto from "crypto";
import bcrypt from "bcrypt";
import { getOtpStore, OtpEntry, OtpStorage } from "../store/otp.store";
import { config } from "../config/unifiedConfig";

export type OtpType = "CONTACT_VERIFY" | "SESSION_UNLOCK";

export class OtpService {
  private readonly saltRounds = 10;

  constructor(private readonly storeProvider: () => OtpStorage = getOtpStore) {}

  async generateAndStore(email: string, type: OtpType): Promise<string> {
    // Generate secure 6-digit OTP (upper bound is exclusive in randomInt)
    const plainOtp = crypto.randomInt(100000, 1000000).toString();
    
    // Hash OTP using bcrypt
    const otpHash = await bcrypt.hash(plainOtp, this.saltRounds);

    // Calculate expiry
    const expiresAt = Date.now() + config.otp.expiryMinutes * 60 * 1000;

    const entry: OtpEntry = {
      otpHash,
      expiresAt,
      type,
      attempts: 0,
    };

    await this.storeProvider().set(email, entry);

    // Return the plain OTP so it can be sent via SMS
    return plainOtp;
  }

  async verify(
    email: string,
    plainOtp: string,
    expectedType: OtpType
  ): Promise<{ valid: boolean; reason?: string }> {
    return this.storeProvider().consume(
      email,
      expectedType,
      config.otp.maxAttempts,
      (otpHash) => bcrypt.compare(plainOtp, otpHash)
    );
  }
}

export const otpService = new OtpService();
