import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {writeFileSync} from 'node:fs';
import {chromium} from 'playwright';
const base='http://127.0.0.1:18086';
const browser=await chromium.launch({executablePath:process.env.SPD_BROWSER_EXECUTABLE});
const results={fixture:'isolated loopback; synthetic accounts; no live providers',baseline:'8b4c5ae',notes:'Old dashboard has fewer metrics; HTTP/UI comparisons are workload observations, not an equivalent-report speedup.'};
try {
 for(const baseline of [true,false]) {
  const context=await browser.newContext({viewport:{width:1440,height:1000}}),page=await context.newPage();
  if(baseline)for(const [file,type] of [['index.html','text/html'],['app.js','application/javascript'],['styles.css','text/css']]) {
   const body=execFileSync('git',['show',`8b4c5ae:src/main/resources/admin/${file}`],{encoding:'utf8'});
   await page.route(file==='index.html'?/\/admin(?:\?.*)?$/:new RegExp(`/admin/${file.replace('.','\\.')}(?:\\?.*)?$`),async route=>{const original=await route.fetch();await route.fulfill({response:original,body,contentType:type})});
  }
  const r=await page.goto(base+'/admin');assert.equal(r.headers()['x-spd-validation-only'],'true');
  await page.locator('#login-form [name="username"]').fill('local-qa');await page.locator('#login-form [name="password"]').fill('local-only-validation-password');
  const start=performance.now();await page.locator('#login-form button').click();
  await page.locator(baseline?'.metric':'[data-metric="registered_users"]').first().waitFor();const firstDashboardMs=performance.now()-start;
  const endpoint=baseline?'dashboard':'analytics/report?from=2026-12-10&to=2026-12-16';
  const times=await page.evaluate(async endpoint=>{const values=[];for(let i=0;i<30;i++){const t=performance.now();const r=await fetch('/admin/api/'+endpoint);if(!r.ok)throw new Error(String(r.status));await r.json();values.push(performance.now()-t)}return values.sort((a,b)=>a-b)},endpoint);
  const cdp=await context.newCDPSession(page);await cdp.send('Performance.enable');const metrics=(await cdp.send('Performance.getMetrics')).metrics;
  results[baseline?'before':'after']={httpMedianMs:times[15],httpP95Ms:times[28],loginToDashboardMs:firstDashboardMs,jsHeapUsedBytes:metrics.find(x=>x.name==='JSHeapUsedSize')?.value,domNodes:await page.locator('*').count()};await context.close();
 }
 writeFileSync('/tmp/spd-admin-performance.json',JSON.stringify(results,null,2));console.log(JSON.stringify(results,null,2));
}finally{await browser.close()}
