"use strict";
async function vpnFeaturesPage(g){
 const current=await api("vpn-features");if(g!==generation)return;
 const enabled=value=>uiText(value?"Enabled":"Disabled",value?"فعال":"غیرفعال");
 render([card(uiText("VPN feature availability","دسترسی قابلیت‌های VPN"),[
  notice(uiText("Premium always remains available. Disabling hides a mode in updated apps and blocks new admissions. Valid sessions and already-issued rewards continue. This does not provision servers or override Freemium emergency controls.","Premium همیشه در دسترس می‌ماند. غیرفعال‌سازی، حالت را در نسخه‌های جدید پنهان و پذیرش جدید را مسدود می‌کند؛ نشست‌های معتبر و پاداش‌های قبلاً درخواست‌شده ادامه دارند. این تنظیم سرور ایجاد نمی‌کند و توقف اضطراری فریمیوم را تغییر نمی‌دهد.")),
  details([[uiText("Free VPN","VPN رایگان"),enabled(current.freeEnabled)],[uiText("Freemium VPN","VPN فریمیوم"),enabled(current.freemiumEnabled)],["Premium",enabled(true)],[uiText("Revision","نسخه تنظیمات"),String(current.revision)]]),
  form([
   node("label",{className:"check"},[node("input",{type:"checkbox",name:"freeEnabled",checked:current.freeEnabled}),uiText("Free VPN enabled","VPN رایگان فعال باشد")]),
   node("label",{className:"check"},[node("input",{type:"checkbox",name:"freemiumEnabled",checked:current.freemiumEnabled}),uiText("Freemium VPN enabled","VPN فریمیوم فعال باشد")])
  ],uiText("Save availability","ذخیره دسترسی"),async data=>{
   const freeEnabled=data.has("freeEnabled"),freemiumEnabled=data.has("freemiumEnabled");
   if((current.freeEnabled&&!freeEnabled)||(current.freemiumEnabled&&!freemiumEnabled)) {
    if(!await confirmAction(uiText("Disable VPN feature?","غیرفعال‌سازی قابلیت VPN؟"),uiText("New connections and offers will be blocked. Existing valid sessions and earned rewards remain valid.","اتصال و پیشنهاد جدید مسدود می‌شود. نشست‌های معتبر و پاداش‌های کسب‌شده معتبر می‌مانند."),uiText("Confirm feature disable","تأیید غیرفعال‌سازی قابلیت"))){await vpnFeaturesPage(g);return;}
   }
   await api("vpn-features","PUT",{freeEnabled,freemiumEnabled,expectedRevision:current.revision});toast(uiText("Availability saved","دسترسی ذخیره شد"));await vpnFeaturesPage(g);
  })])],g);
}
