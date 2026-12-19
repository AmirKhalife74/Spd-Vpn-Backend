"use strict";
// Reuses the existing same-origin, static Ktor panel structure. Remote text is never HTML.
const $ = id => document.getElementById(id);
const titles = {features:"مدیریت قابلیت‌ها","fm-analytics":"آمار فریمیوم",finance:"درآمد و هزینه","analytics-settings":"تنظیمات آمار",freemium:"فریمیوم / Freemium",notifications:"اعلان‌ها",operations:"آمار عملیاتی",dashboard:"داشبورد",users:"کاربران و اشتراک‌ها",user:"جزئیات حساب",plans:"تنظیم پلن‌ها",free:"سرورهای رایگان",audit:"تاریخچهٔ عملیات",content:"انتشار نسخه و پیام"};
let csrf = "", generation = 0, detailTimer, toastTimer, currentPage = "dashboard";
const fa = {format:value=>new Intl.NumberFormat(globalThis.spdUi?.lang==="en"?"en-US":"fa-IR").format(value)};
function ut(value){return globalThis.spdUi?.translate(value)??value;}
const date = value => value == null ? ut("بدون انقضای زمانی") : new Date(value).toLocaleString(globalThis.spdUi?.lang==="en"?"en-GB":"fa-IR");
const quota = (value, known = true) => !known ? ut("نامشخص") : value == null ? ut("نامحدود") : fa.format(value / 1073741824) + " GiB";
const usage = value => value == null ? ut("نامشخص") : fa.format(value / 1073741824) + " GiB";
const syncNames = {PENDING:"در انتظار همگام‌سازی",SYNCED:"تأیید شده",FAILED:"نیاز به بررسی"};
function node(tag, attrs = {}, children = []) {
  const e = document.createElement(tag);
  for (const [key,value] of Object.entries(attrs)) {
    if (key.startsWith("on")) e.addEventListener(key.slice(2).toLowerCase(), value);
    else if (key === "className") e.className = value;
    else if (key === "text") e.textContent = value;
    else if (key in e) e[key] = value;
    else e.setAttribute(key, value);
  }
  for (const child of [children].flat()) if (child != null) e.append(typeof child === "string" ? document.createTextNode(child) : child);
  return e;
}
const text = (tag,value,cls="") => node(tag,{text:String(value),className:cls});
const badge = state => text("span",ut(syncNames[state] || state),"badge "+state);
const card = (title,children) => node("section",{className:"card"},[text("h2",title),...children]);
const notice = message => text("div",message,"notice");
function toast(message,error=false) {
  $("toast").textContent=message; $("toast").className="toast"+(error?" error":"");
  clearTimeout(toastTimer);toastTimer=setTimeout(()=>$("toast").classList.add("hidden"),7000);
}
function responseFailure(status) {
  if(globalThis.spdUi?.lang==="en")return status===401?"Your admin session expired. Sign in again.":status===403?"Request rejected (HTTP 403). Refresh and check your session and permissions.":status===429?"Too many requests. Try again shortly.":status>=500?`The service is temporarily unavailable (HTTP ${status}). Try again later.`:`Request failed (HTTP ${status}). Review the input and retry.`;
  if(status===403)return "درخواست مدیریتی توسط سرور یا درگاه رد شد (HTTP 403). صفحه را تازه‌سازی کن و دوباره وارد شو؛ اگر ادامه داشت با مدیر سرور تماس بگیر.";
  if(status===401)return "نشست مدیریت معتبر نیست یا منقضی شده است (HTTP 401)؛ دوباره وارد شو.";
  if(status===429)return "درخواست‌های زیادی ارسال شده است (HTTP 429)؛ کمی بعد دوباره تلاش کن.";
  if(status>=500)return `سرویس موقتاً در دسترس نیست (HTTP ${status})؛ کمی بعد دوباره تلاش کن.`;
  return `پاسخ سرویس در قالب مورد انتظار نیست (HTTP ${status})؛ صفحه را تازه‌سازی کن و دوباره تلاش کن.`;
}
async function api(path,method="GET",body,key) {
  const requestSession=csrf;
  const headers={Accept:"application/json"};
  const apkUpload=body instanceof File;
  if(method!=="GET") {headers["Content-Type"]=apkUpload?"application/vnd.android.package-archive":"application/json";if(csrf)headers["X-CSRF-Token"]=csrf;}
  if(key)headers["Idempotency-Key"]=key;
  let response;
  try{response=await fetch("/admin/api/"+path,{method,headers,credentials:"same-origin",cache:"no-store",signal:AbortSignal.timeout(apkUpload?600000:120000),body:apkUpload?body:body===undefined?undefined:JSON.stringify(body)});}
  catch{throw new Error("پاسخ سرور دریافت نشد؛ اتصال را بررسی و با همان فرم دوباره تلاش کنید");}
  if(response.headers.get("X-SPD-Validation-Only")==="true"&&!$("validation-only"))document.body.prepend(node("aside",{id:"validation-only",className:"notice",text:ut("اعتبارسنجی محلی · دادهٔ آزمایشی · ارسال متوقف")}));
  if(response.status===401 && path!=="login" && path!=="session" && requestSession===csrf) showLogin();
  let data;try{data=await response.json();}catch{throw new Error(responseFailure(response.status));}
  if(data===null || typeof data!=="object" || typeof data.success!=="boolean" ||
    (data.success && !Object.hasOwn(data,"data")))throw new Error(responseFailure(response.status));
  if(!response.ok || data.success!==true) {
    const code=data.error?.code;
    if(code==="CSRF_INVALID")throw new Error("اعتبار امنیتی درخواست معتبر نیست (HTTP 403)؛ صفحه را تازه‌سازی کن و دوباره وارد شو.");
    if(code==="ORIGIN_INVALID")throw new Error("مبدأ درخواست مدیریتی معتبر نیست (HTTP 403)؛ پنل را از آدرس اصلی و امن آن باز کن.");
    const failure=new Error(typeof data.error?.message==="string" && data.error.message ? data.error.message : responseFailure(response.status));failure.code=code;if(globalThis.spdUi?.lang==="en" && /[\u0600-\u06ff]/.test(failure.message))failure.message=responseFailure(response.status)+(code?` [${code}]`:"");throw failure;
  }
  return data.data;
}
function showLogin() {csrf="";clearTimeout(detailTimer);generation++;$("workspace").classList.add("hidden");$("login").classList.remove("hidden");}
function showWorkspace(session) {csrf=session.csrfToken;$("admin-name").textContent=session.username;$("login").classList.add("hidden");$("workspace").classList.remove("hidden");navigate();}
function button(label,action,cls="") {
  const b=node("button",{type:"button",text:label,className:cls});
  b.addEventListener("click",async()=>{if(b.disabled)return;b.disabled=true;try{await action();}catch(e){toast(e.message,true);}finally{b.disabled=false;}});
  return b;
}
function field(label,name,type="text",value="",extra={}) {return node("label",{},[label,node("input",{name,type,value,...extra})]);}
function selectField(label,name,options) {return node("label",{},[label,node("select",{name},options.map(([value,label])=>node("option",{value,text:label})))]);}
function form(children,submitLabel,action) {
  const f=node("form",{className:"stack"},[...children,node("button",{type:"submit",className:"primary",text:ut(submitLabel)})]);
  f.addEventListener("submit",async event=>{
    event.preventDefault();const b=f.querySelector('[type="submit"]');if(b.disabled)return;b.disabled=true;
    try{await action(new FormData(f),f);}catch(e){toast(e.message,true);}finally{b.disabled=false;}
  });return f;
}
function details(values) {return node("dl",{},values.flatMap(([label,value])=>[text("dt",label),text("dd",value)]));}
function table(headers,rows) {return node("div",{className:"table-wrap"},node("table",{},[
  node("thead",{},node("tr",{},headers.map(h=>text("th",h)))),
  node("tbody",{},rows.length?rows.map(row=>node("tr",{},row.map(value=>node("td",{},value)))):node("tr",{},node("td",{colSpan:headers.length,className:"empty",text:ut("هنوز داده‌ای وجود ندارد")}))) ]));}
function pagination(total,offset,limit,action) {const prev=button(ut("قبلی"),()=>action(Math.max(0,offset-limit)));prev.disabled=offset===0;const next=button(ut("بعدی"),()=>action(offset+limit));next.disabled=offset+limit>=total;return node("div",{className:"pagination"},[prev,text("small",`${fa.format(total)} ${globalThis.spdUi?.lang==="en"?"records":"رکورد"}`),next]);}
function render(children,expected) {if(expected!==generation)return;$("content").replaceChildren(...children);}
async function navigate() {
  clearTimeout(detailTimer);const expected=++generation;
  const [requested,id] = location.hash.slice(1).split("/");
  const page=Object.hasOwn(titles,requested)?requested:"dashboard";currentPage=page;
  $("page-title").textContent=ut(titles[page]||titles.dashboard);
  document.querySelectorAll("nav a").forEach(a=>a.classList.toggle("active",a.dataset.page===(page==="user"?"users":page)));
  render([node("div",{className:"loading-skeleton",role:"status",ariaLabel:ut("در حال دریافت داده…")},[node("span"),node("span"),node("span")])],expected);
  try{await ({features:()=>vpnFeaturesPage(expected),"fm-analytics":()=>analyticsDashboard(expected,"freemium"),finance:()=>analyticsDashboard(expected,"finance"),"analytics-settings":()=>analyticsSettings(expected),freemium:()=>freemiumPage(expected),dashboard:()=>dashboard(expected),users:()=>users(expected),user:()=>user(id,expected),plans:()=>plans(expected),free:()=>free(expected),audit:()=>audit(expected),notifications:()=>notifications(expected),operations:()=>operations(expected),content:()=>content(expected)})[page]?.();}
  catch(e){render([text("div",e.message,"error-box"),button(ut("تلاش دوباره"),navigate)],expected);}
}
async function dashboard(g) { await analyticsDashboard(g,"overview"); }

