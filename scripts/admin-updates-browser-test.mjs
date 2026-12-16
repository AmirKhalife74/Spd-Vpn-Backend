import assert from "node:assert/strict";
import {chromium} from "playwright";
const base="http://127.0.0.1:18086"; // runPhase26Fixture only: no live providers.
const browser=await chromium.launch({...(process.env.SPD_BROWSER_EXECUTABLE?{executablePath:process.env.SPD_BROWSER_EXECUTABLE}:{})});
try {
 const page=await browser.newPage({viewport:{width:1280,height:1000}});const errors=[];page.on("pageerror",e=>errors.push(e.message));
 const response=await page.goto(base+"/admin#content");assert.equal(response.headers()["x-spd-validation-only"],"true");
 await page.locator('#login-form [name="username"]').fill("local-qa");await page.locator('#login-form [name="password"]').fill("local-only-validation-password");await page.locator('#login-form button').click();
 const editor=page.locator("form").filter({has:page.getByRole("button",{name:"ذخیره نسخه / Save release",exact:true})});
 const releases=page.locator(".card").filter({has:page.getByRole("heading",{name:"نسخه‌های ثبت‌شده",exact:true})});
 const bootstrap=async platform=>(await (await page.request.get(`${base}/v1/app/bootstrap?platform=${platform}&versionCode=13`)).json()).data.update;
 await editor.waitFor();
 await editor.locator('[name="platform"]').selectOption("ANDROID_PLAY");await editor.locator('[name="code"]').fill("14");await editor.locator('[name="name"]').fill("1.2.1-fixture");
 await editor.locator('[name="url"]').fill("https://play.google.com/store/apps/details?id=io.spdvpn.android");await editor.locator('[name="sha"]').fill("a".repeat(64));
 await editor.locator('[name="minimum"]').fill("14");await editor.locator('[name="reminder"]').fill("2");await editor.locator('[name="notes_fa"]').fill("بهبودهای آزمایشی");
 assert.equal(await editor.locator('[name="notes_en"]').getAttribute("dir"),"ltr");
 assert.equal(await editor.locator('[name="notes_fa"]').getAttribute("dir"),"rtl");
 assert.equal(await editor.locator('[name="published"]').isChecked(),false);
 let saved=page.waitForResponse(r=>r.url()===base+"/admin/api/releases"&&r.request().method()==="POST");
 await editor.getByRole("button",{name:"ذخیره نسخه / Save release",exact:true}).click();assert.equal((await saved).status(),200);
 await releases.getByRole("cell",{name:"پیش‌نویس / Draft",exact:true}).waitFor();assert.equal(await bootstrap("ANDROID_PLAY"),undefined);
 await releases.getByRole("button",{name:"انتشار / Publish",exact:true}).click();await releases.getByRole("cell",{name:"منتشرشده / Published",exact:true}).waitFor();
 let update=await bootstrap("ANDROID_PLAY");assert.equal(update.required,true);assert.equal(update.distribution,"PLAY");assert.equal(update.reminderIntervalSeconds,7200);assert.equal(update.localizedChangelogs.fa,"بهبودهای آزمایشی");
 assert.equal(await bootstrap("ANDROID_DIRECT"),undefined);
 await releases.getByRole("button",{name:"توقف اعلان / Pause",exact:true}).click();await releases.getByRole("cell",{name:"اعلان غیرفعال / Disabled",exact:true}).waitFor();assert.equal(await bootstrap("ANDROID_PLAY"),undefined);
 await releases.getByRole("button",{name:"فعال‌سازی اعلان / Enable",exact:true}).click();await releases.getByRole("cell",{name:"منتشرشده / Published",exact:true}).waitFor();
 await releases.getByRole("button",{name:"ویرایش / Edit",exact:true}).click();await editor.locator('[name="minimum"]').fill("1");await editor.locator('[name="reminder"]').fill("24");
 saved=page.waitForResponse(r=>r.url().startsWith(base+"/admin/api/releases/")&&r.request().method()==="PUT");await editor.getByRole("button",{name:"ذخیره نسخه / Save release",exact:true}).click();assert.equal((await saved).status(),200);
 update=await bootstrap("ANDROID_PLAY");assert.equal(update.required,false);assert.equal(update.reminderIntervalSeconds,86400);
 await releases.getByRole("button",{name:"پیش‌نویس / Unpublish",exact:true}).click();await releases.getByRole("cell",{name:"پیش‌نویس / Draft",exact:true}).waitFor();assert.equal(await bootstrap("ANDROID_PLAY"),undefined);
 assert.deepEqual(errors,[]);
 console.log("PASS: draft/publication, independent Play/Direct metadata, minimum version, localized notes, reminder interval, remote pause/enable and editing; no APK upload or live publication");
} finally {await browser.close();}
