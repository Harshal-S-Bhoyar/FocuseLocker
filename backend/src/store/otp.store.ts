import crypto from "crypto";
import type { Firestore, Transaction } from "firebase-admin/firestore";

export interface OtpEntry {
  otpHash: string;
  expiresAt: number;
  type: "CONTACT_VERIFY" | "SESSION_UNLOCK";
  attempts: number;
}

export interface OtpConsumeResult {
  valid: boolean;
  reason?: string;
}

export interface OtpStorage {
  set(email: string, entry: OtpEntry): Promise<void> | void;
  get(email: string, type?: OtpEntry["type"]): Promise<OtpEntry | undefined> | OtpEntry | undefined;
  delete(email: string, type?: OtpEntry["type"]): Promise<void> | void;
  consume(
    email: string,
    expectedType: OtpEntry["type"],
    maxAttempts: number,
    verifyOtp: (otpHash: string) => Promise<boolean>
  ): Promise<OtpConsumeResult>;
  cleanup?(): Promise<void> | void;
  destroy?(): void;
}

const ALL_OTP_TYPES: OtpEntry["type"][] = ["CONTACT_VERIFY", "SESSION_UNLOCK"];

function normalizeEmail(email: string): string {
  return email.trim().toLowerCase();
}

function storageKey(email: string, type: OtpEntry["type"]): string {
  return `${normalizeEmail(email)}:${type}`;
}

function hashEmailKey(email: string, type: OtpEntry["type"]): string {
  return crypto.createHash("sha256").update(storageKey(email, type)).digest("hex");
}

function validateEntryForConsume(
  entry: OtpEntry | undefined,
  expectedType: OtpEntry["type"],
  maxAttempts: number
): { ok: true; entry: OtpEntry } | { ok: false; result: OtpConsumeResult; shouldDelete: boolean } {
  if (!entry) {
    return { ok: false, result: { valid: false, reason: "not_found" }, shouldDelete: false };
  }
  if (entry.type !== expectedType) {
    return { ok: false, result: { valid: false, reason: "invalid" }, shouldDelete: false };
  }
  if (Date.now() > entry.expiresAt) {
    return { ok: false, result: { valid: false, reason: "expired" }, shouldDelete: true };
  }
  if (entry.attempts >= maxAttempts) {
    return { ok: false, result: { valid: false, reason: "max_attempts" }, shouldDelete: true };
  }
  return { ok: true, entry };
}

/**
 * Shared durable Firestore OTP store for multi-instance Cloud Functions.
 * Enforces expiry and atomic single-use consumption via Firestore transactions.
 */
export class FirestoreOtpStore implements OtpStorage {
  constructor(
    private readonly db: Firestore,
    private readonly collectionName = "otp_challenges"
  ) {}

  private docRef(email: string, type: OtpEntry["type"]) {
    return this.db.collection(this.collectionName).doc(hashEmailKey(email, type));
  }

  async set(email: string, entry: OtpEntry): Promise<void> {
    await this.docRef(email, entry.type).set({
      otpHash: entry.otpHash,
      expiresAt: entry.expiresAt,
      expireAt: new Date(entry.expiresAt),
      type: entry.type,
      attempts: entry.attempts,
    });
  }

  async get(email: string, type?: OtpEntry["type"]): Promise<OtpEntry | undefined> {
    const types = type ? [type] : ALL_OTP_TYPES;
    for (const candidateType of types) {
      const ref = this.docRef(email, candidateType);
      const snap = await ref.get();
      if (!snap.exists) continue;
      const data = snap.data() as OtpEntry | undefined;
      if (!data) continue;
      if (Date.now() > data.expiresAt) {
        await ref.delete();
        continue;
      }
      return data;
    }
    return undefined;
  }

  async delete(email: string, type?: OtpEntry["type"]): Promise<void> {
    const types = type ? [type] : ALL_OTP_TYPES;
    await Promise.all(types.map((t) => this.docRef(email, t).delete()));
  }