// Shared by create/list/detail; keep outside dashboard rendering.
function deviceLimitField(value) {
  return field(ut("حداکثر دستگاه‌های مجاز ورود (خالی یعنی نامحدود)"),"maxActiveDevices","number",value??"",
    {min:1,max:2147483647,step:1,dir:"ltr"});
}
function deviceLimitValue(data) {
  const value=data.get("maxActiveDevices");
  return value===""?null:Number(value);
}
const deviceLimit = account => account.maxActiveDevices==null?ut("نامحدود"):fa.format(account.maxActiveDevices);
async function users(g,offset=0,q="") {
  const [page,planList]=await Promise.all([api(`users?limit=20&offset=${offset}&q=${encodeURIComponent(q)}`),api("plans")]);
  const eligible=assignablePlans(planList);
  const search=form([field(ut("جست‌وجوی نام کاربری"),"q","search",q,{maxlength:128})],"جست‌وجو",data=>users(g,0,String(data.get("q"))));
  const requestKey=crypto.randomUUID();
  const create=form([field(ut("نام کاربری (لاتین)"),"username","text","",{required:true,minLength:3,maxLength:64,dir:"ltr",autocomplete:"off"}),
    field(ut("رمز ورود اپ"),"password","password","",{required:true,minLength:12,maxLength:256,autocomplete:"new-password"}),
    selectField(ut("پلن"),"planId",eligible.map(p=>[p.id,p.title])),
    deviceLimitField(),
    field(ut("شناسهٔ حساب موجود PasarGuard (اختیاری)"),"existingId","number","",{min:1}),
    node("label",{className:"check"},[node("input",{name:"confirm",type:"checkbox"}),"اتصال به حساب VPN موجود را تأیید می‌کنم"]),
    text("small",ut("برای حساب جدید، اعتبار از زمان ساخت آغاز می‌شود. اتصال به حساب موجود، تاریخ و سقف حجم واقعی آن را حفظ می‌کند."))],"ثبت حساب و درخواست همگام‌سازی",async(data,f)=>{
      const password=String(data.get("password"));
      try{const item=await api("users","POST",{username:data.get("username"),password,planId:data.get("planId"),existingPasarGuardUserId:data.get("existingId")?Number(data.get("existingId")):null,confirmExistingUser:data.get("confirm")==="on",maxActiveDevices:deviceLimitValue(data)},requestKey);
        toast("درخواست ثبت شد؛ نتیجهٔ همگام‌سازی را در جزئیات ببینید");location.hash="user/"+item.id;
      }finally{f.elements.password.value="";}
    });
  create.querySelector('[type="submit"]').disabled=eligible.length===0;
  if(!eligible.length)create.prepend(notice("پلن فعال و قابل تخصیص وجود ندارد؛ ابتدا تنظیمات پلن‌ها را بررسی کنید."));
  render([node("div",{className:"two-columns"},[card(ut("حساب‌های کاربران"),[search,table(["کاربر",ut("همگام‌سازی"),"انقضا","وضعیت اپ","سقف دستگاه‌های ورود",""],page.items.map(a=>[
    text("b",a.username,"ltr"),badge(a.syncState),date(a.requested.expiresAtEpochMillis),a.requested.disabled?"غیرفعال":"فعال‌سازی مجاز پس از تأیید",deviceLimit(a),button(ut("جزئیات"),()=>{location.hash="user/"+a.id;})])),pagination(page.total,offset,20,next=>users(g,next,q))]),card(ut("ساخت حساب"),[create])])],g);
}
async function user(id,g) {
  if(!/^[a-f0-9-]{36}$/.test(id||""))throw new Error("شناسهٔ حساب معتبر نیست");
  const [a,ops,planList,loginDevices]=await Promise.all([
    api("users/"+id),api(`users/${id}/operations`),api("plans"),api(`users/${id}/login-devices`)]);
  const eligible=assignablePlans(planList);
  const r=a.confirmed;const pending=a.syncState!=="SYNCED";
  const subscriptionKey=crypto.randomUUID(),toggleKey=crypto.randomUUID();
  const subscription=form([selectField(ut("عملیات"),"action",[["RENEW",ut("تمدید با حفظ اعتبار باقی‌مانده")],["CHANGE_PLAN",ut("تغییر پلن از زمان فعلی")]]),
    selectField(ut("پلن"),"planId",[["","پلن قابل تخصیص را انتخاب کنید"],...eligible.map(p=>[p.id,p.title])]),
    node("label",{className:"check"},[node("input",{name:"convert",type:"checkbox"}),"تبدیل دائمی به زمانی را صریحاً تأیید می‌کنم"]),
    text("small",ut("سقف حجم کل با پلن جایگزین می‌شود. مصرف قبلی خودکار صفر نمی‌شود. زمان‌ها از سرور محاسبه می‌شوند."))],"ثبت تغییر اشتراک",async data=>{
      if(!confirm("تغییر اشتراک و سقف حجم این حساب ثبت شود؟"))return;
      await api(`users/${id}/subscription`,"POST",{action:data.get("action"),planId:data.get("planId"),confirmLifetimeToTimed:data.get("convert")==="on"},subscriptionKey);toast("درخواست تغییر ثبت شد؛ منتظر تأیید بمانید");await user(id,g);
    });subscription.elements.planId.required=true;
  subscription.elements.planId.value=eligible.some(p=>p.id===a.planId)?a.planId:"";
  subscription.querySelector('[type="submit"]').disabled=pending||eligible.length===0;
  if(!eligible.length)subscription.prepend(notice("پلن فعال و قابل تخصیص وجود ندارد. اشتراک فعلی حساب بدون تغییر باقی می‌ماند."));
  const limitEditor=form([deviceLimitField(a.maxActiveDevices)],"ذخیرهٔ سقف دستگاه",async data=>{
    clearTimeout(detailTimer);
    await api(`users/${id}/login-device-limit`,"PUT",{maxActiveDevices:deviceLimitValue(data)});
    toast("سقف دستگاه ذخیره شد");
    await user(id,g);
  });
  limitEditor.addEventListener("input",()=>{if(g===generation)clearTimeout(detailTimer);});
  const devices=loginDevices.devices.filter(device=>!device.legacy);
  const legacySessions=loginDevices.devices.length-devices.length;
  const deviceRows=loginDevices.devices.map(device=>[
    device.legacy?"نشست نسخهٔ قدیمی":"دستگاه ثبت‌شده",
    text("span",device.id,"ltr"),device.lastActivityAtEpochMillis==null?"نامشخص":date(device.lastActivityAtEpochMillis),
    button(ut("لغو دسترسی"),async()=>{
      if(!confirm("دسترسی ورود این دستگاه یا نشست لغو شود؟"))return;
      clearTimeout(detailTimer);
      await api(`users/${id}/login-devices/${device.id}`,"DELETE");
      await user(id,g);
    },"danger")
  ]);
  const password=form([field(ut("رمز جدید ورود اپ"),"password","password","",{required:true,minLength:12,maxLength:256,autocomplete:"new-password"})],"تغییر رمز و ابطال نشست‌های اپ",async(data,f)=>{
    try{if(!confirm("رمز ورود اپ تغییر کند و نشست‌های قبلی باطل شوند؟"))return;await api(`users/${id}/password`,"POST",{password:data.get("password")});toast("رمز تغییر کرد؛ نشست‌های اپ باطل شدند");}finally{f.elements.password.value="";}
  });
  const toggle=button(a.requested.disabled?"فعال‌سازی مجدد":"غیرفعال‌کردن حساب",async()=>{
    if(!confirm(a.requested.disabled?"حساب بدون تمدید زمان دوباره فعال شود؟":"حساب SPD و دسترسی VPN غیرفعال شوند؟"))return;
    await api(`users/${id}/subscription`,"POST",{action:"SET_DISABLED",disabled:!a.requested.disabled},toggleKey);toast("درخواست ثبت شد؛ وضعیت VPN پس از همگام‌سازی تأیید می‌شود");await user(id,g);
  },a.requested.disabled?"":"danger");toggle.disabled=pending;
  const repairKey=crypto.randomUUID();
  const repair=a.syncState==="FAILED"&&!r&&ops[0]?.kind==="LINK"?card(ut("اصلاح اتصال تأییدنشده"),[form([
    field(ut("شناسهٔ درست کاربر PasarGuard"),"pgId","number",a.pasarGuardUserId||"",{required:true,min:1}),
    selectField(ut("نوع پلن متناسب با حساب موجود"),"planId",eligible.map(p=>[p.id,p.title]))],"اصلاح و اعتبارسنجی اتصال",async data=>{
      if(!confirm("شناسهٔ حساب VPN تأییدنشده جایگزین شود؟ اعتبار واقعی آن پس از خواندن حفظ می‌شود."))return;
      await api(`users/${id}/link`,"POST",{pasarGuardUserId:Number(data.get("pgId")),planId:data.get("planId"),confirm:true},repairKey);await user(id,g);
    })]):null;
  if(repair&&!eligible.length)repair.querySelector('[type="submit"]').disabled=true;
  render([node("div",{className:"toolbar"},[node("div",{className:"detail-heading"},[text("h2",a.username,"ltr"),badge(a.syncState)]),button(ut("بازگشت به کاربران"),()=>{location.hash="users";})]),
    ...(a.syncState==="FAILED"?[notice("عملیات کامل نشده است. مقدار درخواستی و تأییدشده را بررسی کنید. کد غیرحساس: "+(a.lastErrorCode||"نامشخص"))]:[]),
    ...(repair?[repair]:[]),
    node("div",{className:"two-columns"},[card(ut("درخواست SPD"),[details([["پلن",a.planId],["ساخت حساب",date(a.createdAtEpochMillis)],["انقضا",date(a.requested.expiresAtEpochMillis)],["سقف حجم کل",quota(a.requested.quotaBytes)],["وضعیت درخواستی",a.requested.disabled?"غیرفعال":"فعال"]])]),
      card(ut("وضعیت خوانده‌شده از PasarGuard"),[details([["شناسهٔ پایدار",a.pasarGuardUserId??"هنوز مرتبط نشده"],["وضعیت VPN",r?.status??"نامشخص"],["انقضا",r?date(r.expiresAtEpochMillis):"نامشخص"],["سقف حجم",quota(r?.quotaBytes,!!r)],["مصرف",usage(r?.usedBytes)],["آخرین مشاهده",a.lastObservedAtEpochMillis?date(a.lastObservedAtEpochMillis):"هنوز خوانده نشده"]])])]),
    node("div",{className:"actions"},[toggle,button(ut("خواندن وضعیت واقعی"),async()=>{await api(`users/${id}/refresh`,"POST",{});await user(id,g);}),
      ...(a.syncState==="FAILED"?[button(ut("تلاش دوباره / تطبیق با SPD"),async()=>{if(!confirm("عملیات ذخیره‌شده دوباره تطبیق داده شود؟ مقدار درخواستی SPD ممکن است روی PasarGuard اعمال شود."))return;await api(`users/${id}/retry`,"POST",{});await user(id,g);})]:[])]),
    node("div",{className:"two-columns"},[card(ut("تمدید و تغییر پلن"),[subscription]),card(ut("امنیت حساب"),[text("p",ut("رمز قبلی قابل مشاهده یا بازیابی نیست. تغییر رمز اپ، credential اجرایی VPN را تغییر نمی‌دهد."),"muted"),password])]),
    card(ut("دستگاه‌های مجاز ورود"),[
      details([["سقف دستگاه",deviceLimit(a)],["دستگاه‌های ثبت‌شده",fa.format(devices.length)],
        ["نشست‌های نسخهٔ قدیمی",fa.format(legacySessions)],
        ["وضعیت اجرا",loginDevices.enforcementEnabled?"آمادهٔ اجرا برای سقف‌های محدود":"در انتظار مهاجرت برنامه‌ها"],
        ...(a.maxConcurrentConnections==null?[]:[["سقف درخواستی قبلی VPN (بدون اجرا)",fa.format(a.maxConcurrentConnections)]])]),
      text("p",ut("این فهرست مربوط به مجوز ورود به حساب است. گزارش اتصال‌های فعال VPN در دسترس نیست."),"muted"),
      limitEditor,table(["نوع",ut("شناسه"),"آخرین ورود یا تمدید نشست",""],deviceRows)]),
    card(ut("عملیات همگام‌سازی"),[table(["عملیات",ut("وضعیت"),"تلاش","زمان","کد خطا"],ops.map(o=>[o.kind,badge(o.state),fa.format(o.attempts),date(o.createdAtEpochMillis),o.errorCode||"—"]))])],g);
  if(a.syncState==="PENDING"&&g===generation)detailTimer=setTimeout(()=>user(id,g).catch(e=>toast(e.message,true)),5000);
}
function assignablePlans(items) {return items.filter(p=>p.enabled!==false&&p.isAssignable!==false);}
function planEditor(p,creating,onSaved) {
  const editor=form([
    ...(creating?[field(ut("شناسهٔ ثابت پلن (لاتین؛ بعداً قابل تغییر نیست)"),"id","text","",{required:true,maxLength:64,pattern:"[A-Za-z0-9][A-Za-z0-9_-]{0,63}",dir:"ltr"})]:[text("small",ut("شناسهٔ ثابت: ")+p.id,"ltr")]),
    field(ut("عنوان"),"title","text",p.title,{required:true,maxLength:120}),
    field(ut("توضیح پیش‌فرض"),"description","text",p.description,{maxLength:500}),
    field(ut("عنوان فارسی (اختیاری)"),"titleFa","text",p.localizedTitles?.fa??"",{maxLength:120}),
    field(ut("عنوان انگلیسی (اختیاری)"),"titleEn","text",p.localizedTitles?.en??"",{maxLength:120}),
    field(ut("توضیح فارسی (اختیاری)"),"descriptionFa","text",p.localizedDescriptions?.fa??"",{maxLength:500}),
    field(ut("توضیح انگلیسی (اختیاری)"),"descriptionEn","text",p.localizedDescriptions?.en??"",{maxLength:500}),
    node("label",{className:"check"},[node("input",{type:"checkbox",name:"lifetime",checked:p.lifetime}),"بدون انقضای زمانی (حجم مستقل است)"]),
    field(ut("مدت دقیق به روز (۲۴ ساعت)"),"days","number",p.durationDays??"",{required:!p.lifetime,disabled:p.lifetime,min:1,max:3650,step:1}),
    field(ut("سقف حجم کل به بایت؛ خالی = نامحدود"),"quota","number",p.quotaBytes??"",{min:1,max:Number.MAX_SAFE_INTEGER,step:1,dir:"ltr"}),
    text("small",ut("واحد سهمیه بایت است: 10 GB = 10000000000 بایت؛ 10 GiB = 10737418240 بایت. سقف کل مصرف است و با تمدید خودکار reset نمی‌شود.")),
    field(ut("قیمت در کوچک‌ترین واحد ارز؛ خالی = تنظیم نشده"),"priceMinor","number",p.priceMinor??"",{min:0,max:Number.MAX_SAFE_INTEGER,step:1,dir:"ltr"}),
    field(ut("کد ISO ارز؛ مانند USD یا IRR (ریال)"),"currency","text",p.currency??"",{maxLength:3,dir:"ltr"}),
    field(ut("ترتیب نمایش؛ عدد کمتر ابتدا"),"displayOrder","number",p.displayOrder??0,{required:true,min:0,max:100000,step:1}),
    text("small",ut("قیمت در کوچک‌ترین واحد ISO ارز است؛ تعیین آن پرداخت یا فعال‌سازی خودکار ایجاد نمی‌کند.")),
    node("label",{className:"check"},[node("input",{type:"checkbox",name:"enabled",checked:p.enabled!==false}),"پلن فعال باشد"]),
    node("label",{className:"check"},[node("input",{type:"checkbox",name:"published",checked:p.published!==false}),"در فهرست عمومی اپ منتشر شود (حداکثر سه پلن فعال)"]),
    node("label",{className:"check"},[node("input",{type:"checkbox",name:"isAssignable",checked:p.isAssignable!==false}),"مدیر بتواند این پلن را دستی تخصیص دهد"])
  ],creating?"ساخت پلن":"ذخیرهٔ تعریف پلن",async data=>{
    const localized=(fa,en)=>Object.fromEntries([["fa",data.get(fa)],["en",data.get(en)]].map(([key,value])=>[key,String(value).trim()]).filter(([,value])=>value));
    const integer=(name,nullable=false)=>{
      const raw=data.get(name);
      if(nullable&&raw==="")return null;
      const value=Number(raw);
      if(!Number.isSafeInteger(value))throw new Error("مقدار عددی باید صحیح و در محدودهٔ مجاز باشد");
      return value;
    };
    const lifetime=data.get("lifetime")==="on";
    const value={...p,id:creating?String(data.get("id")).trim():p.id,title:String(data.get("title")).trim(),description:String(data.get("description")),
      lifetime,durationDays:lifetime?null:integer("days"),quotaBytes:integer("quota",true),
      enabled:data.get("enabled")==="on",published:data.get("published")==="on",isAssignable:data.get("isAssignable")==="on",
      priceMinor:integer("priceMinor",true),currency:String(data.get("currency")).trim().toUpperCase()||null,
      displayOrder:integer("displayOrder"),localizedTitles:localized("titleFa","titleEn"),localizedDescriptions:localized("descriptionFa","descriptionEn")};
    await api(creating?"plans":"plans/"+p.id,creating?"POST":"PUT",value);
    toast(creating?"پلن ساخته شد":"تعریف پلن ذخیره شد");await onSaved();
  });
  editor.elements.lifetime.addEventListener("change",()=>{
    editor.elements.days.disabled=editor.elements.lifetime.checked;
    editor.elements.days.required=!editor.elements.lifetime.checked;
  });
  return editor;
}
async function plans(g) {
  const [items,purchase]=await Promise.all([api("plans"),api("premium-purchase")]);
  const contact=form([
    field(ut("لینک تماس خرید Premium (HTTPS تلگرام)"),"premiumPurchaseUrl","url",purchase.premiumPurchaseUrl??"",{maxLength:2048,dir:"ltr",placeholder:"https://t.me/…"}),
    node("label",{className:"check"},[node("input",{name:"premiumPurchaseEnabled",type:"checkbox",checked:purchase.premiumPurchaseEnabled}),"دکمهٔ درخواست خرید در اپ فعال باشد"]),
    text("small",ut("لینک مستقیم نام کاربری تلگرام را وارد کنید. این گزینه فقط تماس خارجی است؛ پرداخت یا فعال‌سازی خودکار اشتراک ایجاد نمی‌کند. برای غیرفعال‌کردن، تیک را بردارید."))
  ],"ذخیرهٔ مسیر تماس خرید",async data=>{
    await api("premium-purchase","PUT",{premiumPurchaseUrl:String(data.get("premiumPurchaseUrl")).trim()||null,premiumPurchaseEnabled:data.get("premiumPurchaseEnabled")==="on"});
    toast("مسیر تماس خرید ذخیره شد");
  });
  const draft={id:"",title:"",description:"",durationDays:30,lifetime:false,enabled:true,published:false,isAssignable:true,displayOrder:items.length};
  render([card(ut("تماس برای خرید اشتراک"),[contact]),notice("انتشار و تخصیص دستی مستقل‌اند. حداکثر سه پلن فعال در اپ نمایش داده می‌شود؛ تغییر تعریف، اشتراک‌های قبلی را تغییر نمی‌دهد."),
    card(ut("ساخت پلن جدید"),[planEditor(draft,true,()=>plans(g))]),
    ...items.map(p=>card(p.title,[planEditor(p,false,()=>plans(g))]))],g);
}
let fxLanguage = "fa";
try { if (localStorage.getItem("spd-free-language") === "en") fxLanguage="en"; } catch {}
const fxCopy = {
 en: {
  title:"Free Xray sources",language:"Language",refresh:"Refresh",legacy:"Legacy VPN Gate cache",legacyNote:"Historical compatibility data. VPN Gate workers are disabled in production.",status:"Status",servers:"Cached servers",stale:"Stale cache",yes:"Yes",no:"No",settings:"Collection and health limits",save:"Save settings",saved:"Settings saved",create:"Add source for review",name:"Source name",url:"HTTPS subscription URL",record:"Permission / source review record",ttl:"Profile lifetime (minutes)",submit:"Save for review",recordNote:"Review records are preserved. Collection approval does not grant publication permission.",empty:"No sources configured",pending:"Awaiting approval",approved:"Approved",paused:"Source paused",withdrawn:"Withdrawn",configured:"Configured",on:"On",off:"Off",blocked:"Blocked by source approval",disabled:"Disabled",running:"Enabled",collection:"Collection",probing:"Probing",publication:"Publication",lastFetch:"Last fetch attempt",lastSuccess:"Last successful collection",nextFetch:"Next eligible fetch",never:"Never",notScheduled:"Not scheduled",due:"Due now",fetchNow:"Fetch now",fetchScheduled:"Fetch scheduled",fetchNote:"Fetch now respects source approval, collection settings and the polling interval.",accepted:"Accepted (last collection)",rejected:"Rejected (last collection)",queued:"Queued for probing",qualified:"Health-qualified",published:"Published shortlist",approve:"Approve source access",pause:"Pause source access",withdraw:"Withdraw source",withdrawConfirm:"Withdraw this source permanently?",neverFetched:"Not fetched yet",fetching:"Fetching",success:"Collection succeeded",failed:"Fetch failed",emptyFeed:"No valid profiles",interrupted:"Previous attempt interrupted",noPublished:"The public Free catalog has no published, health-qualified servers. Clients cannot connect until eligible profiles are published.",publicationNote:"Publication requires source approval and a current successful health check. Turning it off leaves collection and probing unchanged.",operationFailed:"Action failed. Check your session, permissions and source state.",notDue:"This source is not due yet. Check the next eligible fetch time.",notApproved:"Approve source access before fetching.",collectionDisabled:"Enable collection before fetching.",busy:"A fetch is already queued or the request queue is busy.",sourceMissing:"Source not found.",invalidSource:"The HTTPS source or supplied fields were rejected.",invalidState:"This source transition is not allowed.",invalidPublication:"Approve the source and verify publication authorization first.",invalidSettings:"Check the configured bounds and probe budgets.",maxFeedBytes:"Maximum feed bytes",maxFeedRows:"Maximum feed rows",collectionIntervalMinutes:"Fetch interval (minutes)",probeConcurrency:"Parallel probes",probesPerSweep:"Probe budget per sweep",newProbesPerSweep:"New profiles per sweep",maxLatencyMs:"Maximum median latency (ms)",minDownloadBytesPerSecond:"Minimum download bytes/sec",httpFailed:"Source returned HTTP",FETCH_DNS_FAILED:"Source DNS failed",FETCH_TLS_FAILED:"Source TLS validation failed",FETCH_TIMEOUT:"Source request timed out",FETCH_REJECTED:"Response or feed limit rejected",FETCH_FAILED:"Source request failed",NO_VALID_PROFILES:"No supported valid profiles were collected"
 },
 fa: {
  httpFailed:"پاسخ HTTP منبع",title:"منابع Free Xray",language:"زبان",refresh:"تازه‌سازی",legacy:"حافظهٔ تاریخی VPN Gate",legacyNote:"اطلاعات قدیمی برای سازگاری حفظ شده‌اند. پردازشگرهای VPN Gate در محیط عملیاتی خاموش‌اند.",status:"وضعیت",servers:"سرورهای ذخیره‌شده",stale:"حافظهٔ قدیمی",yes:"بله",no:"خیر",settings:"محدودیت‌های دریافت و سلامت",save:"ذخیرهٔ تنظیمات",saved:"تنظیمات ذخیره شد",create:"ثبت منبع برای بررسی",name:"نام منبع",url:"نشانی HTTPS اشتراک",record:"مدرک مجوز یا گزارش بررسی منبع",ttl:"اعتبار پروفایل به دقیقه",submit:"ثبت برای بررسی",recordNote:"سوابق مجوز حفظ می‌شوند. تأیید دریافت به معنی اجازهٔ انتشار نیست.",empty:"منبعی ثبت نشده است",pending:"در انتظار تأیید",approved:"تأییدشده",paused:"منبع متوقف است",withdrawn:"کنارگذاشته‌شده",configured:"تنظیم",on:"روشن",off:"خاموش",blocked:"منتظر تأیید دسترسی به منبع",disabled:"خاموش",running:"فعال‌شده",collection:"دریافت",probing:"بررسی سلامت",publication:"انتشار",lastFetch:"آخرین تلاش دریافت",lastSuccess:"آخرین دریافت موفق",nextFetch:"زمان مجاز دریافت بعدی",never:"هنوز انجام نشده",notScheduled:"زمان‌بندی نشده",due:"اکنون قابل دریافت",fetchNow:"دریافت اکنون",fetchScheduled:"دریافت در صف قرار گرفت",fetchNote:"دریافت دستی نیز تأیید منبع، فعال‌بودن دریافت و فاصلهٔ زمانی مجاز را رعایت می‌کند.",accepted:"پذیرفته‌شده در آخرین دریافت",rejected:"ردشده در آخرین دریافت",queued:"در صف بررسی سلامت",qualified:"دارای سلامت معتبر",published:"منتشرشده در فهرست کوتاه",approve:"تأیید دسترسی به منبع",pause:"توقف دسترسی به منبع",withdraw:"کنارگذاری منبع",withdrawConfirm:"این منبع برای همیشه کنار گذاشته شود؟",neverFetched:"هنوز دریافت نشده",fetching:"در حال دریافت",success:"دریافت موفق",failed:"دریافت ناموفق",emptyFeed:"پروفایل معتبری پیدا نشد",interrupted:"تلاش قبلی ناتمام مانده است",noPublished:"فهرست عمومی Free هنوز سرور منتشرشده با سلامت معتبر ندارد. تا انتشار پروفایل‌های واجد شرایط، اتصال اپ ممکن نیست.",publicationNote:"انتشار به تأیید منبع و بررسی سلامت معتبر نیاز دارد. خاموش‌کردن انتشار، دریافت یا بررسی سلامت را متوقف نمی‌کند.",operationFailed:"عملیات انجام نشد؛ نشست، دسترسی و وضعیت منبع را بررسی کنید.",notDue:"زمان مجاز دریافت بعدی نرسیده است؛ زمان نمایش‌داده‌شده را بررسی کنید.",notApproved:"ابتدا دسترسی به منبع را تأیید کنید.",collectionDisabled:"ابتدا دریافت این منبع را فعال کنید.",busy:"دریافت در صف است یا صف درخواست‌ها پر شده است.",sourceMissing:"منبع پیدا نشد.",invalidSource:"نشانی HTTPS یا اطلاعات منبع پذیرفته نشد.",invalidState:"این تغییر وضعیت مجاز نیست.",invalidPublication:"ابتدا منبع و مجوز انتشار را تأیید کنید.",invalidSettings:"محدودیت‌ها و بودجهٔ بررسی را کنترل کنید.",maxFeedBytes:"حداکثر حجم اشتراک (بایت)",maxFeedRows:"حداکثر ردیف اشتراک",collectionIntervalMinutes:"فاصلهٔ دریافت (دقیقه)",probeConcurrency:"بررسی هم‌زمان",probesPerSweep:"بودجهٔ بررسی در هر نوبت",newProbesPerSweep:"نامزد جدید در هر نوبت",maxLatencyMs:"حداکثر میانهٔ تأخیر (میلی‌ثانیه)",minDownloadBytesPerSecond:"حداقل سرعت دانلود (بایت در ثانیه)",FETCH_DNS_FAILED:"خطا در DNS منبع",FETCH_TLS_FAILED:"خطا در اعتبارسنجی TLS منبع",FETCH_TIMEOUT:"پایان مهلت دریافت منبع",FETCH_REJECTED:"پاسخ یا محدودیت اشتراک رد شد",FETCH_FAILED:"دریافت منبع ناموفق بود",NO_VALID_PROFILES:"پروفایل پشتیبانی‌شده و معتبری دریافت نشد"
 }
};
Object.assign(fxCopy.en,{clientHealth:"Client connection evidence",clientVerified:"Client Verified",clientPending:"Insufficient client evidence",serverUnqualified:"Not server-qualified",successRate:"Client success rate",clientSuccesses:"Successful sessions (60s+)",clientFailures:"Failed sessions",lastClientSuccess:"Last successful client connection",confidence:"Client confidence",clientLatency:"Client HTTPS verification latency",clientEvidenceNote:"Session reports are untrusted, decay over time and can adjust ranking by at most three points. They cannot publish an endpoint or override server checks.",clientEmpty:"No client health reports yet"});
Object.assign(fxCopy.fa,{clientHealth:"شواهد اتصال کاربران",clientVerified:"تأییدشده توسط کاربر",clientPending:"شواهد کاربر کافی نیست",serverUnqualified:"فاقد تأیید سلامت سرور",successRate:"نرخ موفقیت کاربران",clientSuccesses:"نشست‌های موفق (بیش از ۶۰ ثانیه)",clientFailures:"نشست‌های ناموفق",lastClientSuccess:"آخرین اتصال موفق کاربر",confidence:"اطمینان شواهد کاربر",clientLatency:"تأخیر بررسی HTTPS از گوشی",clientEvidenceNote:"گزارش نشست‌ها غیرقابل اعتماد هستند؛ اثرشان با گذشت زمان کاهش می‌یابد و حداکثر سه امتیاز رتبه را تغییر می‌دهد. انتشار یا تأیید سلامت سرور با این گزارش‌ها ممکن نیست.",clientEmpty:"هنوز گزارشی از سلامت اتصال کاربر نیست"});
function fxClientHealthCards(rows){
 const result=[notice(fxText("clientEvidenceNote"))];
 if(!rows.length)result.push(text("p",fxText("clientEmpty")));
 for(const row of rows)result.push(node("article",{className:"fx-source"},[
  node("div",{className:"fx-source-heading"},[text("h3",`${row.endpointId.slice(0,8)} · r${row.revision}`),text("span",fxText(!row.serverQualified?"serverUnqualified":row.clientVerified?"clientVerified":"clientPending"),"badge "+(row.clientVerified?"APPROVED":"PENDING"))]),
  details([[fxText("successRate"),row.successRate==null?"—":fxNumber(Math.round(row.successRate*100))+"%"],[fxText("clientSuccesses"),fxNumber(row.successfulSessions)],[fxText("clientFailures"),fxNumber(row.failedSessions)],[fxText("clientLocalFailures"),fxNumber(row.localFailures)],[fxText("lastClientSuccess"),fxDate(row.lastSuccessfulAt)],[fxText("confidence"),fxNumber(Math.round(row.confidence*100))+"%"],[fxText("clientLatency"),row.latencyMs==null?"—":fxNumber(row.latencyMs)+" ms"]])
 ]));return result;
}
Object.assign(fxCopy.en,{clientLocalFailures:"Local network failures (excluded from ranking)",clientEvidenceNote:fxCopy.en.clientEvidenceNote+" Counts describe sessions, not unique people. Local network loss is excluded from the success rate and ranking."});
Object.assign(fxCopy.fa,{clientLocalFailures:"قطع شبکهٔ محلی (بدون اثر بر رتبه)",clientEvidenceNote:fxCopy.fa.clientEvidenceNote+" تعدادها مربوط به نشست‌ها هستند، نه افراد یکتا. قطع شبکهٔ محلی در نرخ موفقیت و رتبه محاسبه نمی‌شود."});
const fxText=key=>/^FETCH_HTTP_[1-5][0-9]{2}$/.test(key)?`${fxCopy[fxLanguage].httpFailed} ${key.slice(-3)}`:fxCopy[fxLanguage][key]||key;
const fxNumber=value=>new Intl.NumberFormat(fxLanguage==="fa"?"fa-IR":"en-US").format(value||0);
const fxDate=value=>value==null?fxText("never"):new Date(value).toLocaleString(fxLanguage==="fa"?"fa-IR":"en-US");
const fxState=state=>fxText(({PENDING:"pending",APPROVED:"approved",PAUSED:"paused",WITHDRAWN:"withdrawn"})[state]||"pending");
const fxErrorKeys={FREE_XRAY_FETCH_NOT_DUE:"notDue",FREE_XRAY_FETCH_POOL_PAUSED:"poolNote",FREE_XRAY_FETCH_NOT_APPROVED:"notApproved",FREE_XRAY_FETCH_DISABLED:"collectionDisabled",FREE_XRAY_FETCH_BUSY:"busy",FREE_XRAY_FETCH_MISSING:"sourceMissing",FREE_XRAY_SOURCE_INVALID:"invalidSource",FREE_XRAY_STATE_INVALID:"invalidState",FREE_XRAY_PUBLICATION_INVALID:"invalidPublication",FREE_XRAY_SETTINGS_INVALID:"invalidSettings"};
async function fxApi(...args){try{return await api(...args);}catch(error){throw new Error(fxText(fxErrorKeys[error.code]||"operationFailed"));}}
async function fxReload(g){
 if(currentPage!=="free"||generation!==g)return;
 const [result,health,pool]=await Promise.all([fxApi("free-xray/sources"),fxApi("free-xray/client-health"),fxApi("free-xray/pool")]);
 if(currentPage!=="free"||generation!==g)return;
 const list=$("fx-source-list");if(list)list.replaceChildren(...fxSourceCards(result.sources,g));
 const poolArea=$("fx-pool");if(poolArea)poolArea.replaceChildren(...fxPoolDetails(pool));
 const clients=$("fx-client-health");if(clients)clients.replaceChildren(...fxClientHealthCards(health));
}
function fxSchedule(g){
 clearTimeout(detailTimer);detailTimer=setTimeout(async()=>{
  if(currentPage!=="free"||generation!==g)return;
  try{await fxReload(g);}catch{}finally{if(currentPage==="free"&&generation===g)fxSchedule(g);}
 },10000);
}
async function free(g) {
 const h=await api("free");const xray=await fxApi("free-xray/sources");
 const settings=xray.enabled?await fxApi("free-xray/settings"):null;
 const pool=xray.enabled?await fxApi("free-xray/pool"):null;
 const health=xray.enabled?await fxApi("free-xray/client-health"):[];
 const language=node("select",{value:fxLanguage,ariaLabel:fxText("language"),onchange:async event=>{
  fxLanguage=event.target.value;try{localStorage.setItem("spd-free-language",fxLanguage);}catch{}await free(g);
 }},[node("option",{value:"fa",text:ut("فارسی")}),node("option",{value:"en",text:"English"})]);language.value=fxLanguage;
 const area=node("div",{className:"fx-area stack",dir:fxLanguage==="fa"?"rtl":"ltr"},[
  node("div",{className:"toolbar"},[text("h2",fxText("title")),node("div",{className:"actions"},[language,button(fxText("refresh"),()=>free(g))])]),
  card(fxText("legacy"),[details([[fxText("status"),h.status],[fxText("servers"),fxNumber(h.serverCount)],[fxText("stale"),h.source?.stale?fxText("yes"):fxText("no")]]),text("p",fxText("legacyNote"),"muted")]),
  pool?card(fxText("poolTitle"),[node("div",{id:"fx-pool"},fxPoolDetails(pool))]):null,
  xray.enabled?freeXraySources(xray.sources,g):notice(fxText("empty")),
  xray.enabled?card(fxText("clientHealth"),[node("div",{id:"fx-client-health",className:"fx-source-list"},fxClientHealthCards(health))]):null,
  settings?freeProviderSettings(settings,g):null,
  settings?freeXraySettings(settings,g):null
 ].filter(Boolean));render([area],g);$("page-title").textContent=fxText("title");fxSchedule(g);
}
function freeProviderSettings(settings,g){
 const flags=["vpnGateCollectionEnabled","vpnGateProbingEnabled","xrayCollectionEnabled","xrayProbingEnabled","xrayPublicationEnabled"];
 const provider=selectField(fxText("freeProvider"),"freeProvider",[["VPN_GATE","VPN Gate"],["XRAY","Free Xray"]]);
 provider.querySelector("select").value=settings.freeProvider;
 return card(fxText("providerControls"),[form([provider,...flags.map(key=>node("label",{},[
  node("input",{type:"checkbox",name:key,checked:settings[key]}),fxText(key)])),text("p",fxText("providerNote"),"muted")],fxText("save"),async data=>{
  const values={...settings,freeProvider:data.get("freeProvider")};for(const key of flags)values[key]=data.has(key);
  await fxApi("free-xray/settings","PUT",values);toast(fxText("saved"));await free(g);
 })]);
}
Object.assign(fxCopy.en,{providerControls:"Free provider and workers",freeProvider:"Default Free provider",vpnGateCollectionEnabled:"VPN Gate collection",vpnGateProbingEnabled:"VPN Gate probing",xrayCollectionEnabled:"Free Xray collection",xrayProbingEnabled:"Free Xray probing",xrayPublicationEnabled:"Free Xray publication",providerNote:"Changes apply to future connections and work. Existing tunnels and source permissions are preserved. Paused Xray profiles must pass fresh health checks before publication resumes."});
Object.assign(fxCopy.fa,{providerControls:"ارائه‌دهندهٔ رایگان و پردازش‌ها",freeProvider:"ارائه‌دهندهٔ پیش‌فرض رایگان",vpnGateCollectionEnabled:"جمع‌آوری VPN Gate",vpnGateProbingEnabled:"بررسی VPN Gate",xrayCollectionEnabled:"جمع‌آوری Xray رایگان",xrayProbingEnabled:"بررسی Xray رایگان",xrayPublicationEnabled:"انتشار Xray رایگان",providerNote:"تغییرات برای اتصال‌ها و کارهای بعدی اعمال می‌شود. تونل فعال و مجوز منابع حفظ می‌شود. پس از توقف، انتشار Xray نیازمند تأیید سلامت تازه است."});
function freeXraySettings(settings,g){
 const limits=[["poolCapacity",1,500],["poolRefillThreshold",1,500],["poolRevalidationMinutes",1,60],["poolVerifiedRevalidationMinutes",1,60],["poolQuarantineMinutes",1,15],["maxFeedBytes",65536,8388608],["maxFeedRows",100,30000],["collectionIntervalMinutes",10,60],["probeConcurrency",1,4],["probesPerSweep",2,16],["newProbesPerSweep",1,4],["maxLatencyMs",100,5000],["minDownloadBytesPerSecond",32768,10485760]];
 return card(fxText("settings"),[form(limits.map(([key,min,max])=>field(fxText(key),key,"number",settings[key],{required:true,min,max,step:1})),fxText("save"),async data=>{
  await fxApi("free-xray/settings","PUT",{...settings,...Object.fromEntries(limits.map(([key])=>[key,Number(data.get(key))]))});toast(fxText("saved"));await free(g);
 })]);
}
Object.assign(fxCopy.en,{poolTitle:"Healthy Server Pool",poolCapacity:"Pool capacity",poolRefillThreshold:"Refill below healthy count",poolRevalidationMinutes:"Health recheck interval (minutes)",poolVerifiedRevalidationMinutes:"Client-verified recheck interval (minutes)",poolQuarantineMinutes:"Failure confirmation interval (minutes)",poolHealthy:"Healthy endpoints",poolRetained:"Retained slots",poolQuarantined:"Quarantined, awaiting confirmation",poolConfirmed:"Confirmed failures",poolVerified:"Client Verified endpoints",poolDue:"Due rechecks",poolDiscovering:"Discovery / new candidate probes",poolNote:"At capacity, new discovery pauses. Retained profiles still receive health checks and source-validity refreshes. Two separate failed server-probe rounds release a slot; client failures never remove a server."});
Object.assign(fxCopy.fa,{poolTitle:"مخزن سرورهای سالم",poolCapacity:"ظرفیت مخزن",poolRefillThreshold:"آستانهٔ شروع تکمیل مخزن",poolRevalidationMinutes:"فاصلهٔ بررسی سلامت (دقیقه)",poolVerifiedRevalidationMinutes:"فاصلهٔ بررسی سرور تأییدشدهٔ کاربر (دقیقه)",poolQuarantineMinutes:"فاصلهٔ تأیید خرابی (دقیقه)",poolHealthy:"سرورهای سالم",poolRetained:"جایگاه‌های نگهداری‌شده",poolQuarantined:"قرنطینه، منتظر تأیید خرابی",poolConfirmed:"خرابی‌های تأییدشده",poolVerified:"سرورهای تأییدشدهٔ کاربر",poolDue:"بررسی‌های سررسیده",poolDiscovering:"کشف و بررسی نامزدهای جدید",poolNote:"پس از تکمیل ظرفیت، کشف جدید متوقف می‌شود. سلامت و اعتبار منبع پروفایل‌های نگهداری‌شده همچنان بررسی می‌شود. جایگاه پس از دو نوبت مستقل بررسی ناموفق آزاد می‌شود؛ خطای کاربر باعث حذف سرور نمی‌شود."});
function fxPoolDetails(pool){return [notice(fxText("poolNote")),details([[fxText("poolCapacity"),fxNumber(pool.capacity)],[fxText("poolRefillThreshold"),fxNumber(pool.refillThreshold)],[fxText("poolDiscovering"),fxText(pool.discovering?"on":"off")],...[["healthy","poolHealthy"],["retained","poolRetained"],["quarantined","poolQuarantined"],["confirmedFailures","poolConfirmed"],["clientVerified","poolVerified"],["queuedRechecks","poolDue"]].map(([key,label])=>[fxText(label),fxNumber(pool[key])])])];}
function fxToggle(source,key,label,g){
 const permitted=source.state==="APPROVED";
 const checked=!!source[key];
 const input=node("input",{type:"checkbox",role:"switch",checked,ariaLabel:fxText(label),disabled:key==="publicationEnabled"&&!permitted&&!checked});
 input.addEventListener("change",async()=>{
  input.disabled=true;try{
   if(key==="publicationEnabled")await fxApi(`free-xray/sources/${encodeURIComponent(source.id)}/publication`,"POST",{enabled:input.checked});
   else await fxApi(`free-xray/sources/${encodeURIComponent(source.id)}/processing`,"POST",{collectionEnabled:key==="collectionEnabled"?input.checked:source.collectionEnabled,probingEnabled:key==="probingEnabled"?input.checked:source.probingEnabled});
   await fxReload(g);
  }catch(error){input.checked=checked;toast(error.message,true);}finally{input.disabled=false;}
 });
 return node("label",{className:"fx-toggle"},[node("span",{},[text("b",fxText(label)),text("small",!permitted?fxText("blocked"):checked?fxText("running"):fxText("disabled"))]),input]);
}
function fxSourceCards(sources,g){
 const result=[];
 if(!sources.some(s=>(s.publishedCount||0)>0))result.push(notice(fxText("noPublished")));
 if(!sources.length)result.push(text("p",fxText("empty"),"empty"));
 for(const source of sources){
  const stateLabel=fxState(source.state);
  const fetchLabel=fxText(({NEVER:"neverFetched",FETCHING:"fetching",SUCCESS:"success",FAILED:"failed",EMPTY:"emptyFeed",INTERRUPTED:"interrupted"})[source.fetchStatus]||"neverFetched");
  const metricFields=[["accepted","acceptedCount"],["rejected","rejectedCount"],["queued","queuedCount"],["qualified","qualifiedCount"],["published","publishedCount"]];
  const actions=[];
  const fetch=button(fxText("fetchNow"),async()=>{await fxApi(`free-xray/sources/${encodeURIComponent(source.id)}/fetch`,"POST",{});toast(fxText("fetchScheduled"));await fxReload(g);},"primary");
  fetch.disabled=source.state!=="APPROVED"||!source.collectionEnabled||source.fetchStatus==="FETCHING"||source.nextFetchAt==null||source.nextFetchAt>Date.now();actions.push(fetch);
  const change=(state,label)=>button(fxText(label),async()=>{if(state==="WITHDRAWN"&&!window.confirm(fxText("withdrawConfirm")))return;await fxApi(`free-xray/sources/${encodeURIComponent(source.id)}/state`,"POST",{state});await fxReload(g);});
  actions.push(source.state==="APPROVED"?change("PAUSED","pause"):change("APPROVED","approve"),change("WITHDRAWN","withdraw"));
  result.push(node("article",{className:"fx-source","data-source-id":source.id},[
   node("div",{className:"fx-source-heading"},[node("div",{},[text("h3",source.name),text("p",source.host,"fx-host")]),text("span",stateLabel,"badge "+source.state)]),
   node("div",{className:"fx-source-metrics"},metricFields.map(([label,key])=>node("div",{},[text("strong",fxNumber(source[key])),text("span",fxText(label))]))),
   node("div",{className:"fx-source-times"},[details([[fxText("lastFetch"),fxDate(source.lastFetchAt)],[fxText("lastSuccess"),fxDate(source.lastSuccessAt)],[fxText("nextFetch"),source.nextFetchAt==null?fxText("notScheduled"):source.nextFetchAt<=Date.now()?fxText("due"):fxDate(source.nextFetchAt)],[fxText("status"),fetchLabel]])]),
   source.fetchErrorCode?text("p",fxText(source.fetchErrorCode),"error"):null,
   node("div",{className:"fx-toggles"},[fxToggle(source,"collectionEnabled","collection",g),fxToggle(source,"probingEnabled","probing",g),fxToggle(source,"publicationEnabled","publication",g)]),
   node("details",{className:"fx-permission"},[text("summary",fxText("record")),text("p",source.permissionEvidence)]),
   node("div",{className:"actions fx-source-actions"},actions),text("p",fxText("fetchNote"),"fine")
  ]));
 }
 return result;
}
function freeXraySources(sources,g){
 const create=form([field(fxText("name"),"name","text","",{required:true,maxLength:100}),field(fxText("url"),"url","url","",{required:true,maxLength:2048,autocomplete:"off",dir:"ltr"}),node("label",{},[fxText("record"),node("textarea",{name:"permissionEvidence",required:true,maxLength:2000})]),field(fxText("ttl"),"ttl","number",60,{required:true,min:20,max:1440})],fxText("submit"),async(data,f)=>{
  await fxApi("free-xray/sources","POST",{name:data.get("name"),url:data.get("url"),permissionEvidence:data.get("permissionEvidence"),ttlMinutes:Number(data.get("ttl")),publicationEnabled:false});f.reset();await fxReload(g);
 });
 return card(fxText("title"),[notice(fxText("publicationNote")),node("div",{id:"fx-source-list",className:"fx-source-list"},fxSourceCards(sources,g)),node("details",{className:"fx-create"},[text("summary",fxText("create")),text("p",fxText("recordNote"),"muted"),create])]);
}

