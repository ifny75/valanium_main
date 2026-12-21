/** Account linking. Keep invitations and camera frames out of storage and logs. */
export function createPairing({ send: main, invoke, tr, hasIdentity, onion, prepareTor }) {
  let receiver = '', internet = false, secondary = false, epoch = 0;
  const closeReceiver = id => invoke('receiver_command',{id,json:'close'}).catch(()=>{});
  function send(payload) {
    if (!secondary) return main(payload);
    if (!receiver) return Promise.resolve(false);
    return invoke('receiver_command',{id:receiver,json:JSON.stringify(payload)}).then(()=>true,()=>false);
  }
  async function switchProfile(name) {
    try {
      await invoke('switch_profile',{name});
      window.location.reload();
    } catch {
      if (modal) label('state','Не удалось открыть профиль. Повторите попытку.');
      else window.alert(tr('Не удалось открыть профиль. Повторите попытку.'));
    }
  }
  async function refreshProfiles() {
    const list = document.getElementById('linked-profiles');
    const profiles = await invoke('linked_profiles').catch(()=>null);
    list.replaceChildren();
    list.hidden = !profiles?.length;
    for (const [number,name] of profiles || []) {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = tr('Переключиться на профиль') + ' ' + number;
      button.onclick = () => switchProfile(name);
      list.append(button);
    }
  }
  function incoming({id,event:e}) {
    if (!receiver || id !== receiver || !modal) return;
    if (e.type === 'failed') failed(e.message);
    else event(e,true);
  }
  let active = false, offered = false, modal = null, origin, session = '', receiving;
  let camera, frame, generation = 0, clock, stage = '';
  const enabled = () => localStorage.getItem('valanium.pairing.discovery') !== 'false';
  const by = name => modal.querySelector('[data-pairing-' + name + ']');
  const label = (name, value) => { by(name).textContent = tr(value); };
  function stopCamera() {
    generation++;
    cancelAnimationFrame(frame);
    camera?.getTracks().forEach(track => track.stop());
    camera = null;
    if (modal) by('video').srcObject = null;
  }
  function stop() {
    stopCamera();
    clearInterval(clock);
    epoch++;
    if (receiver) void closeReceiver(receiver);
    if (active) {
      void main({type:'pairing_discover',enabled:false});
      if (!secondary && stage !== 'complete') void main({type:'pairing_cancel'});
    }
    receiver = '';
    secondary = internet = active = false;
    session = stage = '';
    if (modal) {
      by('password').value = by('code').value = '';
      modal.close(); modal.remove(); modal = null;
      origin?.focus();
    }
    document.getElementById('pairing-offer')?.remove();
  }
  function start(identity) {
    if (active || !enabled() || document.hidden || !document.hasFocus()) return;
    if (identity) {
      active = true;
      void main({type:'pairing_discover',enabled:true});
    }
  }
  function display(next, message) {
    if (!modal) return;
    clearInterval(clock);
    stage = next;
    if (next !== 'scan') stopCamera();
    modal.dataset.stage = next;
    label('state', message);
    by('direction').hidden = next === 'choose';
    by('direction').textContent = tr(receiving ? 'Телефон → Компьютер' : 'Компьютер → Телефон')
      + (internet ? '  ·  ' + tr('Через интернет') : '');
    for (const el of modal.querySelectorAll('[data-stages]')) {
      el.hidden = !el.dataset.stages.split(' ').includes(next);
    }
    by('alternate').hidden = internet || !['qr','failed'].includes(next);
    by('route').textContent = tr(internet ? 'Перейти на локальную сеть' : 'Через интернет');
    by('lan').setAttribute('aria-pressed',String(!internet));
    by('online').setAttribute('aria-pressed',String(internet));
    label('hint', internet ? 'QR через Valanium. Подходит для разных сетей и VPN.' : 'Устройства должны быть в одной сети Wi-Fi.');
    by('change').hidden = !hasIdentity() || !['qr','failed','unlock','join','legacy','pending'].includes(next);
    by('note').hidden = !['qr','join','legacy'].includes(next);
    label('note',internet ? 'Зашифрованный перенос через Valanium. На обоих устройствах нужна новая версия.'
      : 'Для QR и кода нужна общая сеть. Если устройства не видят друг друга, выберите «Через интернет».');
    modal.scrollTop = 0;
    if (next !== 'qr') {
      by('image').removeAttribute('src');
      by('short').textContent = by('time').textContent = '';
    }
    if (next !== 'verify' && next !== 'unlock') by('password').value = by('check').textContent = '';
  }
  function failed(reason) {
    if (!modal || stage === 'choose' || stage === 'complete') return;
    if (session) void send({type:'pairing_cancel'});
    session = '';
    const messages = {
      no_lan:'Не найден сетевой адрес. Выберите «Через интернет».',
      socket:'Не удалось открыть локальное соединение. Выберите «Через интернет».',
      occupied:'На ПК уже есть аккаунт. Выберите «Телефон → Компьютер» для отдельного профиля.',
      unlock:'Не удалось подтвердить. Проверьте пароль приложения.',
      profile:'Не удалось создать отдельный профиль. Проверьте доступ к папке приложения.',
      tor:'Tor недоступен. Проверьте его в настройках подключения.',
      relay:'Нет соединения через интернет. Проверьте маршрут и создайте новый QR.',
    };
    if (stage === 'qr' && reason !== 'profile') {
      display('failed','Срок действия QR истёк или связь прервалась. Создайте новый QR.');
      return;
    }
    display('failed',messages[reason] || (internet ? messages.relay :
      'Не удалось соединиться в локальной сети. Попробуйте «Через интернет» или введите код с телефона.'));
  }
  async function command(payload) {
    const turn = epoch;
    if (await send(payload) === false && turn === epoch) failed();
  }
  async function offer(password = null) {
    const turn = ++epoch;
    session = '';
    display('pending', 'Готовим QR…');
    if (secondary && !receiver) {
      try {
        if (password === null && await invoke('app_lock_enabled')) {
          if (epoch === turn) display('unlock','Введите пароль приложения для защиты нового профиля.');
          return;
        }
        if (epoch !== turn) return;
        const id = await invoke('prepare_receiver',{password});
        if (!id) throw Error();
        if (epoch !== turn) { void closeReceiver(id); return; }
        receiver = id;
      } catch (error) {
        if (epoch !== turn) return;
        if (String(error)==='password') display('unlock','Неверный пароль');
        else failed('profile');
        return;
      }
    }
    if (internet) {
      label('state','Открываем канал через интернет…');
      const tor = onion();
      if (tor) {
        try { await prepareTor(); }
        catch { if (turn === epoch) failed('tor'); return; }
      }
      if (turn === epoch) void command({type:'pairing_online',sending:!receiving,onion:tor});
    } else void command({type:receiving ? 'pairing_listen' : 'pairing_offer'});
  }
  function choose() {
    epoch++;
    if (receiver) void closeReceiver(receiver);
    else if (!secondary && stage) void main({type:'pairing_cancel'});
    session = receiver = '';
    internet = secondary = false;
    label('title','Подключить устройство');
    display('choose','Куда перенести аккаунт и чаты?');
  }
  function connect(raw) {
    const value = raw.trim();
    const prefix = receiving ? 'valanium-pair:v2-offer:' : 'valanium-pair:v2:';
    const short = /^[a-z]{4}-?[0-9]{4}$/i.test(value);
    if (!short && (!value.startsWith(prefix) || value.length > 2048)) {
      label('state', 'Проверьте код или QR на другом устройстве.');
      return;
    }
    session = '';
    by('code').value = '';
    display('pending', 'Ищем устройство в этой сети…');
    void command(short && !receiving
      ? {type:'pairing_send_by_code',code:value.toUpperCase()}
      : {type:'pairing_connect',qr:short ? value.toUpperCase() : value});
  }
  async function scan() {
    stopCamera();
    const turn = generation;
    display('scan', 'Наведите камеру на QR с устройства, где уже открыт аккаунт.');
    const video = by('video');
    try {
      const stream = await navigator.mediaDevices.getUserMedia({video:{width:{ideal:1280}},audio:false});
      if (turn !== generation) { stream.getTracks().forEach(t => t.stop()); return; }
      camera = stream;
      video.srcObject = stream;
      await video.play();
      const canvas = document.createElement('canvas');
      const ctx = canvas.getContext('2d',{willReadFrequently:true});
      let last = 0;
      function read(now) {
        if (turn !== generation) return;
        if (video.readyState >= 2 && now - last >= 155) {
          last = now;
          const size = Math.min(video.videoWidth,video.videoHeight);
          const edge = Math.min(size, 800);
          canvas.width = canvas.height = edge;
          ctx.drawImage(video,(video.videoWidth-size)/2,(video.videoHeight-size)/2,size,size,0,0,edge,edge);
          const result = window.jsQR(ctx.getImageData(0,0,edge,edge).data,edge,edge,{inversionAttempts:'dontInvert'});
          if (result?.data.startsWith('valanium-pair:v2-offer:') && result.data.length <= 2048) {
            connect(result.data);
            return;
          }
          if (result) label('state','Откройте QR подключения на устройстве с аккаунтом.');
        }
        frame = requestAnimationFrame(read);
      }
      frame = requestAnimationFrame(read);
    } catch {
      if (turn === generation) display('join','Камера недоступна. Введите код с другого устройства.');
    }
  }
  function open() {
    if (modal) return;
    receiving = !hasIdentity();
    active = true;
    origin = document.activeElement;
    modal = document.createElement('dialog');
    modal.id = 'pairing-modal';
    modal.setAttribute('aria-labelledby','pair-title');
    modal.innerHTML = [
      '<header><h2 id="pair-title" data-pairing-title></h2><button data-pairing-close></button></header>',
      '<div data-pairing-direction></div>',
      '<button data-stages="pending qr failed unlock legacy join" data-pairing-change class="pair-link"></button>',
      '<p data-pairing-state role="status"></p>',
      '<div class="pair-switch" data-stages="choose"><button data-pairing-lan></button><button data-pairing-online></button></div>',
      '<small data-pairing-hint data-stages="choose"></small>',
      '<div class="pair-choices" data-stages="choose">',
      '<button data-pairing-receive><b data-pairing-to-pc></b><small data-pairing-keep></small></button>',
      '<button data-pairing-export><b data-pairing-to-phone></b><small data-pairing-empty></small></button></div>',
      '<div class="pair-qr" data-stages="qr"><img data-pairing-image><strong data-pairing-short></strong><small data-pairing-time></small></div>',
      '<video data-stages="scan" data-pairing-video muted playsinline></video>',
      '<form data-stages="join legacy"><input data-pairing-code autocomplete="off" spellcheck="false" maxlength="2048" placeholder="RRXT-5351"><button class="pair-primary" data-pairing-connect></button></form>',
      '<button class="pair-secondary" data-stages="join" data-pairing-scan></button>',
      '<button class="pair-secondary" data-stages="scan legacy join" data-pairing-back></button>',
      '<button class="pair-secondary" data-stages="qr failed" data-pairing-route></button>',
      '<button class="pair-link" data-stages="qr failed" data-pairing-alternate></button>',
      '<strong data-stages="verify" data-pairing-check></strong>',
      '<input data-stages="verify unlock" data-pairing-password type="password" autocomplete="off">',
      '<button data-stages="verify" data-pairing-confirm class="pair-primary"></button>',
      '<button data-stages="failed" data-pairing-again class="pair-primary"></button>',
      '<button data-stages="unlock" data-pairing-unlock class="pair-primary"></button>',
      '<button data-stages="complete" data-pairing-open class="pair-primary"></button>',
      '<small data-pairing-note></small>'
    ].join('');
    document.body.append(modal);
    label('title', receiving ? 'Войти на компьютере' : 'Подключить устройство');
    label('close','Закрыть');
    label('scan','Сканировать QR камерой');
    label('back','Назад');
    label('connect','Подключить по коду');
    label('alternate', 'Ввести код с телефона');
    label('confirm','Код совпадает — подключить');
    label('again','Повторить');
    label('lan','Локальная сеть');
    label('online','Через интернет');
    label('to-pc','Телефон → Компьютер');
    label('to-phone','Компьютер → Телефон');
    label('keep','Добавить аккаунт с телефона отдельным профилем. Текущий профиль и чаты сохранятся.');
    label('empty','Войти на телефоне без аккаунта.');
    label('change','Изменить направление');
    label('unlock','Продолжить');
    label('open','Открыть профиль с телефона');
    by('password').placeholder = tr('Пароль приложения, если он установлен');
    by('password').setAttribute('aria-label',by('password').placeholder);
    by('image').alt = tr('QR подключения устройства');
    by('code').setAttribute('aria-label',tr('Код подключения'));
    const begin = () => {
      by('code').value = '';
      offer();
    };
    const manual = () => {
      session = '';
      void send({type:'pairing_cancel'});
      display(receiving ? 'join' : 'legacy','На телефоне нажмите «Показать QR и код на телефоне» и введите код сюда.');
      by('code').focus();
    };
    by('code').oninput = e => {
      const input = e.target;
      if (/^[a-z]{0,4}-?[0-9]{0,4}$/i.test(input.value))
        input.value = input.value.toUpperCase().replace(/^([A-Z]{4})([0-9])/, '$1-$2');
    };
    modal.querySelector('form').onsubmit = e => { e.preventDefault(); connect(by('code').value); };
    by('scan').onclick = scan;
    by('alternate').onclick = manual;
    by('back').onclick = () => stage === 'scan' ? manual() : begin();
    by('change').onclick = choose;
    by('lan').onclick = by('online').onclick = e => {
      internet = e.currentTarget === by('online');
      display('choose','Куда перенести аккаунт и чаты?');
    };
    by('receive').onclick = () => {
      secondary = receiving = true;
      label('title','Добавить профиль');
      begin();
    };
    by('export').onclick = () => { receiving = false; begin(); };
    by('unlock').onclick = () => {
      const password = by('password').value;
      by('password').value = '';
      void offer(password);
    };
    by('route').onclick = async () => {
      const turn = ++epoch;
      session = '';
      internet = !internet;
      display('pending','Готовим QR…');
      await send({type:'pairing_cancel'});
      if (turn === epoch) begin();
    };
    by('again').onclick = begin;
    by('close').onclick = stop;
    by('confirm').onclick = async () => {
      const id = session, password = by('password').value || null;
      by('password').value = '';
      by('confirm').disabled = true;
      try {
        if (receiving) {
          if (await send({type:'pairing_confirm',session:id}) === false) throw Error();
        } else await invoke('pairing_confirm',{session:id,password});
        if (modal && session === id && stage === 'verify') display('waiting','Ожидаем подтверждение второго устройства…');
      } catch {
        if (!modal || session !== id) return;
        by('confirm').disabled = false;
        label('state','Не удалось подтвердить. Проверьте пароль приложения.');
      }
    };
    modal.oncancel = e => {e.preventDefault(); stop();};
    modal.showModal();
    if (hasIdentity()) choose(); else begin();
  }
  function event(e, isolated = false) {
    if (!active || isolated !== secondary) return;
    if (e.type === 'pairing_found') {
      if (offered || modal || !enabled() || !hasIdentity()) return;
      offered = true;
      const notice = document.createElement('div');
      notice.id = 'pairing-offer'; notice.className = 'pairing-offer';
      notice.textContent = tr('Рядом найдено устройство Valanium');
      for (const [title,action] of [['Подключить',open],['Не сейчас',()=>{}]]) {
        const button = document.createElement('button');
        button.textContent = tr(title);
        button.onclick = () => { notice.remove(); action(); };
        notice.append(button);
      }
      document.body.append(notice);
      return;
    }
    if (!modal) return;
    if (e.state === 'listening' && stage === 'pending') {
      if (session && session !== e.session) return;
      if (e.qr && e.qr.startsWith('valanium-pair:v3-') !== internet) return;
      session = e.session;
      display('qr', receiving
        ? 'На телефоне откройте профиль → «Подключить устройство». Отсканируйте QR и выберите перенос на компьютер.'
        : 'На телефоне выберите «Войти по QR или коду». Отсканируйте QR и выберите перенос на телефон.');
      by('image').src = 'data:image/svg+xml;base64,' + btoa(e.qr_svg);
      by('short').textContent = e.code || '';
      by('short').hidden = !e.code;
      modal.dataset.internet = String(internet);
      const until = Date.now()+180000;
      const tick = () => {
        const left = Math.ceil((until-Date.now())/1000);
        if (left <= 0) {
          void send({type:'pairing_cancel'});
          session = '';
          display('failed','Срок действия QR истёк. Создайте новый код.');
          return;
        }
        by('time').textContent = tr('Осталось')+' '+Math.floor(left/60)+':'+String(left%60).padStart(2,'0');
      };
      clock = setInterval(tick,1000);tick();
      return;
    }
    if (e.state === 'connecting' && stage === 'pending') { session = e.session; return; }
    if (!session || e.session !== session) return;
    if (e.state === 'verify') {
      display('verify','Сверьте код на обоих экранах. Подтвердите только при полном совпадении.');
      by('check').textContent = e.code;
      by('password').hidden = receiving;
      by('confirm').disabled = false;
    } else if (e.state === 'transferring') {
      display('transfer','Переносим чаты и сообщения…');
      by('state').append(' '+e.code);
    } else if (e.state === 'failed') failed(e.code);
    else if (e.state === 'complete') {
      if (secondary) {
        display('complete','Аккаунт и чаты перенесены. Вернуться к прежнему профилю можно в настройках профиля.');
        const name = 'valanium-session-' + receiver + '.db';
        by('open').onclick = () => switchProfile(name);
        void refreshProfiles();
        return;
      }
      stage = 'complete';
      stop();
      const done = document.createElement('div');
      done.className = 'pairing-offer';
      done.textContent = tr('Устройство подключено. Чаты и история перенесены.');
      document.body.append(done);
      setTimeout(()=>done.remove(),8000);
      start(hasIdentity());
    }
  }
  for (const id of ['pairing-settings','pairing-entry','pairing-welcome']) document.getElementById(id).addEventListener('click',open);
  for (const toggle of document.querySelectorAll('[data-pairing-discovery]')) {
    toggle.checked = enabled();
    toggle.onchange = () => {
      localStorage.setItem('valanium.pairing.discovery',String(toggle.checked));
      document.querySelectorAll('[data-pairing-discovery]').forEach(other => other.checked = toggle.checked);
      if (toggle.checked) start(hasIdentity()); else stop();
    };
  }
  document.addEventListener('visibilitychange',()=>{
    if (document.hidden) {
      if (!modal || stage === 'scan') stop();
    } else {offered=false;start(hasIdentity());}
  });
  document.addEventListener('keydown',e=>{if (modal && e.key==='Escape'){e.preventDefault();e.stopImmediatePropagation();stop();}},true);
  window.addEventListener('beforeunload',stop);
  return {event,start,stop,incoming,refreshProfiles,failed:reason=>{if (!secondary) failed(reason);}};
}
