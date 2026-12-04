import { BrevoClient, BrevoError, BrevoTimeoutError } from "@getbrevo/brevo";
import { config } from "../config/unifiedConfig";

function escapeHtml(str: string): string {
  return str
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#039;");
}

export class EmailService {
  private client: BrevoClient;

  constructor() {
    this.client = new BrevoClient({ apiKey: config.brevo.apiKey });
  }

  private logBrevoError(context: string, error: unknown, otp?: string): void {
    if (error instanceof BrevoError) {
      let code: string | undefined;
      let message: string | undefined;

      if (typeof error.body === "object" && error.body !== null) {
        if ("code" in error.body && typeof error.body.code === "string") {
          code = error.body.code;
        }
        if ("message" in error.body && typeof error.body.message === "string") {
          message = error.body.message.replace(
            /[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}/gi,
            "[redacted-email]"
          );
          if (otp) {
            message = message.split(otp).join("[redacted-otp]");
          }
        }
      }

      const details = [`statusCode=${error.statusCode ?? "unknown"}`];
      if (code) details.push(`code=${code}`);
      if (message) details.push(`message=${message}`);
      console.error(`${context} (BrevoError: ${details.join(", ")})`);
      return;
    }

    if (error instanceof BrevoTimeoutError) {
      console.error(`${context} (BrevoTimeoutError)`);
      return;
    }

    if (error instanceof Error) {
      const code = "code" in error && typeof error.code === "string" ? error.code : undefined;
      const details = code ? `${error.name || "Error"}, code=${code}` : (error.name || "Error");
      console.error(`${context} (${details})`);
      return;
    }

    console.error(`${context} (UnknownError)`);
  }

  async sendVerificationOtp(to: string, otp: string): Promise<boolean> {
    try {
      await this.client.transactionalEmails.sendTransacEmail({
        subject: "FocusLock: Your verification code",
        htmlContent: `<p>FocusLock: Your verification code is <strong>${otp}</strong>. Do not share this with anyone.</p>`,
        sender: { name: config.brevo.senderName, email: config.brevo.senderEmail },
        to: [{ email: to }],
      });
      return true;
    } catch (error: unknown) {
      this.logBrevoError("Failed to send verification OTP via Brevo", error, otp);
      return false;
    }
  }

  async sendUnlockOtp(
    to: string,
    otp: string,
    timeRemaining?: string | number,
    blockedCategories?: string[]
  ): Promise<boolean> {
    try {
      // ponytail: escape user-derived values to prevent HTML injection while preserving content
      const safeTimeRemaining = timeRemaining !== undefined ? escapeHtml(String(timeRemaining)) : "";
      const safeCategories = blockedCategories && blockedCategories.length > 0
        ? blockedCategories.map((c) => escapeHtml(String(c))).join(", ")
        : "";

      const details = [
        safeTimeRemaining ? `<p>Time remaining: <strong>${safeTimeRemaining}</strong></p>` : "",
        safeCategories ? `<p>Blocked categories: <strong>${safeCategories}</strong></p>` : "",
      ].filter(Boolean).join("");

      await this.client.transactionalEmails.sendTransacEmail({
        subject: "FocusLock: Unlock Request",
        htmlContent: ` 
          <p>A user is requesting an early unlock from FocusLock.</p>
          <p>OTP to unlock: <strong>${otp}</strong>.</p>
          ${details}
          <p>Only share this code if you have verified their reason for ending the session early.</p>
        `,
        sender: { name: config.brevo.senderName, email: config.brevo.senderEmail },
        to: [{ email: to }],
      });
      return true;
    } catch (error: unknown) {
      this.logBrevoError("Failed to send unlock OTP via Brevo", error, otp);
      return false;
    }
  }
}

export const emailService = new EmailService();
