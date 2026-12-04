import app from "./app";
import { config } from "./config/unifiedConfig";

const PORT = config.server.port;

app.listen(PORT as number, "0.0.0.0", () => {
  console.log(`Local development server listening on port ${PORT} at 0.0.0.0`);
});
