import { chromium } from 'playwright';
import assert from 'node:assert/strict';
import { readFile, mkdir } from 'node:fs/promises';
import http from 'node:http';

// Deterministic UI contract test. No production credentials, subscriptions or network requests.
const root = new URL('../src/main/resources/admin/', import.meta.url);
const app = await readFile(new URL('app.js', root), 'utf8');
const css = await readFile(new URL('styles.css', root), 'utf8');
const html = await readFile(new URL('index.html', root), 'utf8');
const sources = [
 {id:'approved',name:'Approved test source',host:'feeds.example.org',state:'APPROVED',collectionEnabled:true,probingEnabled:true,publicationEnabled:false,fetchStatus:'NEVER',nextFetchAt:0,permissionEvidence:'Original permission review record',acceptedCount:0,rejectedCount:0,queuedCount:0,qualifiedCount:0,publishedCount:0},
 {id:'pending',name:'Pending source with a long wrapping name',host:'another-feed.example.org',state:'PENDING',collectionEnabled:true,probingEnabled:true,publicationEnabled:false,fetchStatus:'NEVER',nextFetchAt:null,permissionEvidence:'Pending review',acceptedCount:0},
];
const writes=[];
const server=http.createServer(async(req,res)=>{
 req.url=new URL(req.url,'http://127.0.0.1').pathname;
 res.setHeader('Content-Type','application/json');
 const send=data=>res.end(JSON.stringify({success:true,data}));
 if(req.url==='/admin/app.js'){res.setHeader('Content-Type','text/javascript; charset=utf-8');return res.end(app.slice(0,app.indexOf('$("login-form").addEventListener')));}
 if(req.url==='/admin/styles.css'){res.setHeader('Content-Type','text/css');return res.end(css);}
 if(req.url==='/admin/api/free-xray/sources/approved/fetch'){writes.push(req.method);res.statusCode=202;return send({status:'SCHEDULED'});}
 if(req.url==='/admin/api/freemium/settings')return send({enabled:false,temporarySeconds:120,temporaryBytes:20000000,rewardedSeconds:1800,rewardedBytes:250000000,dailySessions:3,dailyRewards:6,dailyGrantedBytes:1560000000,dailyGlobalSessions:500,maxActiveSessions:50,cleanupAfterMinutes:60,eligibleServers:['fixture-server']});
 if(req.url==='/admin/api/freemium')return send({sessions:[],totalUsedBytes:0,activeSessions:0,cleanedSessions:0});
 if(req.url==='/admin/api/free-xray/pool')return send({capacity:50,refillThreshold:40,discovering:false,healthy:50,retained:50,quarantined:0,confirmedFailures:0,clientVerified:4,queuedRechecks:2});
 if(req.url==='/admin/api/free-xray/client-health')return send([{endpointId:'12345678-1234-1234-1234-123456789abc',revision:1,clientVerified:true,serverQualified:true,successRate:0.9,successfulSessions:12,failedSessions:1,lastSuccessfulAt:Date.now(),confidence:0.45,latencyMs:200}]);
 if(req.url==='/admin/api/free-xray/sources')return send({enabled:true,sources});
 if(req.url==='/admin/api/free')return send({status:'STALE',serverCount:7,source:{stale:true}});
 if(req.url==='/admin/api/free-xray/settings')return send({freeProvider:'VPN_GATE',vpnGateCollectionEnabled:true,vpnGateProbingEnabled:true,xrayCollectionEnabled:false,xrayProbingEnabled:false,xrayPublicationEnabled:false,poolCapacity:50,poolRefillThreshold:40,poolRevalidationMinutes:5,poolVerifiedRevalidationMinutes:5,poolQuarantineMinutes:2,maxFeedBytes:8388608,maxFeedRows:30000,collectionIntervalMinutes:60,probeConcurrency:2,probesPerSweep:8,newProbesPerSweep:2,maxLatencyMs:5000,minDownloadBytesPerSecond:32768});
 res.setHeader('Content-Type','text/html; charset=utf-8');res.end(html);
});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const browser=await chromium.launch({headless:true,...(process.env.SPD_BROWSER_EXECUTABLE?{executablePath:process.env.SPD_BROWSER_EXECUTABLE}:{})});
const folder=process.env.SPD_SCREENSHOTS_DIR||'/tmp/spd-free-xray-admin-screenshots';await mkdir(folder,{recursive:true});
try{
 const page=await browser.newPage();const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.goto(`http://127.0.0.1:${server.address().port}/`);
 await page.evaluate(async()=>{document.getElementById('login').classList.add('hidden');document.getElementById('workspace').classList.remove('hidden');currentPage='free';generation=1;csrf='test-only';await free(1);});
 for(const width of [375,1440])for(const language of ['fa','en']){
  await page.setViewportSize({width,height:1100});
  await page.evaluate(async lang=>{fxLanguage=lang;await free(1);},language);
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,`${language} ${width} horizontal overflow`);
  assert.equal(await page.locator('[role="switch"]').count(),6);
  assert.equal(await page.locator('#page-title').textContent(),language==='fa'?'منابع Free Xray':'Free Xray sources');
  assert.equal(await page.locator('#fx-client-health .badge.APPROVED').textContent(),language==='fa'?'تأییدشده توسط کاربر':'Client Verified');
  assert.equal(await page.locator('#fx-client-health article').count(),1);
  assert.match(await page.locator('#fx-pool').textContent(),/50|۵۰/);
  assert.equal(await page.locator('input[name=poolCapacity]').inputValue(),'50');
  assert.equal(await page.locator('select[name=freeProvider]').inputValue(),'VPN_GATE');
  assert.equal(await page.locator('input[name=xrayCollectionEnabled]').isChecked(),false);
  assert.equal(await page.locator('input[name=vpnGateProbingEnabled]').isChecked(),true);
  assert.equal(await page.locator('[data-source-id="pending"] button.primary').isDisabled(),true);
  assert.equal(await page.locator('[data-source-id="approved"] button.primary').isEnabled(),true);
  await page.screenshot({path:`${folder}/${language}-${width}.png`,fullPage:true});
 }
 await page.locator('[data-source-id="approved"] button.primary').click();
 assert.deepEqual(writes,['POST']);
 assert.equal(await page.locator('[data-source-id="approved"] details p').textContent(),'Original permission review record');
 for(const width of [375,1440])for(const language of ['fa','en']){
  await page.setViewportSize({width,height:1100});
  await page.evaluate(async lang=>{currentPage='freemium';fxLanguage=lang;await freemiumPage(1);},language);
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,`freemium ${language} ${width} horizontal overflow`);
  assert.equal(await page.locator('input[name=enabled]').isChecked(),false);
  assert.equal(await page.locator('input[name=temporarySeconds]').inputValue(),'120');
  assert.equal(await page.locator('input[name=rewardedBytes]').inputValue(),'250000000');
  assert.equal(await page.locator('input[name=eligibleServers]').inputValue(),'fixture-server');
 }
 assert.deepEqual(await page.evaluate(()=>Object.keys(fmCopy.fa).sort()),await page.evaluate(()=>Object.keys(fmCopy.en).sort()));
 assert.deepEqual(errors,[]);
 // The translation catalog must cover identical keys in both languages.
 assert.deepEqual(await page.evaluate(()=>Object.keys(fxCopy.fa).sort()),await page.evaluate(()=>Object.keys(fxCopy.en).sort()));
 console.log('Free Xray admin: bilingual desktop/mobile layouts, approval gates, independent controls and manual fetch passed.');
}finally{await browser.close();await new Promise(r=>server.close(r));}