  async consume(
    email: string,
    expectedType: OtpEntry["type"],
    maxAttempts: number,
    verifyOtp: (otpHash: string) => Promise<boolean>
  ): Promise<OtpConsumeResult> {
    const ref = this.docRef(email, expectedType);
    return this.db.runTransaction(async (tx: Transaction) => {
      const snap = await tx.get(ref);
      const entry = snap.exists ? (snap.data() as OtpEntry | undefined) : undefined;
      const check = validateEntryForConsume(entry, expectedType, maxAttempts);
      if (!check.ok) {
        if (check.shouldDelete) tx.delete(ref);
        return check.result;
      }

      const isValid = await verifyOtp(check.entry.otpHash);
      if (isValid) {
        tx.delete(ref);
        return { valid: true };
      }

      const nextAttempts = check.entry.attempts + 1;
      if (nextAttempts >= maxAttempts) {
        tx.delete(ref);
        return { valid: false, reason: "max_attempts" };
      }

      tx.update(ref, { attempts: nextAttempts });
      return { valid: false, reason: "invalid" };
    });
  }
}

/** In-memory OTP store for local development and isolated unit tests. */
export class OtpStore implements OtpStorage {
  private store: Map<string, OtpEntry> = new Map();
  private cleanupInterval: NodeJS.Timeout;
  private locks: Map<string, Promise<unknown>> = new Map();

  constructor() {
    this.cleanupInterval = setInterval(() => this.cleanup(), 60 * 1000);
    this.cleanupInterval.unref();
  }

  set(email: string, entry: OtpEntry): void {
    this.store.set(storageKey(email, entry.type), entry);
  }

  get(email: string, type?: OtpEntry["type"]): OtpEntry | undefined {
    const types = type ? [type] : ALL_OTP_TYPES;
    for (const candidateType of types) {
      const entry = this.store.get(storageKey(email, candidateType));
      if (entry) return entry;
    }
    return undefined;
  }

  incrementAttempts(email: string, type?: OtpEntry["type"]): number {
    const types = type ? [type] : ALL_OTP_TYPES;
    for (const candidateType of types) {
      const key = storageKey(email, candidateType);
      const entry = this.store.get(key);
      if (entry) {
        const nextAttempts = entry.attempts + 1;
        this.store.set(key, { ...entry, attempts: nextAttempts });
        return nextAttempts;
      }
    }
    return 0;
  }

  delete(email: string, type?: OtpEntry["type"]): void {
    const types = type ? [type] : ALL_OTP_TYPES;
    for (const candidateType of types) {
      this.store.delete(storageKey(email, candidateType));
    }
  }

  async consume(
    email: string,
    expectedType: OtpEntry["type"],
    maxAttempts: number,
    verifyOtp: (otpHash: string) => Promise<boolean>
  ): Promise<OtpConsumeResult> {
    const key = storageKey(email, expectedType);
    const prev = this.locks.get(key) ?? Promise.resolve();
    const run = prev.then(async (): Promise<OtpConsumeResult> => {
      const check = validateEntryForConsume(this.store.get(key), expectedType, maxAttempts);
      if (!check.ok) {
        if (check.shouldDelete) this.store.delete(key);
        return check.result;
      }
      const isValid = await verifyOtp(check.entry.otpHash);
      const current = this.store.get(key);
      if (current !== check.entry) {
        return { valid: false, reason: current ? "invalid" : "not_found" };
      }
      if (isValid) {
        this.store.delete(key);
        return { valid: true };
      }
      const attempts = this.incrementAttempts(email, expectedType);
      if (attempts >= maxAttempts) {
        this.store.delete(key);
        return { valid: false, reason: "max_attempts" };
      }
      return { valid: false, reason: "invalid" };
    });
    const lockPromise = run.catch(() => {});
    this.locks.set(key, lockPromise);
    try {
      return await run;
    } finally {
      if (this.locks.get(key) === lockPromise) {
        this.locks.delete(key);
      }
    }
  }

  cleanup(): void {
    const now = Date.now();
    for (const [key, entry] of this.store.entries()) {
      if (now >= entry.expiresAt) {
        this.store.delete(key);
      }
    }
  }

  destroy(): void {
    clearInterval(this.cleanupInterval);
  }
}

export const otpStore = new OtpStore();
let activeOtpStore: OtpStorage = otpStore;

export function setOtpStore(store: OtpStorage): void {
  activeOtpStore = store;
}

export function getOtpStore(): OtpStorage {
  return activeOtpStore;
}