async function audit(g,offset=0) {
  const page=await api(`audit?offset=${offset}&limit=25`);render([card(ut("تاریخچهٔ عملیات مدیریتی"),[table(["عامل",ut("عملیات"),"شناسهٔ حساب","زمان"],page.items.map(e=>[e.actor,e.action,text("span",e.accountId||"—","ltr"),date(e.atEpochMillis)])),pagination(page.total,offset,25,next=>audit(g,next))])],g);
}
function releasePolicyFields(release={}) {
 return [field(ut("حداقل کد پشتیبانی‌شده / Minimum supported code"),"minimum","number",release.minimumSupportedVersionCode??1,{min:1,required:true}),
  field(ut("فاصله یادآوری (ساعت) / Reminder hours"),"reminder","number",(release.reminderIntervalSeconds??86400)/3600,{min:1/60,max:720,step:"any",required:true}),
  node("label",{},["یادداشت انتشار / Release notes",node("textarea",{name:"notes",value:release.changelog??"",maxLength:4000,dir:"auto",rows:3})]),
  ...[["fa",ut("فارسی"),"rtl"],["en","English","ltr"]].map(([lang,label,dir])=>node("label",{},[`Release notes / ${label}`,node("textarea",{name:`notes_${lang}`,value:release.localizedChangelogs?.[lang]??"",maxLength:4000,dir,rows:3})])),
  field(ut("کانال یا پست تلگرام / Telegram (Direct only)"),"telegram","url",release.telegramUrl??"",{dir:"ltr"}),
  node("label",{className:"check"},[node("input",{name:"notificationsEnabled",type:"checkbox",checked:release.notificationsEnabled??true}),"اعلان به‌روزرسانی فعال / Update notifications enabled"]),
  text("small",ut("الزام به نصب فقط پس از تأیید دسترس‌پذیری در دستگاه / Mandatory updates require device availability verification."))];
}
function releasePolicy(data) {
 return {minimumSupportedVersionCode:Number(data.get("minimum")),reminderIntervalSeconds:Math.round(Number(data.get("reminder"))*3600),
  changelog:String(data.get("notes")??"").trim(),telegramUrl:String(data.get("telegram")??"").trim(),notificationsEnabled:data.get("notificationsEnabled")==="on",
  localizedChangelogs:Object.fromEntries(["en","fa"].map(lang=>[lang,String(data.get(`notes_${lang}`)??"").trim()]).filter(([,value])=>value))};
}
function androidApkCard(state,g) {
  const path="/download/android/latest";
  const published=state.published;
  const draft=state.draft;
  const metadata=apk=>details([
    ["نسخه",apk.versionName],["کد نسخه",fa.format(apk.versionCode)],["اندازه (بایت)",fa.format(apk.size)],
    ["SHA-256",apk.sha256],...(apk.publishedAtEpochMillis==null?[]:[["انتشار",date(apk.publishedAtEpochMillis)]])
  ]);
  const options=(apk,publishing)=>form([
    ...releasePolicyFields(apk),
    node("label",{className:"check"},[node("input",{name:"mandatory",type:"checkbox",checked:apk.mandatory}),"به‌روزرسانی الزامی"]),
    node("label",{className:"check"},[node("input",{name:"enabled",type:"checkbox",checked:publishing||apk.enabled}),"دانلود مستقیم فعال"])
  ],publishing?"انتشار APK":"ذخیره تنظیمات APK",async data=>{
    await api("releases/android-apk"+(publishing?"/publish":""),publishing?"POST":"PUT",
      {id:apk.id,mandatory:data.get("mandatory")==="on",enabled:data.get("enabled")==="on",...releasePolicy(data)});
    toast("تنظیمات APK ذخیره شد");await content(g);
  });
  const upload=form([field(ut("فایل APK امضاشده"),"apk","file","",{required:true,accept:".apk,application/vnd.android.package-archive"})],
    "بارگذاری و اعتبارسنجی",async data=>{
      const file=data.get("apk");
      if(file.size===0||file.size>128*1024*1024)throw new Error("حجم فایل باید بین ۱ بایت و ۱۲۸ مگابایت باشد");
      await api("releases/android-apk","POST",file);toast("پیش‌نویس APK اعتبارسنجی شد");await content(g);
    });
  upload.querySelector('[type="submit"]').disabled=!state.verifierConfigured;
  const draftOptions=draft?options(draft,true):null;
  if(draftOptions)draftOptions.querySelector('[type="submit"]').disabled=!state.verifierConfigured;
  return card(ut("دانلود مستقیم اندروید"),[
    ...(state.verifierConfigured?[]:[notice("اثر انگشت رسمی امضای APK در سرور تنظیم نشده است.")]),
    text("h3",published?"نسخه منتشرشده · "+(published.enabled?"دانلود فعال":"دانلود غیرفعال"):"هنوز APK منتشر نشده است"),
    ...(published?[metadata(published),options(published,false)]:[]),
    button(ut("کپی لینک ثابت دانلود"),async()=>{await navigator.clipboard.writeText("https://api.spdapp.shop"+path);toast("پیوند کپی شد");}),
    upload,...(draft?[text("h3",ut("پیش‌نویس آماده انتشار")),metadata(draft),draftOptions]:[])
  ]);
}
// Translations are content, not audience filters. Legacy fields remain the fallback.
function announcementTranslationFields(titleLimit=80) {
  return [text("small",ut("ترجمه‌های اختیاری / Optional translations — زبان محتوا مخاطب را محدود نمی‌کند / Content language does not restrict the audience. عنوان و متن پیش‌فرض یا حداقل یک ترجمه لازم است / Provide a default or translated title and message.")),
    ...[ ["fa",ut("فارسی / Persian"),"rtl"], ["en",ut("انگلیسی / English"),"ltr"] ].flatMap(([lang,label,dir])=>[
      field(globalThis.spdUi?.lang==="en"?`Title ${label}`:`عنوان ${label}`,`title_${lang}`,"text","",{maxLength:titleLimit,dir}),
      node("label",{},[globalThis.spdUi?.lang==="en"?`Message ${label}`:`متن ${label}`,node("textarea",{name:`message_${lang}`,maxLength:2000,rows:3,dir})])])];
}
function announcementTranslations(data) {
  const values=prefix=>Object.fromEntries(["en","fa"].map(lang=>[lang,String(data.get(`${prefix}_${lang}`)??"").trim()]).filter(([,value])=>value));
  return {localizedTitles:values("title"),localizedMessages:values("message")};
}
function announcementPreview(value, translations, language="en") {
  return String(translations?.[language]??"").trim() || String(value??"").trim() ||
    ["en","fa"].map(lang=>String(translations?.[lang]??"").trim()).find(Boolean) || "—";
}
async function content(g) {
  const [releases,apk]=await Promise.all([api("releases"),api("releases/android-apk")]);
  const release=form([selectField(ut("کانال"),"platform",[["ANDROID_DIRECT",ut("اندروید مستقیم")],["ANDROID_PLAY",ut("گوگل پلی")],["DESKTOP_MACOS","macOS"],["DESKTOP_WINDOWS","Windows"]]),
    field("Version code","code","number","",{required:true,min:1}),field("Version name","name","text","",{required:true,maxLength:64}),
    field(ut("لینک HTTPS انتشار"),"url","url","",{required:true,dir:"ltr"}),field(ut("SHA-256 فایل"),"sha","text","",{required:true,minLength:64,maxLength:64,dir:"ltr"}),
    ...releasePolicyFields(),
    node("label",{className:"check"},[node("input",{name:"mandatory",type:"checkbox"}),"الزامی / Mandatory"]),
    node("label",{className:"check"},[node("input",{name:"published",type:"checkbox"}),"انتشار اکنون / Publish now (otherwise draft)"])
    ],"ذخیره نسخه / Save release",async (data,editor)=>{
    await api(editor.dataset.releaseId?`releases/${editor.dataset.releaseId}`:"releases",editor.dataset.releaseId?"PUT":"POST",{platform:data.get("platform"),versionCode:Number(data.get("code")),versionName:data.get("name"),downloadUrl:data.get("url"),sha256:data.get("sha"),...releasePolicy(data),mandatory:data.get("mandatory")==="on",published:data.get("published")==="on",enabled:data.get("published")==="on" && (editor.dataset.wasDraft==="true"||editor.dataset.releaseEnabled!=="false")});toast("نسخه ثبت شد");await content(g);
  });
  const history=node("div");
  const announcement=form([field(ut("عنوان پیام"),"title","text","",{maxLength:120,dir:"auto"}),
    node("label",{},["متن پیام",node("textarea",{name:"message",maxLength:2000,rows:4,dir:"auto"})]),
    ...announcementTranslationFields(120),
    selectField(ut("شدت"),"severity",[["INFO",ut("اطلاع")],["SUCCESS",ut("موفقیت")],["WARNING",ut("هشدار")],["CRITICAL",ut("مهم")]]),
    text("small",ut("انتشار پیام جدید، پیام فعال قبلی را غیرفعال می‌کند."))],"انتشار پیام داخل اپ",async (data,editor)=>{
      await api("announcements","POST",{title:data.get("title"),message:data.get("message"),...announcementTranslations(data),severity:data.get("severity"),platforms:[],dismissible:true,enabled:true});
      editor.reset();
      toast("پیام منتشر شد");
      await loadHistory();
    });
  let historyRequest=0;
  async function loadHistory(offset=0) {
    if (g!==generation) return;
    const request=++historyRequest, limit=25;
    try {
      const page=await api(`announcements?offset=${offset}&limit=${limit}`);
      if (g!==generation || request!==historyRequest) return;
      if (offset>0 && offset>=page.total) return loadHistory(Math.max(0,Math.floor((page.total-1)/limit)*limit));
      const rows=page.items.map(({announcement:item,active})=>{
        const preview=Array.from(item.message.replace(/\s+/g," "));
        return [text("code",item.id,"ltr"),text("span",item.title),
          text("span",preview.length>100?preview.slice(0,100).join("")+"…":preview.join("")),
          date(item.createdAtEpochMillis),text("span",active?"فعال":"غیرفعال",active?"badge SYNCED":"badge"),
          node("div",{className:"actions"},[
            button(ut("مشاهده"),()=>showAnnouncement(item)),
            button(ut("حذف"),async ()=>{
              if (!await confirmAction("تأیید حذف پیام",`پیام «${item.title}» حذف شود؟`) || g!==generation) return;
              await api(`announcements/${encodeURIComponent(item.id)}`,"DELETE");
              toast("پیام حذف شد");
              await loadHistory(offset);
            },"danger"),
          ])];
      });
      history.replaceChildren(table(["شناسه",ut("عنوان"),"خلاصهٔ پیام","تاریخ ایجاد","وضعیت","عملیات"],rows),
        pagination(page.total,offset,limit,loadHistory));
    } catch(e) {
      if (g===generation && request===historyRequest) {
        history.replaceChildren(text("p",e.message,"error-box"),button(ut("تلاش دوباره"),()=>loadHistory(offset)));
      }
    }
  }
  render([androidApkCard(apk,g),card(ut("نسخه‌های ثبت‌شده"),[table(["نسخه",ut("کانال"),"کد","وضعیت / Status","عملیات / Actions"],releases.map(r=>[r.versionName,r.platform,fa.format(r.versionCode),
      r.published===false?"پیش‌نویس / Draft":r.enabled&&r.notificationsEnabled!==false?"منتشرشده / Published":"اعلان غیرفعال / Disabled",
      node("div",{className:"actions"},[
        button(r.published===false?"انتشار / Publish":"پیش‌نویس / Unpublish",async()=>{await api(`releases/${r.id}`,"PUT",{...r,published:r.published===false,enabled:r.published===false});await content(g);}),
        button(!r.enabled||r.notificationsEnabled===false?"فعال‌سازی اعلان / Enable":"توقف اعلان / Pause",async()=>{await api(`releases/${r.id}`,"PUT",{...r,enabled:true,notificationsEnabled:!r.enabled||r.notificationsEnabled===false});await content(g);}),
        button(ut("ویرایش / Edit"),()=>{release.elements.platform.value=r.platform;release.elements.code.value=r.versionCode;release.elements.name.value=r.versionName;release.elements.url.value=r.downloadUrl;release.elements.sha.value=r.sha256;
          release.elements.minimum.value=r.minimumSupportedVersionCode;release.elements.reminder.value=(r.reminderIntervalSeconds??86400)/3600;release.elements.notes.value=r.changelog;
          ["en","fa"].forEach(lang=>release.elements[`notes_${lang}`].value=r.localizedChangelogs?.[lang]??"");release.elements.telegram.value=r.telegramUrl??"";
          release.elements.mandatory.checked=r.mandatory;release.elements.published.checked=r.published!==false;release.elements.notificationsEnabled.checked=r.notificationsEnabled!==false;
          release.dataset.releaseId=r.id;release.dataset.releaseEnabled=String(r.enabled);release.dataset.wasDraft=String(r.published===false);release.scrollIntoView({block:"center"});})])]))]),
    node("div",{className:"two-columns"},[card(ut("نسخهٔ جدید"),[release]),card(ut("انتشار پیام داخل اپ"),[announcement])]),
    card(ut("تاریخچهٔ پیام‌های داخل اپ"),[history])],g);
  await loadHistory();
}
function showAnnouncement(item) {
  const dialog=node("dialog",{"aria-label":"متن کامل پیام"},[
    text("h2",item.title,"announcement-body"),text("p",item.message,"announcement-body"),
    ...["en","fa"].filter(lang=>item.localizedTitles?.[lang]||item.localizedMessages?.[lang]).map(lang=>node("section",{dir:lang==="fa"?"rtl":"ltr"},[
      text("small",lang==="fa"?"فارسی":"English"),text("h3",announcementPreview(item.title,item.localizedTitles,lang)),text("p",announcementPreview(item.message,item.localizedMessages,lang),"announcement-body")])),
    button(ut("بستن"),()=>dialog.close()),
  ]);
  dialog.addEventListener("close",()=>dialog.remove(),{once:true});
  document.body.append(dialog);
  dialog.showModal();
}

