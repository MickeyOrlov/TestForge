import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "tests",
  outputDir: "test-results",
  reporter: [["junit", { outputFile: "build/test-results/playwright.xml" }]],
  use: {
    browserName: "chromium",
    // the test's own proof that it stays on this machine: no other name resolves
    launchOptions: { args: ["--host-resolver-rules=MAP * ~NOTFOUND , EXCLUDE 127.0.0.1"] },
  },
});
