const {chromium}=require('playwright');
const fs=require('node:fs');
const assert=require('node:assert/strict');
const path=require('node:path');
const http=require('node:http');
const root=path.resolve(__dirname,'../src');
const mime={'.html':'text/html','.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml','.json':'application/json'};
const server=http.createServer((req,res)=>{
 const target=path.resolve(root,'.'+decodeURIComponent(new URL(req.url,'http://localhost').pathname));
 if(target!==root&&!target.startsWith(root+path.sep)){res.writeHead(403).end();return;}
 const file=target===root?path.join(root,'index.html'):target;
 fs.readFile(file,(error,bytes)=>{if(error){res.writeHead(404).end();return;}res.setHeader('Content-Type',mime[path.extname(file)]||'application/octet-stream');res.end(bytes);});
});
(async()=>{
 await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
 const origin=`http://127.0.0.1:${server.address().port}`;
 const executablePath=process.env.CHROMIUM_PATH || (fs.existsSync('/usr/bin/chromium')?'/usr/bin/chromium':undefined);
 const browser=await chromium.launch({executablePath,args:['--no-sandbox','--use-fake-ui-for-media-stream','--use-fake-device-for-media-stream','--autoplay-policy=no-user-gesture-required']});
 try {
 const page=await browser.newPage({viewport:{width:1440,height:1000}});
 const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.addInitScript(()=>{
  localStorage.setItem('valanium.onboarding.language','ru');
  window.sent=[]; window.nativeCalls=[];
  window.__TAURI__={core:{invoke:async(name,args)=>{window.nativeCalls.push({name,args});if(name==='prepare_receiver')return 'candidate';if(name==='submit')window.sent.push(JSON.parse(args.json));return name==='auto_unlock'?'locked':null;}},event:{listen:async()=>()=>{}}};
  navigator.clipboard.writeText=async text=>window.copied=text;
 });
 await page.route('**/main.js',route=>route.fulfill({contentType:'text/javascript',body:fs.readFileSync(path.join(root,'main.js'),'utf8')+'\nwindow.testUI={state,audioCalls,pairing,handlers,editor,bulkSelection,groupKey,showScreen,renderConversations,selectConversation,toggleBulkSelection,clearBulkSelection,openEditor,renderPhoto,buildMessage,encodeContent,preferences,applyPreferences,history};'}));
 await page.goto(origin);
 await page.waitForFunction(()=>window.testUI);
 await page.waitForTimeout(400);
 await page.evaluate(()=>{
  const t=window.testUI;t.state.device='owner';t.state.current='alice';
  t.state.conversations.set('alice',{conversation:'thread-a'});t.state.conversations.set('bob',{conversation:'thread-b'});
  t.showScreen('screen-main');t.renderConversations();
  const list=document.getElementById('messages');list.replaceChildren();
  for(const [id,text,outgoing] of [['a','Первое',true],['b','Второе',false]])list.append(t.buildMessage({outgoing,body:t.encodeContent({type:'text',id,text}),created_at:Date.now()},'alice').node);
  t.toggleBulkSelection('messages','b');t.toggleBulkSelection('messages','a');
 });
 await page.locator('#bulk-toolbar button').first().click();
 assert.equal(await page.evaluate(()=>window.copied),'Первое\nВторое');
 assert.equal(await page.locator('#bulk-toolbar').count(),0);
 await page.evaluate(()=>{testUI.toggleBulkSelection('chats','bob');testUI.toggleBulkSelection('chats','alice');});
 await page.getByRole('button',{name:'Закрепить / открепить',exact:true}).click();
 assert.deepEqual(await page.evaluate(()=>testUI.preferences.pinnedChats.owner),['bob','alice']);
 await page.evaluate(()=>{
  testUI.state.groups.set('group-c',{title:'Group C',kind:'group',members:[]});testUI.renderConversations();
 });
 await page.locator('#conversations li').filter({hasText:'Group C'}).getByRole('button').click({button:'right'});
 await page.locator('#bulk-toolbar button').first().click();
 assert.ok(await page.evaluate(()=>testUI.preferences.pinnedChats.owner.includes(testUI.groupKey('group-c'))));
 await page.evaluate(()=>testUI.toggleBulkSelection('chats',testUI.groupKey('group-c')));
 await page.locator('#bulk-toolbar button').nth(1).click();
 await page.locator('.modal:not(.hidden) [data-yes]').click();
 assert.deepEqual(await page.evaluate(()=>window.sent.filter(x=>x.type==='group_forget')), [{type:'group_forget',group:'group-c'}]);
 await page.evaluate(()=>testUI.toggleBulkSelection('messages','a'));
 await page.getByRole('button',{name:'Удалить у себя',exact:true}).last().click();
 // The custom confirmation is scoped to its captured conversation.
 await page.evaluate(()=>{testUI.state.current='bob'});
 const confirm=page.locator('.modal:not(.hidden)').last();
 await confirm.getByRole('button').last().click();
 assert.deepEqual(await page.evaluate(()=>window.sent.filter(x=>x.type==='delete_message')), [{type:'delete_message',conversation:'thread-a',id:'a',for_both:false}]);
 await page.evaluate(()=>{testUI.state.current='alice'});
 // UI preference must update its pressed state immediately.
 await page.evaluate(()=>document.querySelector('#divider-segment [data-dividers="none"]').click());
 assert.equal(await page.locator('#divider-segment [data-dividers="none"]').getAttribute('class'),'active');
 await page.evaluate(async()=>{
  const c=document.createElement('canvas');c.width=600;c.height=400;const ctx=c.getContext('2d');ctx.fillStyle='#fff';ctx.fillRect(0,0,600,400);
  const blob=await new Promise(resolve=>c.toBlob(resolve));await testUI.openEditor(blob,'message','alice');
 });
 const crop=await page.evaluate(()=>JSON.stringify(testUI.editor.crop));
 const before=await page.evaluate(()=>testUI.renderPhoto(700000,.9).data);
 await page.locator('#editor-zoom').fill('2');
 assert.equal(await page.evaluate(()=>JSON.stringify(testUI.editor.crop)),crop);
 assert.equal(await page.evaluate(()=>testUI.renderPhoto(700000,.9).data),before);
 await page.locator('#editor-draw').click();
 const box=await page.locator('#editor-canvas').boundingBox();
 await page.mouse.move(box.x+box.width*.4,box.y+box.height*.45);await page.mouse.down();await page.mouse.move(box.x+box.width*.6,box.y+box.height*.55,{steps:6});await page.mouse.up();
 assert.equal(await page.evaluate(()=>testUI.editor.strokes.length),1);
 assert.notEqual(await page.evaluate(()=>testUI.renderPhoto(700000,.9).data),before);
 await page.locator('#editor-undo-stroke').click();
 assert.equal(await page.evaluate(()=>testUI.renderPhoto(700000,.9).data),before);
 await page.evaluate(()=>{testUI.state.current='bob'});
 await page.locator('#editor-send').click();
 assert.equal(await page.evaluate(()=>window.sent.filter(x=>x.type==='send').at(-1).recipient_device),'alice');
 // Closing during an active drawing gesture must release window handlers.
 await page.evaluate(async()=>{
  const c=document.createElement('canvas');c.width=300;c.height=200;
  const blob=await new Promise(resolve=>c.toBlob(resolve));await testUI.openEditor(blob,'message','bob');
 });
 await page.locator('#editor-draw').click();
 const again=await page.locator('#editor-canvas').boundingBox();
 await page.mouse.move(again.x+40,again.y+40);await page.mouse.down();
 await page.keyboard.press('Escape');await page.mouse.move(again.x+60,again.y+60);await page.mouse.up();
 // The empty PC reads a real QR from a synthetic video track, then releases the camera.
 await page.evaluate(()=>{testUI.pairing.stop();testUI.state.device='';testUI.showScreen('screen-entry');testUI.pairing.start(false);});
 await page.locator('#pairing-entry').click();
 async function usePhoneCode() {
  assert.equal(await page.evaluate(()=>window.sent.at(-1).type),'pairing_listen');
  await page.evaluate(()=>testUI.pairing.event({type:'pairing',session:'pc',state:'listening',code:'ABCD-1234',qr_svg:'<svg xmlns="http://www.w3.org/2000/svg"/>'}));
  assert.equal(await page.locator('[data-pairing-direction]').innerText(),'Телефон → Компьютер');
  assert.ok(await page.locator('[data-pairing-image]').isVisible());
  await page.locator('[data-pairing-alternate]').click();
 }
 await usePhoneCode();
 const matrix = [
  "11111110100110011000101111111",
  "10000010110100001111101000001",
  "10111010101110011010001011101",
  "10111010001110001100001011101",
  "10111010111010111111001011101",
  "10000010001100011010101000001",
  "11111110101010101010101111111",
  "00000000000011011001000000000",
  "10011111111111001101010010111",
  "00110100101001001011010110100",
  "01110011101011010110110011100",
  "01000100011101000101100101001",
  "00010110101001010001111101000",
  "10111000011011111110011110001",
  "01001011110101010001010111101",
  "11000001110000011001000011111",
  "00101111001010111000100100010",
  "10010001101011110111110010100",
  "11000111101000010101001110101",
  "11010100000010101000001010101",
  "11100011100111111100111110101",
  "00000000110010110000100011110",
  "11111110101010110011101011100",
  "10000010100010100111100011000",
  "10111010101101110001111111011",
  "10111010111011011010100100001",
  "10111010010101010010100110011",
  "10000010011001100000001110101",
  "11111110111000100010111000000"
];
 await page.evaluate(matrix=>{
  const canvas=document.createElement('canvas');
  canvas.width=canvas.height=(matrix.length+8)*12;
  const ctx=canvas.getContext('2d');
  ctx.fillStyle='white';ctx.fillRect(0,0,canvas.width,canvas.height);ctx.fillStyle='black';
  matrix.forEach((row,y)=>[...row].forEach((value,x)=>{if(value==='1')ctx.fillRect((4+x)*12,(4+y)*12,12,12)}));
  window.videoSource=canvas;
  window.cameraOriginal=navigator.mediaDevices.getUserMedia;
  navigator.mediaDevices.getUserMedia=async()=>{
   const stream=window.testCamera=canvas.captureStream(10);
   const timer=setInterval(()=>{
    if (!stream.active) {clearInterval(timer);return}
    ctx.fillStyle='white';ctx.fillRect(0,0,2,2);
   },50);
   return stream;
  };
 },matrix);
 await page.locator('[data-pairing-scan]').click();
 await page.waitForFunction(()=>window.sent.some(x=>x.type==='pairing_connect'&&x.qr==='valanium-pair:v2-offer:camera-test'));
 assert.equal(await page.evaluate(()=>window.testCamera.getVideoTracks()[0].readyState),'ended');
 await page.keyboard.press('Escape');
 await page.locator('#pairing-entry').click();
 await usePhoneCode();
 await page.locator('[data-pairing-scan]').click();
 await page.locator('[data-pairing-close]').click();
 assert.equal(await page.evaluate(()=>window.testCamera.getVideoTracks()[0].readyState),'ended');
 await page.evaluate(()=>{navigator.mediaDevices.getUserMedia=window.cameraOriginal});
 await page.locator('#pairing-entry').click();
 await usePhoneCode();
 const code=page.locator('[data-pairing-code]');
 await code.fill('123');
 await page.locator('[data-pairing-connect]').click();
 assert.equal(await page.locator('#pairing-modal').getAttribute('data-stage'),'join');
 await code.fill('rrxt5351');
 assert.equal(await code.inputValue(),'RRXT-5351');
 await page.locator('[data-pairing-connect]').click();
 assert.deepEqual(await page.evaluate(()=>window.sent.filter(x=>x.type==='pairing_connect').at(-1)),{type:'pairing_connect',qr:'RRXT-5351'});
 await page.evaluate(()=>testUI.pairing.event({type:'pairing',session:'session-rx',state:'connecting'}));
 await page.evaluate(()=>testUI.pairing.event({type:'pairing',session:'session-rx',state:'verify',code:'123456'}));
 assert.equal(await page.locator('#pairing-modal [data-pairing-confirm]').isVisible(),true);
 assert.equal(await page.evaluate(()=>window.sent.filter(x=>x.type==='pairing_confirm').length),0);
 await page.locator('#pairing-modal [data-pairing-confirm]').click();
 assert.deepEqual(await page.evaluate(()=>window.sent.filter(x=>x.type==='pairing_confirm').at(-1)),{type:'pairing_confirm',session:'session-rx'});
 await page.locator('#pairing-modal button').filter({hasText:'Закрыть'}).click();
 // A discovery hint never authenticates the peer or transmits account keys.
 await page.evaluate(()=>{
  testUI.state.device='owner';testUI.showScreen('screen-main');testUI.pairing.start(true);
  testUI.pairing.event({type:'pairing_found',session:'nearby',address:'192.168.1.3'});
  testUI.pairing.event({type:'pairing_found',session:'nearby',address:'192.168.1.3'});
 });
 assert.equal(await page.locator('#pairing-offer').count(),1);
 await page.locator('#pairing-offer button').first().click();
 await page.locator('[data-pairing-export]').click();
 assert.ok(await page.evaluate(()=>window.sent.some(x=>x.type==='pairing_offer')));
 await page.evaluate(()=>testUI.pairing.event({type:'pairing',session:'session-tx',state:'listening',code:'RRXT-5351',qr_svg:'<svg xmlns="http://www.w3.org/2000/svg"/>'}));
 assert.equal(await page.locator('[data-pairing-short]').innerText(),'RRXT-5351');
 assert.ok(await page.locator('#pairing-modal img').isVisible());
 assert.equal(await page.locator('[data-pairing-direction]').innerText(),'Компьютер → Телефон');
 await page.evaluate(()=>{
  testUI.pairing.event({type:'pairing',session:'session-tx',state:'verify',code:'123456'});
 });
 await page.locator('#pairing-modal [data-pairing-confirm]').click();
 assert.deepEqual(await page.evaluate(()=>window.nativeCalls.filter(x=>x.name==='pairing_confirm').at(-1).args),{session:'session-tx',password:null});
 await page.locator('#pairing-modal button').filter({hasText:'Закрыть'}).click();
 assert.equal(await page.locator('#pairing-modal').count(),0);
 assert.ok(await page.evaluate(()=>window.sent.some(x=>x.type==='pairing_cancel')));
 // Manual settings entry remains usable when automatic discovery is disabled.
 await page.evaluate(()=>{
  const toggle=document.querySelector('[data-pairing-discovery]');toggle.checked=false;toggle.dispatchEvent(new Event('change'));
  document.getElementById('pairing-settings').click();
 });
 assert.equal(await page.locator('#pairing-modal').count(),1);
 await page.locator('#pairing-modal button').filter({hasText:'Закрыть'}).click();
 assert.equal(await page.locator('#pairing-modal').count(),0);
 // The dock filters group rows out of calls. Clicking a contact must ask first.
 await page.evaluate(()=>{
  testUI.state.conversations.set('a'.repeat(64),{conversation:'call-contact',updatedAt:Date.now()});
  testUI.renderConversations();
 });
 await page.locator('#desk-calls').click();
 assert.equal(await page.locator('#conversations .conversation-button').count(),1);
 await page.locator('#conversations .conversation-button').click();
 assert.ok(await page.locator('[data-no]').isVisible());
 await page.locator('[data-no]').click();
 assert.equal(await page.evaluate(()=>window.sent.filter(x=>x.type==='call_start').length),0);
 await page.locator('#desk-chats').click();
 assert.equal(await page.locator('#desk-chats').getAttribute('aria-pressed'),'true');
 await page.locator('#my-device').click();
 await page.locator('#profile-link-device').click();
 assert.equal(await page.locator('#pairing-modal').getAttribute('data-stage'),'choose');
 await page.evaluate(()=>{testUI.preferences.transport='auto'});
 await page.locator('[data-pairing-receive]').click();
 const lastReceiver=()=>page.evaluate(()=>JSON.parse(window.nativeCalls.filter(c=>c.name==='receiver_command').at(-1).args.json));
 assert.deepEqual(await lastReceiver(),{type:'pairing_listen'});
 await page.evaluate(()=>testUI.pairing.incoming({id:'candidate',event:{type:'failed',message:'no_lan'}}));
 await page.locator('[data-pairing-route]').click();
 assert.deepEqual(await lastReceiver(),{type:'pairing_online',sending:false,onion:false});
 await page.evaluate(()=>{
   const incoming=e=>testUI.pairing.incoming({id:'candidate',event:{type:'pairing',session:'online',...e}});
   incoming({state:'connecting'});
   incoming({state:'listening',qr:'valanium-pair:v3-receive:fixture',qr_svg:'<svg xmlns="http://www.w3.org/2000/svg"/>'});
   testUI.pairing.event({type:'pairing',session:'online',state:'failed'});
 });
 assert.equal(await page.locator('#pairing-modal').getAttribute('data-stage'),'qr');
 assert.ok(!await page.locator('[data-pairing-alternate]').isVisible());
 await page.evaluate(()=>testUI.pairing.incoming({id:'candidate',event:{type:'pairing',state:'verify',session:'online',code:'123456'}}));
 await page.locator('[data-pairing-confirm]').click();
 assert.deepEqual(await lastReceiver(),{type:'pairing_confirm',session:'online'});
 await page.evaluate(()=>testUI.pairing.incoming({id:'candidate',event:{type:'pairing',state:'complete',session:'online'}}));
 assert.ok(await page.locator('[data-pairing-open]').isVisible());
 assert.equal(await page.evaluate(()=>testUI.state.device),'owner');
 await page.keyboard.press('Escape');
 await page.locator('#profile-link-device').click();
 await page.locator('[data-pairing-export]').click();
 assert.equal(await page.locator('#pairing-modal').getAttribute('data-stage'),'pending');
 await page.evaluate(()=>testUI.pairing.event({type:'pairing',session:'pc-tx',state:'listening',code:'RRXT-5351',qr_svg:'<svg xmlns="http://www.w3.org/2000/svg"/>'}));
 await page.locator('[data-pairing-alternate]').click();
 await code.fill('abcd1234');
 await page.locator('[data-pairing-connect]').click();
 assert.deepEqual(await page.evaluate(()=>window.sent.at(-1)),{type:'pairing_send_by_code',code:'ABCD-1234'});
 await page.keyboard.press('Escape');
 await page.locator('#appearance-close').click();
 // Read receipts require a visible conversation. Delivery and read use distinct captions.
 await page.evaluate(()=>{
  const t=testUI, peer='a'.repeat(64);
  const privacy=Object.fromEntries("direct_messages media voice files calls link_previews presence last_seen read_receipts typing voice_recording_hint discoverable profile_avatar profile_name profile_username".split(" ").map(k=>[k,{scope:'everyone',allow:[],deny:[]}]));
  t.handlers.privacy({privacy});
  t.handlers.authenticated({queued:0});
  t.selectConversation(peer);
  const list=document.getElementById('messages');
  list.replaceChildren();
  for (const [id,outgoing] of [['delivery-test',true],['visible-test',false]]) {
   const body=t.encodeContent({type:'text',id,text:'Test'});
   list.append(t.buildMessage({outgoing,body,delivery:'accepted',created_at:Date.now()},peer,'call-contact').node);
  }
  document.getElementById('appearance-open').click();
 });
 await page.waitForTimeout(330);
 assert.ok(!await page.evaluate(()=>window.sent.some(x=>x.type==='send'&&x.body.includes('visible-test'))));
 await page.locator('#settings-search').fill('печатает');
 await page.locator('#settings-search').press('Enter');
 assert.ok(await page.locator('[data-rule=typing]').isVisible());
 await page.locator('#settings-nav button[data-section=profile]').click();
 await page.locator('[data-section=profile] [data-jump=activity]').click();
 assert.ok(await page.locator('[data-rule=read_receipts]').isVisible());
 await page.setViewportSize({width:860,height:560});
 for(const name of ['security','profile','privacy','appearance','messages','data','transport']){
  await page.locator('#settings-nav button[data-section='+name+']').click();
  assert.ok(await page.evaluate(()=>['settings-page','settings-content'].every(id=>{
   const el=document.getElementById(id);return el.scrollWidth<=el.clientWidth+1;
  })),name);
 }
 // The online state and the selected mode have separate labels. Opening
 // delivery measurements should request fresh data, even without a manual refresh.
 assert.equal(await page.locator('#connection-route-state').getAttribute('data-state'),'online');
 assert.equal(await page.locator('#transport-segment [aria-checked=true][tabindex="0"]').count(),1);
 assert.ok(await page.locator('#network-mode').innerText());
 assert.equal(await page.locator('#delivery-timings').isVisible(),false);
 await page.locator('#network-metrics summary').click();
 await page.waitForFunction(()=>window.sent.some(e=>e.type==='diagnostics'),null,{timeout:3000});
 await page.evaluate(()=>testUI.handlers.diagnostics({report:{connection:{count:1,last_ms:28,p50_ms:28,p95_ms:28}}}));
 assert.match(await page.locator('#delivery-timings').innerText(),/28 ms/);
 await page.locator('#network-metrics summary').click();
 await page.emulateMedia({reducedMotion:'reduce'});
 assert.equal(await page.locator('#network-retry svg').evaluate(el=>getComputedStyle(el).animationName),'none');
 await page.emulateMedia({reducedMotion:'no-preference'});
 await page.setViewportSize({width:1440,height:1000});
 await page.locator('#appearance-close').click();
 await page.waitForFunction(()=>window.sent.some(x=>x.type==='send'&&x.body.includes('visible-test')),null,{timeout:3500});
 const status=page.locator('[data-message-id="delivery-test"] .delivery');
 assert.equal(await status.innerText(),'✓');
 await page.evaluate(()=>testUI.handlers.delivery({conversation:'call-contact',id:'delivery-test',state:'delivered'}));
 assert.match(await status.innerText(),/доставлено/);
 await page.evaluate(()=>testUI.handlers.delivery({conversation:'call-contact',id:'delivery-test',state:'read'}));
 assert.match(await status.innerText(),/прочитано/);
 assert.ok(await page.evaluate(()=>window.sent.some(e=>e.type==='announce_presence')));
 await page.evaluate(()=>testUI.handlers.peer_online({peer_device:'a'.repeat(64)}));
 assert.match(await page.locator('#peer-state').innerText(),/В сети/);
 await page.evaluate(()=>testUI.handlers.peer_typing({peer_device:'a'.repeat(64),active:true}));
 assert.match(await page.locator('#peer-state').innerText(),/печатает/);
 assert.ok(await page.locator('#conversations .typing').isVisible());
 await page.evaluate(()=>testUI.handlers.peer_typing({peer_device:'a'.repeat(64),active:false}));
 assert.match(await page.locator('#peer-state').innerText(),/В сети/);
 await page.locator('#composer').fill('typing');
 await page.locator('#composer').fill('');
 assert.deepEqual(await page.evaluate(()=>window.sent.filter(x=>x.type==='typing').slice(-2).map(x=>x.active)),[true,false]);
 // Actual browser microphone + AudioWorklet capture, explicit accept and mute.
 await page.evaluate(()=>{
  window.microphoneRequests=0;window.callStreams=[];
  const original=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
  navigator.mediaDevices.getUserMedia=async options=>{window.microphoneRequests++;const stream=await original(options);window.callStreams.push(stream);return stream;};
  void testUI.audioCalls.start('a'.repeat(64));
 });
 await page.waitForFunction(()=>window.sent.some(x=>x.type==='call_start'));
 await page.waitForTimeout(200);
 assert.equal(await page.evaluate(()=>window.sent.filter(x=>x.type==='call_audio').length),0);
 await page.evaluate(()=>testUI.handlers.call_status({call_id:'1'.repeat(32),peer_device:'a'.repeat(64),status:'connecting'}));
 await page.waitForFunction(()=>window.sent.filter(x=>x.type==='call_audio').length>=3);
 assert.equal(await page.evaluate(()=>window.sent.find(x=>x.type==='call_audio').data.length),2560);
 await page.locator('#call-panel').getByRole('button',{name:'Выключить микрофон',exact:true}).click();
 const mutedCount=await page.evaluate(()=>window.sent.filter(x=>x.type==='call_audio').length);await page.waitForTimeout(250);
 assert.equal(await page.evaluate(()=>window.sent.filter(x=>x.type==='call_audio').length),mutedCount);
 await page.locator('#call-panel').getByRole('button',{name:'Завершить',exact:true}).click();
 assert.equal(await page.evaluate(()=>window.callStreams.every(stream=>stream.getTracks().every(track=>track.readyState==='ended'))),true);
 const micRequests=await page.evaluate(()=>window.microphoneRequests);
 await page.evaluate(()=>testUI.handlers.call_status({call_id:'2'.repeat(32),peer_device:'a'.repeat(64),status:'incoming'}));
 assert.equal(await page.evaluate(()=>window.microphoneRequests),micRequests);
 await page.locator('#call-panel').getByRole('button',{name:'Принять',exact:true}).click();
 await page.waitForFunction(()=>window.sent.some(x=>x.type==='call_accept'&&x.call_id==='2'.repeat(32)));
 await page.evaluate(()=>testUI.handlers.call_status({call_id:'2'.repeat(32),peer_device:'a'.repeat(64),status:'ended'}));
 assert.equal(await page.evaluate(()=>window.callStreams.every(stream=>stream.getTracks().every(track=>track.readyState==='ended'))),true);
 await page.evaluate(()=>{
  testUI.handlers.group({group:'archived',kind:'group',title:'History',owner:'owner',members:[],history_only:true});
  testUI.selectConversation(testUI.groupKey('archived'));
 });
 assert.equal(await page.locator('#composer').isDisabled(),true);
 assert.match(await page.locator('#composer').getAttribute('placeholder'),/История группы/);
 // The history button scrolls with the oldest page. Photos keep their aspect
 // ratio without filling a fixed width or shifting the last message offscreen.
 await page.setViewportSize({width:1093,height:707});
 await page.evaluate(()=>{
  const t=testUI, peer='ac'.repeat(32), conversation='chat-layout';
  t.state.conversations.set(peer,{conversation});
  t.handlers.profile({device:peer,display_name:'X (PC)',chat_code:'OBS-P3SNM-EDHNM'});
  t.handlers.directory({entries:[{device:peer,standing:'contact'}]});
  t.selectConversation(peer);
  const pictures=[[1080,2400],[1600,800],[720,720],[1080,2400]].map(([w,h],i)=>{
    const canvas=document.createElement('canvas');canvas.width=w;canvas.height=h;
    return {type:'image',mime:'image/png',data:canvas.toDataURL().split(',')[1],caption:i===3?'Caption '.repeat(24):''};
  });
  t.handlers.history({conversation,has_more:true,messages:Array.from({length:32},(_,i)=>({
   outgoing:true,delivery:null,cursor:i+1,created_at:new Date(2026,1,1,12).getTime()-i*60000,
   body:t.encodeContent({id:'msg-'+i,...(pictures[i]||{type:'text',text:'Row '+i})})
  }))});
 });
 const messages=page.locator('#messages');
 await page.waitForFunction(()=>[...document.querySelectorAll('#messages img')].every(img=>img.complete));
 assert.equal(await messages.locator('img').count(),4);
 assert.ok(await messages.evaluate(list=>list.scrollHeight-list.scrollTop-list.clientHeight<2),'end visible after image load');
 for (const width of [1093,780,1680]) {
  await page.setViewportSize({width,height:707});
  const sizes=await messages.locator('img').evaluateAll(nodes=>nodes.map(img=>{
   const bubble=img.closest('li');
   return [img.clientWidth,img.clientHeight,img.naturalWidth/img.naturalHeight,bubble.clientWidth,bubble.scrollWidth];
  }));
  for (const [w,h,ratio,bubble,scroll] of sizes) {
   assert.ok(h>0 && Math.abs(w-h*ratio)<2 && bubble-w<=10 && scroll<=bubble+1,JSON.stringify({width,sizes}));
  }
 }
 await messages.evaluate(list=>{list.scrollTop=list.scrollHeight;});
 assert.ok(await messages.evaluate(list=>list.querySelector('#history-more').getBoundingClientRect().bottom<list.getBoundingClientRect().top));
 await page.locator('#messages [data-message-id="msg-0"] img').click();
 assert.ok(await page.locator('#image-viewer').isVisible());
 await page.keyboard.press('Escape');
 await messages.evaluate(list=>{list.scrollTop=0;});
 await page.waitForFunction(()=>window.sent.some(x=>x.type==='history'&&x.conversation==='chat-layout'&&x.before===32));
 const oldest=messages.locator('[data-message-id="msg-31"]');
 const y=(await oldest.boundingBox()).y;
 await page.evaluate(()=>testUI.handlers.history({conversation:'chat-layout',has_more:false,
  messages:Array.from({length:12},(_,i)=>({body:'Earlier '+i,created_at:new Date(2026,1,1,12).getTime()-(32+i)*60000,cursor:33+i,outgoing:false}))}));
 assert.ok(Math.abs((await oldest.boundingBox()).y-y)<2,'history anchor');
 assert.equal(await page.locator('#history-more').count(),0);
 assert.equal(await messages.locator('.day-divider').count(),1);
 await page.setViewportSize({width:1093,height:707});
 await page.locator('#peer-open').click();
 const card=page.locator('#peer-modal');
 assert.equal(await card.locator('#peer-modal-avatar').innerText(),'XP');
 assert.equal((await card.innerText()).split('OBS-P3SNM-EDHNM').length,2);
 assert.ok(await card.locator('#peer-delete').isHidden());
 await card.locator('#peer-modal-code').click();
 assert.equal(await page.evaluate(()=>window.copied),'OBS-P3SNM-EDHNM');
 await card.locator('#peer-modal-device').click();
 assert.equal(await page.evaluate(()=>window.copied),'ac'.repeat(32));
 await card.locator('#contact-more summary').click();
 assert.ok(await card.locator('#peer-delete').isVisible());
 await card.locator('#peer-verify').click();
 assert.equal(await page.evaluate(()=>window.sent.at(-1).type),'verify');
 const safety='061099105 098237255 082095130 050188142 014250051';
 await page.evaluate(safety_number=>testUI.handlers.verification({peer_device:testUI.state.current,
  safety_number,epoch:1,epoch_code:'037085 170232 223149 059169 103197',verified:false}),safety);
 const verify=page.locator('#verification');
 assert.ok(await verify.evaluate(dialog=>dialog.matches(':modal')));
 assert.ok(await verify.locator('#epoch-code').isHidden());
 await verify.locator('summary').click();
 assert.ok(await verify.locator('#epoch-code').isVisible());
 assert.ok(await verify.locator('#verification-confirm').isDisabled());
 await verify.locator('input').fill('bad code');
 await verify.locator('input').press('Enter');
 assert.deepEqual(await page.evaluate(()=>window.sent.at(-1)),{type:'verification_confirm',peer_device:'ac'.repeat(32),proof:'bad code'});
 await page.evaluate(()=>testUI.handlers.verification_checked({peer_device:testUI.state.current,verified:false}));
 assert.ok(await verify.locator('#key-error').isVisible());
 await verify.locator('input').fill(safety);
 await verify.locator('#verification-confirm').click();
 await page.evaluate(()=>testUI.handlers.verification_checked({peer_device:testUI.state.current,verified:true}));
 assert.equal(await verify.getAttribute('data-verified'),'true');
 assert.equal(await verify.locator('input').inputValue(),'');
 await page.keyboard.press('Escape');
 assert.ok(await verify.isHidden());
 await page.evaluate(()=>testUI.handlers.verification_checked({peer_device:testUI.state.current,verified:false}));
 assert.ok(await verify.isHidden());
 await page.locator('#peer-open').click();
 await page.locator('#peer-rename').click();
 await page.locator('.rename-dialog input').fill('Local name');
 await page.locator('.rename-dialog input').press('Enter');
 assert.deepEqual(await page.evaluate(()=>window.sent.at(-1)),{type:'contact_name',device:'ac'.repeat(32),name:'Local name'});
 // Long names, light theme, pending profile information and destructive actions.
 await page.setViewportSize({width:820,height:550});
 await page.evaluate(()=>{
  document.documentElement.dataset.theme='light';
  testUI.handlers.profile({device:testUI.state.current,display_name:'ДлинноеИмя'.repeat(8)});
 });
 await page.locator('#peer-open').click();
 assert.ok(await page.locator('#peer-modal-code').isHidden());
 assert.ok(await card.evaluate(node=>node.scrollWidth===node.clientWidth));
 await page.evaluate(()=>testUI.handlers.profile({device:testUI.state.current,chat_code:'OBS-P3SNM-EDHNM',display_name:'X (PC)'}));
 assert.ok(await page.locator('#peer-modal-code').isVisible());
 await page.locator('#contact-more summary').click();
 await page.locator('#peer-delete').click();
 assert.ok(await page.locator('.action-confirm').isVisible());
 await page.keyboard.press('Escape');
 assert.equal(await page.locator('.action-confirm').count(),0);
 assert.equal(await page.evaluate(()=>window.sent.some(msg=>msg.type==='delete_conversation'&&msg.conversation==='chat-layout')),false);
 await page.locator('#verify').click();
 await page.evaluate(()=>testUI.handlers.verification({peer_device:'other',safety_number:'unrelated',verified:true}));
 assert.ok(await verify.isHidden());
 await page.evaluate(()=>testUI.handlers.verification({peer_device:testUI.state.current,safety_number:'000000001',epoch:7,epoch_code:'000',verified:true}));
 assert.ok(await verify.isVisible());
 await page.evaluate(()=>testUI.selectConversation('alice'));
 assert.ok(await verify.isHidden());
 assert.deepEqual(errors,[]);
 console.log('PASS: profiles, verification, photo layout, history pagination, selection/copy, chat/group pins and deletion, delete confirmation, dividers, zoom invariance, drawing/undo, captured photo recipient, QR pairing UI, browser audio capture/mute/consent/cleanup; no page errors');
 } finally { await browser.close(); server.close(); }
})().catch(e=>{console.error(e);server.close();process.exitCode=1;});
