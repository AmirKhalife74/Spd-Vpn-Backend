import assert from 'node:assert/strict';
import {chromium} from 'playwright';
const base='http://127.0.0.1:18086'; // NEVER production: writes require disposable validation-only fixture.
const browser=await chromium.launch({...(process.env.SPD_BROWSER_EXECUTABLE?{executablePath:process.env.SPD_BROWSER_EXECUTABLE}:{})});
const results=[];
try {
 for(const lang of ['fa','en']) {
  const context=await browser.newContext({viewport:{width:1440,height:1000}});
  await context.addInitScript(lang=>{localStorage.setItem('spd-admin-language',lang);localStorage.setItem('spd-free-language',lang);},lang);
  const page=await context.newPage(),errors=[],failed=[];
  page.on('pageerror',e=>errors.push(e.message));page.on('dialog',d=>d.accept());
  page.on('response',r=>{if(r.status()>=400&&r.url().includes('/admin/api/')&&!r.url().endsWith('/session'))failed.push([new URL(r.url()).pathname,r.status()]);});
  const response=await page.goto(base+'/admin');assert.equal(response.headers()['x-spd-validation-only'],'true');
  assert.match(response.headers()['cache-control'],/no-store/);
  const assets=await page.locator('script[src],link[rel=stylesheet]').evaluateAll(nodes=>nodes.map(n=>n.getAttribute('src')??n.getAttribute('href')));
  assert.equal(assets.length,6);assert.ok(assets.every(url=>url.includes('v=vpn-features-1')));
  for(const url of assets){const r=await page.request.get(base+url);assert.equal(r.status(),200);assert.match(r.headers()['cache-control'],/no-store/);}
  await page.locator('#login-form [name=username]').fill('local-qa');await page.locator('#login-form [name=password]').fill('local-only-validation-password');await page.locator('#login-form button').click();
  await page.locator('[data-metric=registered_users]').waitFor();
  assert.equal(await page.locator('html').getAttribute('dir'),lang==='fa'?'rtl':'ltr');
  const links=await page.locator('nav a').evaluateAll(nodes=>nodes.map(n=>({href:n.getAttribute('href'),label:n.textContent.trim()})));
  assert.equal(links.length,13);assert.equal(new Set(links.map(x=>x.href)).size,13);assert.equal(new Set(links.map(x=>x.label)).size,13);
  const allLabels=await page.locator('nav a,nav .nav-section').allTextContents();assert.equal(new Set(allLabels.map(s=>s.trim())).size,allLabels.length);
  async function ready(){await page.waitForFunction(()=>!document.querySelector('#content .loading-skeleton')&&document.querySelector('#content')?.innerText.trim().length>0);assert.equal(await page.locator('#content .error-box').count(),0,await page.locator('#content').innerText());}
  async function nav(href){if(await page.evaluate(()=>innerWidth<760&&document.body.classList.contains('sidebar-collapsed')))await page.getByRole('button',{name:'Toggle sidebar / تغییر نوار کناری',exact:true}).click();const endpoint=({'#features':'vpn-features','#dashboard':'analytics/report','#fm-analytics':'analytics/report','#finance':'analytics/report','#analytics-settings':'analytics/settings','#users':'users','#plans':'plans','#free':'free','#freemium':'freemium','#content':'releases','#notifications':'notifications','#operations':'operations','#audit':'audit'})[href];console.log(`NAV ${lang} ${href} width=${await page.evaluate(()=>innerWidth)}`);const requested=page.waitForResponse(r=>r.request().method()==='GET'&&new URL(r.url()).pathname==='/admin/api/'+endpoint);requested.catch(()=>{});try{await page.locator(`nav a[href="${href}"]`).click();await requested;}catch(error){await page.screenshot({path:`build/admin-hotfix-error-${lang}.png`});console.log({lang,href,url:page.url(),body:await page.locator('body').getAttribute('class')});throw error;}await page.waitForURL(url=>url.hash===href);await ready();}
  for(const link of links){await nav(link.href);assert.ok((await page.locator('#content').innerText()).trim().length>0);}
  const csrf=(await(await context.request.get(base+'/admin/api/session')).json()).data.csrfToken;
  async function data(path){const r=await context.request.get(base+'/admin/api/'+path);assert.equal(r.status(),200);return(await r.json()).data;}
  assert.equal((await data('users?limit=1&offset=0')).total,25+results.length,'Start a fresh SPD_ADMIN_FULL_FIXTURE=true fixture before this write test');
  async function settled(id){let result;for(let i=0;i<80;i++){result=await data('users/'+id);if(result.syncState==='SYNCED')return result;assert.notEqual(result.syncState,'FAILED');await page.waitForTimeout(500);}throw Error('Fixture synchronization timeout');}
  await nav('#users');
  const next=page.locator('.pagination button').last();assert.equal(await next.isEnabled(),true);const oldNext=await next.elementHandle();await next.click();await page.waitForFunction(el=>!el.isConnected,oldNext);await ready();
  const previous=page.locator('.pagination button').first(),oldPrevious=await previous.elementHandle();await previous.click();await page.waitForFunction(el=>!el.isConnected,oldPrevious);await ready();
  const create=page.locator('#content form').filter({has:page.locator('input[name=username]')});const cap=create.locator('[name=maxActiveDevices]');
  for(const invalid of ['0','1.5','2147483648']){await cap.fill(invalid);assert.equal(await cap.evaluate(e=>e.checkValidity()),false);}
  await cap.fill('1');const name=`ui-${lang}-${Date.now().toString(36)}`,password='fixture-user-password-123';
  await create.locator('[name=username]').fill(name);await create.locator('[name=password]').fill(password);await create.locator('[name=planId]').selectOption('MONTH_1');
  await cap.fill('1');const submitted=page.waitForRequest(r=>r.method()==='POST'&&new URL(r.url()).pathname==='/admin/api/users');await create.locator('button[type=submit]').click();assert.equal((await submitted).postDataJSON().maxActiveDevices,1);await page.waitForURL(/#user\/[a-f0-9-]+$/);const id=new URL(page.url()).hash.split('/')[1];await ready();
  let account=await settled(id);assert.equal(account.maxActiveDevices,1);
  async function clientLogin(credential,pw=password){return context.request.post(base+'/v1/account/login',{data:{username:name,password:pw,installationCredential:credential}});}
  const first=await clientLogin('A'.repeat(43));assert.equal(first.status(),200);const firstToken=(await first.json()).data.accessToken;
  const denied=await clientLogin('B'.repeat(43));assert.equal(denied.status(),409);assert.equal((await denied.json()).error.code,'ACCOUNT_DEVICE_LIMIT_REACHED');
  assert.equal((await context.request.get(base+'/v1/account/me',{headers:{Authorization:'Bearer '+firstToken}})).status(),200);
  await page.reload();await ready();
  const devices=await data(`users/${id}/login-devices`);assert.equal(devices.enforcementEnabled,true);assert.equal(devices.devices.length,1);
  const row=page.getByRole('row').filter({has:page.getByText(devices.devices[0].id,{exact:true})});const revoked=page.waitForResponse(r=>r.request().method()==='DELETE'&&r.url().includes('/login-devices/'));await row.getByRole('button').click();assert.equal((await revoked).status(),200);
  assert.equal((await context.request.get(base+'/v1/account/me',{headers:{Authorization:'Bearer '+firstToken}})).status(),401);
  assert.equal((await clientLogin('B'.repeat(43))).status(),200); // Only explicit revocation frees the slot.
  const limitForm=page.locator('#content form').filter({has:page.locator('[name=maxActiveDevices]')});
  await limitForm.locator('[name=maxActiveDevices]').fill('3');const limited=page.waitForResponse(r=>r.request().method()==='PUT'&&r.url().endsWith('/login-device-limit'));await limitForm.locator('[type=submit]').click();assert.equal((await limited).status(),200);await page.reload();await ready();assert.equal((await data('users/'+id)).maxActiveDevices,3);
  await limitForm.locator('[name=maxActiveDevices]').fill('');const unlimited=page.waitForResponse(r=>r.request().method()==='PUT'&&r.url().endsWith('/login-device-limit'));await limitForm.locator('[type=submit]').click();assert.equal((await unlimited).status(),200);assert.equal((await data('users/'+id)).maxActiveDevices??null,null);await page.reload();await ready();
  const subscription=page.locator('#content form').filter({has:page.locator('select[name=action]')});
  const before=account.requested.expiresAtEpochMillis;await subscription.locator('[type=submit]').waitFor({state:'visible'});await page.waitForFunction(()=>!document.querySelector('select[name=action]')?.form.querySelector('[type=submit]').disabled);
  await subscription.locator('[name=action]').selectOption('RENEW');await subscription.locator('[name=planId]').selectOption('MONTH_1');const saved=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/subscription'));await subscription.locator('[type=submit]').click();assert.equal((await saved).status(),202);account=await settled(id);assert.ok(account.requested.expiresAtEpochMillis>before);
  await page.waitForFunction(()=>!document.querySelector('select[name=action]')?.form.querySelector('[type=submit]').disabled);
  await subscription.locator('[name=action]').selectOption('CHANGE_PLAN');await subscription.locator('[name=planId]').selectOption('MONTH_3');const changedPlan=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/subscription'));await subscription.locator('[type=submit]').click();assert.equal((await changedPlan).status(),202);account=await settled(id);assert.equal(account.planId,'MONTH_3');await page.reload();await ready();
  const passwordForm=page.locator('#content form').filter({has:page.locator('input[name=password]')});const replacement='fixture-replacement-password-123';await passwordForm.locator('[name=password]').fill(replacement);const changed=page.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/password'));await passwordForm.locator('[type=submit]').click();assert.equal((await changed).status(),200);assert.equal((await clientLogin('C'.repeat(43),replacement)).status(),200);
  await nav('#users');const search=page.locator('#content form').filter({has:page.locator('[name=q]')});await search.locator('[name=q]').fill(name);const oldSearch=await search.elementHandle();await search.locator('[type=submit]').click();await page.waitForFunction(el=>!el.isConnected,oldSearch);await page.getByText(name,{exact:true}).waitFor();assert.equal(await page.locator('tbody tr').count(),1);
  // Every section is also rendered on mobile in its selected writing direction.
  await page.setViewportSize({width:390,height:844});await page.waitForFunction(()=>document.body.classList.contains('sidebar-collapsed'));
  for(const link of links){await nav(link.href);await page.waitForTimeout(50);assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),`${lang} ${link.href} overflows`);}
  await page.setViewportSize({width:1440,height:1000});assert.deepEqual(errors,[]);assert.deepEqual(failed,[]);
  console.log(`PASS: ${lang} all sections, user/device/subscription actions, mobile layout`);
  results.push({language:lang,sections:links.length,mobile:true,creation:true,pagination:true,deviceLimits:true,firstLoginWins:true,revocation:true,renewal:true,planChange:true,passwordChange:true,cacheInvalidation:true});await context.close();
 }
 console.log(JSON.stringify({passed:true,results}));
}finally{await browser.close()}
