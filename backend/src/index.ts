import * as functions from "firebase-functions/v1";
import { getApps, initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import app from "./app";
import { FirestoreOtpStore, setOtpStore } from "./store/otp.store";

if (getApps().length === 0) {
  initializeApp();
}
setOtpStore(new FirestoreOtpStore(getFirestore()));

// Export the Express app as a Firebase Cloud Function in the asia-south1 region
export const api = functions.region("asia-south1").https.onRequest(app);