const fmCopy={en:{title:"Freemium",settings:"Quotas and access",enabled:"Enable Freemium",temporarySeconds:"Temporary seconds",temporaryBytes:"Temporary bytes",rewardedSeconds:"Rewarded seconds",rewardedBytes:"Rewarded bytes",dailySessions:"Daily temporary sessions per installation",dailyRewards:"Daily rewards per installation",dailyGrantedBytes:"Daily granted bytes per installation",dailyGlobalSessions:"Daily global session limit",maxActiveSessions:"Maximum active sessions",eligibleServers:"Eligible logical server IDs (comma-separated)",save:"Save",active:"Active quota sessions",sessions:"Recent sessions",used:"Observed server traffic (bytes)",id:"Session",state:"State",time:"Remaining seconds",bytes:"Remaining bytes",pending:"Quota applied",cleanupAfterMinutes:"Delete expired Freemium users after (minutes)",cleanup:"Run eligible cleanup",cleaned:"Cleaned sessions",note:"Disabled by default. Reuses the existing PasarGuard integration and authorized groups. Freemium VPN users are unique and catalog-owned; existing Premium users are never modified. SPD manages quotas, budgets and cleanup. A separate Rewarded Ad Unit with signed SSV is required."},
fa:{title:"فریمیوم",settings:"سهمیه و دسترسی",enabled:"فعال‌سازی فریمیوم",temporarySeconds:"ثانیهٔ موقت",temporaryBytes:"بایت موقت",rewardedSeconds:"ثانیهٔ پاداش",rewardedBytes:"بایت پاداش",dailySessions:"اتصال موقت روزانه برای هر نصب",dailyRewards:"پاداش روزانه برای هر نصب",dailyGrantedBytes:"حجم اعطایی روزانه برای هر نصب (بایت)",dailyGlobalSessions:"سقف کل اتصال‌های روزانه",maxActiveSessions:"حداکثر اتصال فعال",eligibleServers:"شناسهٔ منطقی سرورهای مجاز (با ویرگول جدا کنید)",save:"ذخیره",active:"نشست‌های دارای سهمیهٔ فعال",sessions:"نشست‌های اخیر",used:"ترافیک مشاهده‌شدهٔ سرور (بایت)",id:"نشست",state:"وضعیت",time:"ثانیهٔ باقی‌مانده",bytes:"بایت باقی‌مانده",pending:"اعمال سهمیه",cleanupAfterMinutes:"حذف کاربران منقضی فریمیوم پس از (دقیقه)",cleanup:"اجرای پاک‌سازی مجاز",cleaned:"نشست‌های پاک‌شده",note:"پیش‌فرض غیرفعال است. از اتصال فعلی PasarGuard و گروه‌های مجاز موجود استفاده می‌شود. کاربران VPN فریمیوم یکتا و متعلق به فهرست مستقل هستند؛ کاربران پرمیوم موجود تغییر نمی‌کنند. سهمیه، بودجه و پاک‌سازی در SPD مدیریت می‌شود. واحد تبلیغ پاداشی جدا با تأیید امضاشدهٔ سرور لازم است."}};
async function freemiumPage(g){
 const lang=fxLanguage,t=fmCopy[lang],settings=await api("freemium/settings"),stats=await api("freemium");
 const language=node("select",{ariaLabel:"Language / زبان",onchange:async e=>{fxLanguage=e.target.value;await freemiumPage(g);}},[node("option",{value:"fa",text:ut("فارسی")}),node("option",{value:"en",text:"English"})]);language.value=lang;
 const limits=[["temporarySeconds",30,180],["temporaryBytes",1000000,50000000],["rewardedSeconds",60,7200],["rewardedBytes",1000000,1000000000],["dailySessions",1,20],["dailyRewards",1,48],["dailyGrantedBytes",1000000,50000000000],["dailyGlobalSessions",1,10000],["maxActiveSessions",1,200],["cleanupAfterMinutes",5,10080]];
 render([node("div",{className:"fx-area stack",dir:lang==="fa"?"rtl":"ltr"},[language,text("h2",t.title),notice(t.note),card(t.settings,[notice(uiText("Use Feature management to hide modes and block new admissions without stopping valid sessions. This engine switch retains emergency-stop behavior.","برای پنهان‌کردن حالت و مسدودکردن پذیرش جدید بدون قطع نشست معتبر، از مدیریت قابلیت‌ها استفاده کنید. کلید موتور، رفتار توقف اضطراری را حفظ می‌کند.")),form([
  node("label",{},[node("input",{type:"checkbox",name:"enabled",checked:settings.enabled}),t.enabled]),
  ...limits.map(([key,min,max])=>field(t[key],key,"number",settings[key],{required:true,min,max,step:1})),
  field(t.eligibleServers,"eligibleServers","text",settings.eligibleServers.join(","))],t.save,async data=>{
   const value={...settings,enabled:data.has("enabled"),eligibleServers:String(data.get("eligibleServers")).split(",").map(x=>x.trim()).filter(Boolean)};
   for(const [key] of limits)value[key]=Number(data.get(key));await api("freemium/settings","PUT",value);await freemiumPage(g);
  })]),card(t.sessions,[details([[t.active,stats.activeSessions],[t.used,stats.totalUsedBytes],[t.cleaned,stats.cleanedSessions]]),button(t.cleanup,async()=>{await api("freemium/cleanup","POST",{});await freemiumPage(g);}),table([t.id,t.state,t.time,t.bytes,t.used,t.pending],stats.sessions.map(s=>[s.id.slice(0,8),s.state,s.remainingSeconds,s.remainingBytes,s.usedBytes,String(s.quotaApplied)]))])])],g);
}

