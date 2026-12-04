import type { Firestore } from "firebase-admin/firestore";
import { FirestoreOtpStore, getOtpStore, OtpStore, setOtpStore } from "../src/store/otp.store";
import { OtpService } from "../src/services/otp.service";

/** Minimal transactional Firestore fake shared across multiple OtpService instances. */
class SharedFakeFirestore {
  private readonly docs = new Map<string, Record<string, unknown>>();
  private txChain: Promise<unknown> = Promise.resolve();

  collection(name: string) {
    return {
      doc: (id: string) => {
        const key = `${name}/${id}`;
        return {
          set: async (data: Record<string, unknown>) => {
            this.docs.set(key, { ...data });
          },
          get: async () => {
            const val = this.docs.get(key);
            return { exists: val !== undefined, data: () => (val ? { ...val } : undefined) };
          },
          delete: async () => {
            this.docs.delete(key);
          },
        };
      },
    };
  }

  async runTransaction<T>(fn: (tx: unknown) => Promise<T>): Promise<T> {
    const next = this.txChain.then(async () => {
      const pendingWrites: Array<() => void> = [];
      const tx = {
        get: async (ref: { get: () => Promise<unknown> }) => ref.get(),
        delete: (ref: { delete: () => Promise<void> }) => {
          pendingWrites.push(() => {
            void ref.delete();
          });
        },
        update: (ref: { get: () => Promise<{ data: () => Record<string, unknown> | undefined }>; set: (d: Record<string, unknown>) => Promise<void> }, patch: Record<string, unknown>) => {
          pendingWrites.push(async () => {
            const cur = (await ref.get()).data() ?? {};
            await ref.set({ ...cur, ...patch });
          });
        },
      };
      const result = await fn(tx);
      for (const write of pendingWrites) {
        await write();
      }
      return result;
    });
    this.txChain = next.catch(() => {});
    return next;
  }
}

describe("Cross-instance FirestoreOtpStore", () => {
  it("shares OTP state across instances and consumes atomically", async () => {
    const sharedDb = new SharedFakeFirestore() as unknown as Firestore;
    const storeInstanceA = new FirestoreOtpStore(sharedDb);
    const storeInstanceB = new FirestoreOtpStore(sharedDb);
    const serviceA = new OtpService(() => storeInstanceA);
    const serviceB = new OtpService(() => storeInstanceB);

    const otp = await serviceA.generateAndStore("user@example.com", "CONTACT_VERIFY");

    const [resA, resB] = await Promise.all([
      serviceA.verify("user@example.com", otp, "CONTACT_VERIFY"),
      serviceB.verify("user@example.com", otp, "CONTACT_VERIFY"),
    ]);

    const successes = [resA, resB].filter((r) => r.valid);
    const failures = [resA, resB].filter((r) => !r.valid);
    expect(successes).toHaveLength(1);
    expect(failures).toHaveLength(1);
    expect(failures[0].reason).toBe("not_found");
  });

  it("rejects and deletes expired OTP across instances", async () => {
    const sharedDb = new SharedFakeFirestore() as unknown as Firestore;
    const storeA = new FirestoreOtpStore(sharedDb);
    const storeB = new FirestoreOtpStore(sharedDb);

    await storeA.set("expired@example.com", {
      otpHash: "hash",
      expiresAt: Date.now() - 1000,
      type: "SESSION_UNLOCK",
      attempts: 0,
    });

    const result = await storeB.consume("expired@example.com", "SESSION_UNLOCK", 3, async () => true);
    expect(result).toEqual({ valid: false, reason: "expired" });
    expect(await storeA.get("expired@example.com")).toBeUndefined();
  });

  it("Firebase entrypoint binds FirestoreOtpStore instead of process-local Map", () => {
    jest.isolateModules(() => {
      jest.doMock("firebase-admin/app", () => ({
        getApps: () => [{}],
        initializeApp: jest.fn(),
      }));
      jest.doMock("firebase-admin/firestore", () => ({
        getFirestore: () => new SharedFakeFirestore(),
      }));
      jest.doMock("firebase-functions/v1", () => ({
        region: () => ({ https: { onRequest: jest.fn((app) => app) } }),
      }));
      const storeModule = require("../src/store/otp.store") as typeof import("../src/store/otp.store");
      try {
        require("../src/index");
        expect(storeModule.getOtpStore()).toBeInstanceOf(storeModule.FirestoreOtpStore);
      } finally {
        storeModule.otpStore.destroy();
      }
    });
  });

  it("isolates CONTACT_VERIFY and SESSION_UNLOCK OTPs per email and cleans up OtpStore locks", async () => {
    const store = new OtpStore();
    try {
      store.set("User@Example.COM ", {
        otpHash: "verify-hash",
        expiresAt: Date.now() + 60_000,
        type: "CONTACT_VERIFY",
        attempts: 0,
      });
      store.set("user@example.com", {
        otpHash: "unlock-hash",
        expiresAt: Date.now() + 60_000,
        type: "SESSION_UNLOCK",
        attempts: 0,
      });

      const verifyRes = await store.consume("user@example.com", "CONTACT_VERIFY", 3, async (h) => h === "verify-hash");
      const unlockRes = await store.consume("USER@example.com", "SESSION_UNLOCK", 3, async (h) => h === "unlock-hash");
      expect(verifyRes).toEqual({ valid: true });
      expect(unlockRes).toEqual({ valid: true });
      expect((store as unknown as { locks: Map<string, unknown> }).locks.size).toBe(0);
    } finally {
      store.destroy();
    }
  });
});
