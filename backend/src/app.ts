import express, { Request, Response, NextFunction } from "express";
import helmet from "helmet";
import cors from "cors";
import rateLimit from "express-rate-limit";
import contactRoutes from "./routes/contact.routes";
import unlockRoutes from "./routes/unlock.routes";

const app = express();
app.set("trust proxy", 1);

// Security headers
app.use(helmet());

// CORS config (allow any for the mobile app, or restrict if using web)
app.use(cors({ origin: false }));

// Body parser
app.use(express.json());

// Rate limiters
const generalLimiter = rateLimit({
  windowMs: 15 * 60 * 1000, // 15 minutes
  limit: 100, // Limit each IP to 100 requests per window
  standardHeaders: true,
  legacyHeaders: false,
  validate: { xForwardedForHeader: false, default: false },
});

const otpIpLimiter = rateLimit({
  windowMs: 15 * 60 * 1000, // 15 minutes
  limit: 5, // Limit to 5 requests per window per IP
  standardHeaders: true,
  legacyHeaders: false,
  validate: { xForwardedForHeader: false, default: false },
  keyGenerator: (req) => req.ip || "unknown",
});

const otpEmailLimiter = rateLimit({
  windowMs: 15 * 60 * 1000, // 15 minutes
  limit: 5, // Limit to 5 requests per window per email
  standardHeaders: true,
  legacyHeaders: false,
  validate: { xForwardedForHeader: false, default: false },
  skip: (req) => !(req.body?.email || req.body?.trustedContactEmail),
  keyGenerator: (req) => {
    const email = req.body?.email || req.body?.trustedContactEmail;
    const normalized = typeof email === "string" ? email.trim().toLowerCase() : "";
    return `email:${normalized}`;
  },
});

// Apply general rate limiting
app.use("/api", generalLimiter);

// Apply strict rate limit on OTP-generating endpoints BEFORE mounting routes
const otpLimiters = [otpIpLimiter, otpEmailLimiter];
app.use("/api/verify-contact", ...otpLimiters);
app.use("/api/confirm-contact", ...otpLimiters);
app.use("/api/request-unlock", ...otpLimiters);
app.use("/api/verify-unlock-otp", ...otpLimiters);

// Health check
app.get("/health", (req: Request, res: Response) => {
  res.json({ status: "ok" });
});

// Mount routes
app.use("/api", contactRoutes);
app.use("/api", unlockRoutes);

// Global error handler
app.use((err: Error, req: Request, res: Response, _next: NextFunction) => {
  const safeMessage = (err.message || "Unknown error")
    .replace(/[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}/gi, "[redacted-email]")
    .replace(/\b\d{6}\b/g, "[redacted-otp]");
  console.error(`Unhandled error on ${req.method} ${req.path}: ${err.name || "Error"}: ${safeMessage}`);

  res.status(500).json({
    message: "Internal server error",
    // Do not leak stack traces in production
    ...(process.env.NODE_ENV !== "production" ? { error: safeMessage } : {}),
  });
});

export default app;
