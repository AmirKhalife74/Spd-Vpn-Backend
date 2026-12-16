import assert from "node:assert/strict";
import {chromium} from "playwright";
const base="http://127.0.0.1:18086";
const browser=await chromium.launch({...(process.env.SPD_BROWSER_EXECUTABLE?{executablePath:process.env.SPD_BROWSER_EXECUTABLE}:{})});
try{
 const page=await browser.newPage({viewport:{width:1440,height:1000}}),errors=[];page.on("pageerror",e=>errors.push(e.message));
 const response=await page.goto(base+"/admin");assert.equal(response.headers()["x-spd-validation-only"],"true");
 await page.locator('#login-form [name="username"]').fill("local-qa");await page.locator('#login-form [name="password"]').fill("local-only-validation-password");await page.locator('#login-form button').click();
 await page.locator('[data-metric="registered_users"]').waitFor();
 await page.getByRole("button",{name:"فارسی / English",exact:true}).click();
 await page.waitForFunction(()=>document.documentElement.lang==="en");await page.getByRole("heading",{name:"Accounts & activity",exact:true}).waitFor();assert.equal(await page.locator("html").getAttribute("dir"),"ltr");
 await page.locator('.chart-legend button').first().click();assert.equal(await page.locator('.chart-legend button').first().getAttribute("aria-pressed"),"false");
 await page.getByRole("button",{name:"☼ / ☾",exact:true}).click();assert.equal(await page.locator("html").getAttribute("data-theme"),"light");
 await page.screenshot({path:"/tmp/spd-admin-analytics-light-en.png",fullPage:true});
 await page.getByRole("button",{name:"Toggle sidebar / تغییر نوار کناری",exact:true}).click();assert.ok((await page.locator("body").getAttribute("class")).includes("sidebar-collapsed"));await page.getByRole("button",{name:"Toggle sidebar / تغییر نوار کناری",exact:true}).click();
 await page.locator('a[href="#fm-analytics"]').click();await page.locator('[data-metric="verified_rewards"]').waitFor();
 await page.locator('a[href="#finance"]').click();await page.locator('[data-metric="admob_revenue"]').waitFor();assert.equal(await page.locator('[data-metric="admob_revenue"] strong').textContent(),"Unavailable");
 await page.locator('a[href="#analytics-settings"]').click();await page.getByRole("heading",{name:"Analytics & cost model",exact:true}).waitFor();
 await page.locator('a[href="#content"]').click();await page.getByRole("button",{name:"Save release",exact:true}).waitFor();
 await page.locator('a[href="#dashboard"]').click();await page.locator('[data-metric="registered_users"]').waitFor();
 await page.getByRole("button",{name:"فارسی / English",exact:true}).click();await page.waitForFunction(()=>document.documentElement.dir==="rtl");
 await page.getByRole("button",{name:"☼ / ☾",exact:true}).click();assert.equal(await page.locator("html").getAttribute("data-theme"),"dark");
 await page.setViewportSize({width:390,height:844});await page.waitForFunction(()=>document.body.classList.contains("sidebar-collapsed"));
 await page.waitForTimeout(350);
 assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
 await page.screenshot({path:"/tmp/spd-admin-analytics-dark-fa-mobile.png",fullPage:true});
 assert.deepEqual(errors,[]);console.log("PASS: dashboards, charts, English/Persian, light/dark, mobile, sidebar, release management, truthful unavailable revenue");
}finally{await browser.close();}
