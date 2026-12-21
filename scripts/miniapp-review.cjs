const {chromium} = require('playwright');
const assert = require('node:assert/strict');

(async () => {
const browser = await chromium.launch({channel: process.env.BROWSER_CHANNEL || 'msedge'});
try {
const page = await browser.newPage({deviceScaleFactor:2,viewport:{width:390,height:844},serviceWorkers:'block',reducedMotion:'reduce'});
page.setDefaultTimeout(3500);
const errors = [];
page.on('pageerror', e => {console.error(e.message); errors.push(e.message)});
const settings = {telegram:true,panic:false,autoBan:false,advancedConfigured:false,raid:false,probation:false,edits:false,links:false,blacklist:false,reports:false,captchaTimeoutConfigured:false,observation:true,captcha:true,captchaSeconds:60,captchaTimeout:'Выключено',spam:true,cleanupLimit:1,cleanupSchedule:'-',cleanupMode:'Расписание выключено',nextCleanup:'—',timezone:'UTC'};
const snap = {title:'Тестовая группа',members:'UNKNOWN',updated:'—',statistics:{},settings,cleanup:{report:'Нет данных'},journal:[],joins:[]};
let mode=200, preview=200, confirm=200, writes=0, sdk=true, native=true;
function stub() {
  const handlers = {};
  const button = () => ({onClick(fn){this.click=fn},show(){this.visible=true},hide(){this.visible=false},setParams(p){Object.assign(this,p);this.visible=p.is_visible}});
  window.Telegram={WebApp:{initData:'fixture',colorScheme:'dark',ready(){},expand(){},onEvent(k,f){handlers[k]=f},
    isVersionAtLeast(){return true},MainButton:button(),BackButton:button(),HapticFeedback:{notificationOccurred(){}},
    requestFullscreen(){this.isFullscreen=true;handlers.fullscreenChanged()},
    exitFullscreen(){this.isFullscreen=false;handlers.fullscreenChanged()},
    theme(v){this.colorScheme=v; handlers.themeChanged()}
  }};
}
await page.route('**/*',r=>{
  const req=r.request(),u=new URL(req.url()),path=u.pathname;
  if(u.hostname==='telegram.org')return r.fulfill({contentType:'application/javascript',body:sdk?'('+stub.toString()+')()'+(native?'':';Telegram.WebApp.isVersionAtLeast=()=>false'):''});
  if(['/miniapp/index.html','/miniapp/panel.css','/miniapp/panel.js'].includes(path))
    return r.fulfill({path:'src/main/resources/static'+path});
  if(!path.startsWith('/miniapp/api/'))return r.abort();
  assert.equal(req.method(),'POST');
  assert.equal(req.headers()['x-telegram-init-data'],'fixture');
  if(path.endsWith('/preview'))return r.fulfill({status:preview,json:{token:'fixture',title:'Время на ответ',note:'Новое время на ответ — 90 с.'}});
  if(path.endsWith('/confirm')){
    assert.deepEqual(req.postDataJSON(),{token:'fixture'});
    writes++;
    return r.fulfill({status:confirm,json:{message:confirm===200?'Настройка сохранена.':'Ошибка'}});
  }
  assert(path.endsWith('/snapshot'));
  if(!mode)return r.abort();
  return r.fulfill({status:mode,json:snap});
});
const url='http://localhost/miniapp/index.html';
const wait=()=>page.waitForFunction(()=>!document.querySelector('#refresh').disabled);
const tab=t=>page.click('[data-tab='+t+']');
const reload=async()=>{await page.click('#refresh');await wait()};
const shot=name=>page.screenshot({path:'design-review/after/'+name+'.png'});
const edit=async()=>{
  await page.click('#settings [data-key=CAPTCHA_SECONDS]');
  await page.fill('input','90');
  await page.evaluate(()=>Telegram.WebApp.MainButton.click());
  await page.waitForSelector('#change:not(:empty)');
};
await page.goto(url);await wait();
console.log('ready ms',await page.evaluate(()=>performance.now()));
console.log('load ms',await page.evaluate(()=>performance.getEntriesByType('navigation')[0].loadEventEnd));
for (const theme of ['dark','light']) {
  await page.evaluate(v=>Telegram.WebApp.theme(v),theme);
  settings.observation=false;
  await reload();
  await tab('overview');await shot(theme+'-active');
  settings.observation=true;
  await reload();await shot(theme+'-overview');
  settings.panic=true;
  await reload();await shot(theme+'-panic');
  assert.equal(await page.textContent('#mode'),'Panic включён');
  settings.panic=false;
  await reload();
  await tab('joins');await shot(theme+'-joins');
  await tab('journal');await shot(theme+'-journal');
  await tab('settings');assert(!/undefined|null/.test(await page.innerText('#settings')));await shot(theme+'-settings');
  assert.equal(await page.locator('#settings .setting').count(),15);
  await edit();await shot(theme+'-confirm');await page.click('#cancel-setting');
  snap.joins=[{time:'—',user:'•••',seconds:null,delivery:'Нет записи о доставке',answer:'Нет данных',outcome:'Без исключения',reason:'Точная причина не записана.'}];
  snap.journal=['captcha','spam','cleanup','settings'].map((category,i)=>({category,label:['Отправка CAPTCHA','Обнаружен спам','Проверка удалённых аккаунтов','Обновлены настройки защиты'][i],status:'',time:'—'}));
  await reload();await tab('joins');await shot(theme+'-join-detail');
  await tab('journal');await shot(theme+'-filter-all');
  for(const f of ['captcha','spam','cleanup','settings','all']){
    await page.click('[data-filter='+f+']');
    assert.equal(await page.locator('#events li').count(),f==='all'?4:1);
  }
  await page.click('[data-filter=settings]');
  await tab('overview');
  await page.click('[data-go=journal]');
  assert.equal(await page.getAttribute('[data-filter=all]', 'aria-pressed'),'true');
  assert.equal(await page.locator('#events li').count(),4);
  assert((await page.textContent('#metrics')).includes('7\u00a0д'));
  assert((await page.textContent('#captcha')).includes('60\u00a0с'));
  await tab('settings');
  await page.click('#settings [data-key=CAPTCHA_SECONDS]');
  await page.fill('input','4');
  assert.equal(await page.getAttribute('input','aria-invalid'),'true');
  const inactive = await page.evaluate(()=>Telegram.WebApp.MainButton.color);
  assert.equal(await page.evaluate(()=>Telegram.WebApp.MainButton.is_active),false);
  await page.fill('input','41');
  assert.equal(await page.evaluate(()=>Telegram.WebApp.MainButton.is_active),true);
  assert.notEqual(await page.evaluate(()=>Telegram.WebApp.MainButton.color),inactive);
  await page.click('#cancel-setting');
  snap.journal=[];snap.joins=[];
}
await tab('overview');
await page.click('#fullscreen');
assert.equal(await page.getAttribute('#fullscreen','aria-label'),'Выйти из полноэкранного режима');
await page.click('#fullscreen');
for (const target of ['statistics','cleanup-panel','schedule','protection']) {
  await page.click('[data-go='+target+']');
  assert(await page.isVisible('#'+target));
  await tab('overview');
}
await tab('settings');
for(const row of await page.locator('#settings .setting').all()){
  await row.click();
  assert(await page.isVisible('dialog'));
  await page.evaluate(()=>Telegram.WebApp.BackButton.click());
  await page.waitForSelector('dialog',{state:'hidden'});
}
for(const status of [200,409,503]){
  confirm=status;
  await edit();
  await page.evaluate(()=>{const b=document.querySelector('#save-setting');b.click();b.click()});
  await page.waitForSelector('dialog',{state:'hidden'});await wait();
}
assert.equal(writes,3);
await page.reload();await wait();
// Validate graph proportions from the event counts of this local run only.
snap.statistics={passed:writes,failed:writes-1};
await reload();
assert.equal(await page.locator('progress').count(),2);
snap.statistics={};
delete settings.raid;
await reload();
assert(await page.isDisabled('#rules [data-key=RAID]'));
settings.raid=false;
snap.title='Очень длинное название группы '.repeat(3);
for (const color of ['light','dark']) for (const width of [320,360,390,430,768,1024]){
  await page.evaluate(v=>Telegram.WebApp.theme(v),color);
  await page.setViewportSize({width,height:800});
  await reload();
  for(const name of ['overview','joins','journal','settings']){
    await tab(name);
    assert(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),width+' '+name);
    assert(await page.evaluate(()=>{
      const view=document.querySelector('.shell'), nav=document.querySelector('.tabs');
      view.scrollTop=view.scrollHeight;
      const ok=view.getBoundingClientRect().bottom<=nav.getBoundingClientRect().top &&
        document.querySelector('footer').getBoundingClientRect().bottom<=nav.getBoundingClientRect().top;
      view.scrollTop=0;
      return ok;
    }), 'overlap '+name+' '+width);
    if(name==='overview' && color==='dark')await shot('width-'+width);
  }
}
await page.setViewportSize({width:390,height:844});
snap.title='Тестовая группа';
await tab('overview');
settings.telegram=false;await reload();assert.equal(await page.getAttribute('#hero','data-state'),'offline');
mode=500;await reload();await shot('stale');
assert(await page.isDisabled('.setting'));
for(mode of [403,404,500]){
  await page.reload();await wait();assert(await page.isHidden('#dashboard'));await shot(mode);
}
mode=200;native=false;
await page.reload();await wait();
await tab('settings');
await page.click('#settings [data-key=CAPTCHA_SECONDS]');
await page.fill('input','241');
assert(await page.isDisabled('#save-setting'));
await page.fill('input','90');
preview=400;
await page.click('#save-setting');await page.waitForSelector('#problem:not(:empty)');
preview=403;
await page.click('#save-setting');await page.waitForSelector('#dashboard',{state:'hidden'});
assert(await page.isHidden('dialog'));
preview=200;
await page.reload();await wait();
await tab('settings');
await page.click('#settings [data-key=CLEANUP_SCHEDULE]');
await page.selectOption('select','0 0 4 * * MON');
await page.click('#save-setting');await page.waitForSelector('#change:not(:empty)');
await page.click('#cancel-setting');
assert.equal(writes,3);
// Stress the maximum-sized snapshot and Telegram insets without sending any requests.
snap.joins=Array.from({length:30},()=>({time:'—',user:'•••',seconds:null,delivery:'Нет записи о доставке',answer:'Нет данных',outcome:'Без исключения',reason:'Точная причина не записана.'}));
snap.journal=Array.from({length:35},()=>({category:'captcha',label:'Отправка CAPTCHA',time:'—'}));
await reload();
assert.equal(await page.locator('#join-events article').count(),30);
assert.equal(await page.locator('#events li').count(),35);
await page.evaluate(()=>{
  document.documentElement.style.setProperty('--tg-safe-area-inset-top','30px');
  document.documentElement.style.setProperty('--tg-content-safe-area-inset-top','45px');
  document.documentElement.style.setProperty('--tg-safe-area-inset-bottom','20px');
});
assert.equal(await page.locator('.top').evaluate(e=>e.getBoundingClientRect().top),75);
assert(await page.locator('.tabs button').first().evaluate(e=>e.getBoundingClientRect().bottom<=innerHeight-20));
console.log('worst switch ms',await page.evaluate(async()=>{
  let max=0;
  for(let i=0;i<20;i++){
    const t=performance.now();
    document.querySelectorAll('[data-tab]')[i%4].click();
    document.body.getBoundingClientRect();
    max=Math.max(max,performance.now()-t);
    await new Promise(requestAnimationFrame);
  }
  return max;
}));
sdk=false;await page.reload();await shot('outside');
assert.deepEqual(errors,[]);
console.log('PASS');
}finally{await browser.close()}
})()
