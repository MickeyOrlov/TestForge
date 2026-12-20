import { expect, test } from "../fixtures";

test("the page shows the task it created", async ({ page }) => {
  await page.goto(`${process.env.FRONT_URL}/#api=${process.env.API_URL}&token=${process.env.API_TOKEN}`);
  await expect(page.locator("#tasks li")).toHaveText("t-1 404");
});
