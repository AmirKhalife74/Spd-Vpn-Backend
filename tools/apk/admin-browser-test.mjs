import assert from "node:assert/strict";
import { chromium } from "playwright";

const [origin, fixture] = process.argv.slice(2);
assert.match(origin, /^https:\/\/localhost:\d+$/);
const browser = await chromium.launch({ executablePath: process.env.SPD_APK_BROWSER });
try {
  const page = await browser.newPage({ ignoreHTTPSErrors: true });
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.goto(origin + "/admin#content");
  await page.locator('#login-form [name="username"]').fill("apk-qa-admin");
  await page.locator('#login-form [name="password"]').fill("isolated-apk-test-password");
  await page.locator("#login-form button").click();
  const apk = page.locator(".card").filter({ has: page.getByRole("heading", { name: "دانلود مستقیم اندروید" }) });
  await apk.locator('input[name="apk"]').setInputFiles(fixture);
  await apk.getByRole("button", { name: "بارگذاری و اعتبارسنجی" }).click();
  await apk.getByRole("heading", { name: "پیش‌نویس آماده انتشار" }).waitFor();
  await apk.getByRole("button", { name: "انتشار APK" }).click();
  await apk.getByRole("heading", { name: "نسخه منتشرشده · دانلود فعال" }).waitFor();
  assert.equal((await page.request.get(origin + "/download/android/latest")).status(), 200);
  assert.deepEqual(errors, []);
  console.log("PASS: admin browser upload, draft and explicit publication");
} finally {
  await browser.close();
}
