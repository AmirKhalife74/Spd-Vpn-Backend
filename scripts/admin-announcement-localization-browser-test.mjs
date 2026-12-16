import assert from "node:assert/strict";
import { chromium } from "playwright";

// Disposable loopback fixture only; no Firebase credentials, live pushes or production writes.
const base="http://127.0.0.1:18086";
const browser=await chromium.launch({...(process.env.SPD_BROWSER_EXECUTABLE ? {executablePath:process.env.SPD_BROWSER_EXECUTABLE}: {})});
try {
 const page=await browser.newPage({locale:"en-US",viewport:{width:1280,height:1000}});
 const errors=[];page.on("pageerror",e=>errors.push(e.message));
 const response=await page.goto(base+"/admin#content");
 assert.equal(response.headers()["x-spd-validation-only"],"true");
 await page.locator('#login-form [name="username"]').fill("local-qa");
 await page.locator('#login-form [name="password"]').fill("local-only-validation-password");
 await page.locator('#login-form button').click();
 const editor=page.locator("form").filter({has:page.getByRole("button",{name:"انتشار پیام داخل اپ",exact:true})});
 await editor.waitFor();
 assert.equal(await editor.locator('[name="message_fa"]').getAttribute("dir"),"rtl");
 assert.equal(await editor.locator('[name="message_en"]').getAttribute("dir"),"ltr");
 for (const [titleFa,bodyFa,titleEn,bodyEn] of [
   ["عنوان فارسی","فقط متن فارسی","",""],
   ["","","English title","English body"],
   ["عنوان دوزبانه","متن فارسی","Bilingual title","English translation"],
 ]) {
   await editor.locator('[name="title_fa"]').fill(titleFa);
   await editor.locator('[name="message_fa"]').fill(bodyFa);
   await editor.locator('[name="title_en"]').fill(titleEn);
   await editor.locator('[name="message_en"]').fill(bodyEn);
   const submitted=page.waitForResponse(r=>r.url()===base+"/admin/api/announcements" && r.request().method()==="POST");
   await editor.getByRole("button",{name:"انتشار پیام داخل اپ",exact:true}).click();
   assert.equal((await submitted).status(),200);
   const {data}=await (await page.request.get(base+"/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=13")).json();
   const a=data.announcements[0];
   assert.equal(a.title,titleEn||titleFa);
   assert.equal(a.message,bodyEn||bodyFa);
   assert.equal(a.localizedTitles?.fa,titleFa||undefined);
   assert.equal(a.localizedMessages?.en,bodyEn||undefined);
 }
 // Missing and whitespace-only translations must not become a publishable blank notice.
 const {data:session}=await (await page.request.get(base+"/admin/api/session")).json();
 const missing=await page.request.post(base+"/admin/api/announcements",{headers:{Origin:base,"X-CSRF-Token":session.csrfToken},
   data:{localizedTitles:{en:" \n",fa:""},localizedMessages:{fa:" "}}});
 assert.equal(missing.status(),400);
 await page.goto(base+"/admin#notifications");
 const form=page.locator("form").filter({has:page.getByRole("button",{name:"ذخیرهٔ پیش‌نویس",exact:true})});
 await form.waitFor();
 const {data:list}=await (await page.request.get(base+"/admin/api/announcements")).json();
 const latest=list.find(a=>a.title==="Bilingual title");assert.ok(latest);
 await form.locator('[name="announcement"]').selectOption(latest.id);
 assert.equal(await form.locator('[name="title_fa"]').inputValue(),"عنوان دوزبانه");
 assert.equal(await form.locator('[name="message_en"]').inputValue(),"English translation");
 assert.ok((await form.locator('.notice').textContent()).includes("English translation"));
 assert.ok((await form.locator('.notice').textContent()).includes("متن فارسی"));
 const saved=page.waitForResponse(r=>r.url()===base+"/admin/api/notifications" && r.request().method()==="POST");
 await form.getByRole("button",{name:"ذخیرهٔ پیش‌نویس",exact:true}).click();
 assert.equal((await saved).status(),201);
 const {data:drafts}=await (await page.request.get(base+"/admin/api/notifications")).json();
 assert.equal(drafts[0].draft.localizedMessages.fa,"متن فارسی");
 assert.equal(drafts[0].draft.audience,"ALL");
 // Take a local screenshot of the bilingual editor, without sending a push.
 await page.locator('[name="announcement"]').selectOption(latest.id);
 await page.screenshot({path:"/tmp/spd-announcement-localization-admin.png",fullPage:true});
 assert.deepEqual(errors,[]);
 console.log("PASS: Persian-only, English-only, bilingual, blank rejection, RTL/LTR fields, previews, linked draft persistence; no pushes sent");
} finally {await browser.close();}