$("login-form").addEventListener("submit",async event=>{
  event.preventDefault();const f=event.currentTarget,b=f.querySelector("button");if(b.disabled)return;generation++;b.disabled=true;$("login-error").textContent="";
  try{const session=await api("login","POST",{username:f.elements.username.value,password:f.elements.password.value});showWorkspace(session);}
  catch(e){$("login-error").textContent=e.message;}finally{f.elements.password.value="";b.disabled=false;}
});
$("logout").onclick=async()=>{try{await api("logout","POST",{});}catch(e){toast(e.message,true);return;}showLogin();};
window.addEventListener("hashchange",()=>{if(csrf)navigate();});
const initialGeneration=generation;
api("session").then(session=>{if(generation===initialGeneration)showWorkspace(session);})
  .catch(()=>{if(generation===initialGeneration)showLogin();});

// Additive operations pages: existing Users/Plans/VPN management keep their original contracts.
const confirmNotification = message => confirmAction("تأیید ارسال",message,"تأیید ارسال اعلان");
function confirmAction(title,message,label=title) {
  return new Promise(resolve=>{
    const dialog=node("dialog",{"aria-label":label},[text("h2",title),text("p",message)]);
    const finish=value=>{dialog.close();dialog.remove();resolve(value);};
    dialog.append(node("div",{className:"actions"},[button(ut("انصراف"),()=>finish(false)),button(ut("تأیید"),()=>finish(true),"primary")]));
    dialog.addEventListener("cancel",event=>{event.preventDefault();finish(false);});document.body.append(dialog);dialog.showModal();
  });
}
async function notifications(g) {
  let drafts,history,devices,announcements;
  try {[drafts,history,devices,announcements]=await Promise.all([api("notifications"),api("push/history"),api("push/test-devices"),api("announcements")]);}
  catch(e){render([notice("مدیریت اعلان‌ها در دسترس نیست؛ حساب‌ها و سایر بخش‌ها مستقل هستند."),text("p",e.message,"error-box")],g);return;}
  const preview=node("div",{className:"notice"});
  const editor=form([field(ut("عنوان"),"title","text","",{maxLength:80,dir:"auto"}),
    node("label",{},["متن پیام",node("textarea",{name:"message",maxLength:2000,rows:4,dir:"auto"})]),
    ...announcementTranslationFields(),
    selectField(ut("نوع"),"kind",[["GENERAL",ut("عمومی")],["UPDATE",ut("بروزرسانی")],["PREMIUM_PROMOTION",ut("پیشنهاد تبلیغاتی با رضایت")]]),
    selectField(ut("مخاطب"),"audience",[["ALL",ut("همه")],["FREE",ut("رایگان")],["PREMIUM","Premium"]]),
    selectField(ut("نسخهٔ اندروید"),"platform",[["ALL",ut("هر دو کانال")],["ANDROID_DIRECT",ut("مستقیم")],["ANDROID_PLAY","Google Play"]]),
    selectField(ut("پیام موجود"),"announcement",[["","پیام جدید"],...announcements.map(a=>[a.id,a.title])]),preview],"ذخیرهٔ پیش‌نویس",async data=>{
      await api("notifications","POST",{title:String(data.get("title")),message:String(data.get("message")),...announcementTranslations(data),kind:data.get("kind"),audience:data.get("audience"),
        platforms:data.get("platform")==="ALL"?["ANDROID_DIRECT","ANDROID_PLAY"]:[data.get("platform")],announcementId:data.get("announcement")||null});toast("پیش‌نویس ذخیره شد؛ اعلانی ارسال نشد");await notifications(g);
    });
  const showPreview=()=>{preview.replaceChildren(...[["en","English"],["fa",ut("فارسی")]].map(([lang,label])=>node("div",{dir:lang==="fa"?"rtl":"ltr"},[text("small",label),text("strong",announcementPreview(editor.elements.title.value,announcementTranslations(new FormData(editor)).localizedTitles,lang)),text("p",announcementPreview(editor.elements.message.value,announcementTranslations(new FormData(editor)).localizedMessages,lang))])));};editor.addEventListener("input",showPreview);
  editor.elements.announcement.addEventListener("change",()=>{const a=announcements.find(a=>a.id===editor.elements.announcement.value);if(a){editor.elements.title.value=a.title;editor.elements.message.value=a.message;["en","fa"].forEach(lang=>{editor.elements[`title_${lang}`].value=a.localizedTitles?.[lang]??"";editor.elements[`message_${lang}`].value=a.localizedMessages?.[lang]??"";});if(a.marketing)editor.elements.kind.value="PREMIUM_PROMOTION";}showPreview();});
  const alias=selectField(ut("دستگاه آزمون مجاز"),"testAlias",[["","انتخاب دستگاه"],...devices.map(d=>[d.handle,d.label])]);
  const selectedAlias=alias.querySelector("select");
  const pairing=button(ut("کد اتصال دستگاه آزمون"),async()=>{try{const p=await api("push/pair-test-device","POST",{});const output=node("div",{className:"notice"},[text("p",ut("کد یک‌بارمصرف؛ فقط در دستگاه آزمون وارد کنید. در گزارش یا لاگ قرار ندهید.")),text("code",p.code),text("small",date(p.expiresAt))]);pairing.after(output);setTimeout(()=>output.remove(),Math.min(600000,Math.max(0,p.expiresAt-Date.now())));}catch(e){toast(e.message,true);}});
  const send=async(d,test)=>{try{
    if(test&&!selectedAlias.value){toast("ابتدا دستگاه آزمون مجاز را انتخاب کنید",true);return;}
    if(!test&&!await confirmNotification(`ارسال به مخاطبان پیش‌نویس «${d.draft.title}» تأیید شود؟`))return;
    await api(`notifications/${d.id}/send`,"POST",{operationKey:crypto.randomUUID(),confirmBulk:!test,testDevice:test?selectedAlias.value:null});toast("درخواست ثبت شد؛ پذیرش سرویس به معنی تحویل دستگاه نیست");await notifications(g);
  }catch(e){toast(e.message,true);}};
  const draftRows=drafts.map(d=>[text("b",d.draft.title),text("span",d.draft.kind),text("span",d.draft.audience),text("span",date(d.updatedAt)),
    node("div",{className:"actions"},[button(ut("ارسال آزمایشی"),()=>send(d,true)),button(ut("ارسال به مخاطبان…"),()=>send(d,false))])]);
  const jobRows=history.map(j=>[text("span",date(j.createdAt)),badge(j.status),text("span",`${j.targets} / ${j.providerAccepted} / ${j.failed} / ${j.skipped}`),
    text("span",j.attempts),text("span",j.nextAttemptAt?date(j.nextAttemptAt):"—"),text("span",j.lastError||"—"),
    j.status==="FAILED"?button(ut("تلاش مجدد…"),async()=>{if(await confirmNotification("یک چرخهٔ محدود تلاش مجدد برای ارسال‌های ناموفق ثبت شود؟")){try{await api(`push/jobs/${j.id}/retry`,"POST",{operationKey:crypto.randomUUID(),confirmBulk:true});await notifications(g);}catch(e){toast(e.message,true);}}}):text("span","—")]);
  render([notice("ذخیرهٔ پیش‌نویس ارسال نیست. تحویل واقعی فقط با مشاهدهٔ دستگاه تأیید می‌شود. اعلان تبلیغاتی نیازمند رضایت است."),
    card(ut("پیش‌نویس و پیش‌نمایش"),[editor]),card(ut("دستگاه آزمون"),[alias,pairing]),card(ut("اعلان‌ها"),[table(["عنوان",ut("نوع"),"مخاطب","بروزرسانی","عملیات"],draftRows)]),
    card(ut("تاریخچهٔ ارسال"),[table(["زمان",ut("وضعیت"),"هدف / پذیرفته / ناموفق / ردشده","تلاش‌ها","تلاش بعدی","کد خطا","عملیات"],jobRows)]),button(ut("بروزرسانی"),()=>notifications(g))],g);
}
async function operations(g,days=7) {
  let d;try{d=await api(`operations?days=${days}`);}catch(e){render([notice("آمار عملیاتی در دسترس نیست؛ مقدار ناموجود صفر نیست."),text("p",e.message,"error-box")],g);return;}
  const value=n=>n==null?"ناموجود":fa.format(n);const a=d.analytics;
  const filters=node("div",{className:"actions"},[1,7,30].map(n=>button(`${fa.format(n)} روز`,()=>operations(g,n),n===days?"primary":"")));
  render([filters,text("p",`آخرین محاسبه: ${date(d.generatedAt)} · حالت ارسال: ${d.deliveryMode}`),
    card(ut("داده‌های ثبت‌شده در سرویس"),[details([["نصب‌های ثبت‌شده (نه کاربران فعال)",value(d.registeredInstallations)],
      ["ثبت اعلان فعال (نه تحویل قطعی)",value(d.activeNotificationRegistrations)],["برآورد session با TTL",value(d.estimatedConnectedSessions)],
      ["اشتراک فعال تأییدشده",value(d.activeSubscriptions)],["اشتراک منقضی",value(d.expiredSubscriptions)],
      ["پذیرفته‌شده توسط سرویس ارسال",value(d.providerAccepted)],["ارسال ناموفق",value(d.sendFailures)]])]),
    notice("اشتراک فعال از وضعیت تأییدشدهٔ حساب محاسبه می‌شود. heartbeat خوداظهاری است. ثبت نصب، کاربر فعال و اتصال هم‌زمان یکسان نیستند."),
    card(ut("فعالیت GA4"),[text("p",`${a.status} · آخرین دریافت: ${a.updatedAt?date(a.updatedAt):"ناموجود"}`),details([
      ["فعال روزانه / هفتگی / ماهانه",`${value(a.dailyActiveUsers)} / ${value(a.weeklyActiveUsers)} / ${value(a.monthlyActiveUsers)}`],
      ["اتصال موفق / ناموفق",`${value(a.connectionSuccesses)} / ${value(a.connectionFailures)}`],["فعالیت Free / Premium",`${value(a.freeEvents)} / ${value(a.premiumEvents)}`]]),
      table(["روز",ut("فعال")],a.daily.map(p=>[text("span",p.date),text("span",value(p.count))]))]),
    card(ut("نسخه‌های گزارش‌شده"),[table(["نسخه",ut("نصب")],Object.entries(d.versions).map(([v,n])=>[text("span",v),text("span",value(n))]))]),
    card(ut("خطاهای اخیر"),[table(["کد",ut("زمان")],d.recentErrors.map(e=>[text("span",e.code),text("span",date(e.at))]))])],g);
}
