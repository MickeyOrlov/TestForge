import { test as base } from "@playwright/test";

// One HAR per test, written when Playwright closes the test's context; only the API's calls are kept.
export const test = base.extend({
  contextOptions: async ({ contextOptions }, use, testInfo) => {
    await use({
      ...contextOptions,
      recordHar: { path: testInfo.outputPath("api.har"), urlFilter: `${process.env.API_URL}/**` },
    });
  },
});
export { expect } from "@playwright/test";
