import { expect, test } from "@playwright/test";

// the calls of the page, made by the test itself through the recording proxy
test("the same calls through TESTFORGE_BASE_URL", async ({ request }) => {
  const base = process.env.TESTFORGE_BASE_URL;
  const headers = { Authorization: `Bearer ${process.env.API_TOKEN}` };
  const created = await (await request.post(`${base}/api/v1/tasks`, { headers, data: { title: "write" } })).json();
  expect((await request.get(`${base}/api/v1/tasks/${created.id}`, { headers })).status()).toBe(200);
  expect((await request.get(`${base}/api/v1/tasks/missing`, { headers })).status()).toBe(404);
});
