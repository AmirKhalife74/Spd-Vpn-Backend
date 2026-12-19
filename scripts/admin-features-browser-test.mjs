import assert from 'node:assert/strict';
import {chromium} from 'playwright';
const base='http://127.0.0.1:18086'; // Disposable full fixture only. Never production.
const browser=await chromium.launch({...(process.env.SPD_BROWSER_EXECUTABLE?{executablePath:process.env.SPD_BROWSER_EXECUTABLE}:{})});
try {
 for(const language of ['fa','en']) {
  const context=await browser.newContext({viewport:{width:1280,height:1000}});
  await context.addInitScript(lang=>localStorage.setItem('spd-admin-language',lang),language);
  const page=await context.newPage(),errors=[];page.on('pageerror',e=>errors.push(e.message));
  const response=await page.goto(base+'/admin#features');assert.equal(response.headers()['x-spd-validation-only'],'true');
  await page.locator('#login-form [name=username]').fill('local-qa');await page.locator('#login-form [name=password]').fill('local-only-validation-password');await page.locator('#login-form button').click();
  const editor=page.locator('#content form').filter({has:page.locator('[name=freeEnabled]')});await editor.waitFor();
  assert.equal(await page.locator('html').getAttribute('dir'),language==='fa'?'rtl':'ltr');
  await page.getByRole('button',{name:'☼ / ☾',exact:true}).click();assert.equal(await page.locator('html').getAttribute('data-theme'),'light');
  async function config(){const r=await context.request.get(base+'/admin/api/vpn-features');assert.equal(r.status(),200);return(await r.json()).data;}
  const before=await config();await editor.locator('[name=freeEnabled]').uncheck();await editor.locator('[type=submit]').click();await page.getByRole('dialog').getByRole('button').first().click();assert.deepEqual(await config(),before);
  await page.reload();await editor.waitFor();
  let revision=before.revision;
  for(const [freeEnabled,freemiumEnabled] of [[false,true],[false,false],[true,false],[true,true]]) {
   const old=await config();await editor.locator('[name=freeEnabled]').setChecked(freeEnabled);await editor.locator('[name=freemiumEnabled]').setChecked(freemiumEnabled);
   const handle=await editor.elementHandle();const saved=page.waitForResponse(r=>r.request().method()==='PUT'&&r.url().endsWith('/vpn-features'));
   await editor.locator('[type=submit]').click();
   if(old.freeEnabled&&!freeEnabled||old.freemiumEnabled&&!freemiumEnabled)await page.getByRole('dialog').getByRole('button').last().click();
   assert.equal((await saved).status(),200);await page.waitForFunction(el=>!el.isConnected,handle);
   assert.deepEqual(await config(),{freeEnabled,freemiumEnabled,revision:++revision});
   const boot=await context.request.get(base+'/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=13');assert.equal(boot.status(),200);assert.deepEqual((await boot.json()).data.vpnFeatures,await config());
   assert.equal((await context.request.get(base+'/v1/servers')).status(),freeEnabled?200:403);
   assert.equal((await context.request.get(base+'/v2/free/servers')).status(),freeEnabled?200:403);
  }
  await page.setViewportSize({width:390,height:844});await page.waitForFunction(()=>document.body.classList.contains('sidebar-collapsed'));assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
  assert.deepEqual(errors,[]);await context.close();
 }
 console.log('PASS: FA/EN, all four combinations, confirmation cancel/accept, persisted revision/bootstrap, public Free denial, mobile RTL/LTR; fixture only');
}finally{await browser.close()}
