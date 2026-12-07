import assert from "node:assert/strict";
import { chromium } from "playwright";

// Start the disposable runPhase26Fixture task before running this test.
const base = "http://127.0.0.1:18086";
const browser = await chromium.launch({
  ...(process.env.SPD_BROWSER_EXECUTABLE ? { executablePath: process.env.SPD_BROWSER_EXECUTABLE } : {}),
});
try {
  const page = await browser.newPage({ locale: "fa-IR", viewport: { width: 390, height: 844 } });
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  const response = await page.goto(base + "/admin#content");
  assert.equal(response.headers()["x-spd-validation-only"], "true");
  assert.equal(await page.locator("html").getAttribute("dir"), "rtl");
  await page.locator('#login-form [name="username"]').fill("local-qa");
  await page.locator('#login-form [name="password"]').fill("local-only-validation-password");
  await page.locator("#login-form button").click();

  const history = page.locator(".card").filter({ has: page.getByRole("heading", { name: "تاریخچهٔ پیام‌های داخل اپ" }) });
  const editor = page.locator("form").filter({ has: page.getByRole("button", { name: "انتشار پیام داخل اپ" }) });
  const row = title => history.getByRole("row").filter({ has: page.getByRole("cell", { name: title, exact: true }) });
  const bootstrap = async () => (await (await page.request.get(base + "/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1")).json()).data.announcements;
  const publish = async (title, body) => {
    await editor.getByLabel("عنوان پیام").fill(title);
    await editor.getByLabel("متن پیام").fill(body);
    await editor.getByRole("button", { name: "انتشار پیام داخل اپ" }).click();
    await row(title).getByRole("cell", { name: "فعال", exact: true }).waitFor();
  };
  await history.getByText("هنوز داده‌ای وجود ندارد").waitFor();
  await publish("پیام اول", "متن پیام اول");
  const fullBody = "بند اول پیام آزمایشی. ".repeat(10) + "\nپایان پیام <img src=x>";
  await publish("پیام دوم", fullBody);
  await row("پیام اول").getByRole("cell", { name: "غیرفعال", exact: true }).waitFor();
  assert.equal(await row("پیام دوم").getByText(/پایان پیام/).count(), 0);

  await row("پیام دوم").getByRole("button", { name: "مشاهده" }).click();
  const details = page.getByRole("dialog", { name: "متن کامل پیام" });
  await details.waitFor();
  assert.equal(await details.locator("p").textContent(), fullBody);
  assert.equal(await details.locator("img").count(), 0);
  await page.keyboard.press("Escape");
  await details.waitFor({ state: "hidden" });

  const deleteButton = row("پیام دوم").getByRole("button", { name: "حذف" });
  const confirmation = page.getByRole("dialog", { name: "تأیید حذف پیام" });
  await deleteButton.click();
  await confirmation.getByRole("button", { name: "انصراف" }).click();
  assert.deepEqual((await bootstrap()).map(message => message.title), ["پیام دوم"]);
  await deleteButton.click();
  await confirmation.getByRole("button", { name: "تأیید" }).click();
  await row("پیام دوم").waitFor({ state: "detached" });
  await row("پیام اول").getByRole("cell", { name: "غیرفعال", exact: true }).waitFor();
  assert.deepEqual(await bootstrap(), []);

  const { data: session } = await (await page.request.get(base + "/admin/api/session")).json();
  for (let i = 0; i < 25; i++) {
    const result = await page.request.post(base + "/admin/api/announcements", {
      headers: { Origin: base, "X-CSRF-Token": session.csrfToken },
      data: { title: `Fixture ${i}`, message: "Pagination fixture" },
    });
    assert.ok(result.ok());
  }
  await page.reload();
  await row("Fixture 24").waitFor();
  assert.equal(await row("پیام اول").count(), 0);
  await history.getByRole("button", { name: "بعدی" }).click();
  await row("پیام اول").waitFor();
  assert.equal(await history.getByRole("button", { name: "بعدی" }).isDisabled(), true);
  await history.getByRole("button", { name: "قبلی" }).click();
  await row("Fixture 24").waitFor();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true);
  assert.deepEqual(errors, []);
  console.log("PASS: RTL publish/history, safe full-text preview, cancel and confirm delete, empty bootstrap, pagination.");
} finally {
  await browser.close();
}
