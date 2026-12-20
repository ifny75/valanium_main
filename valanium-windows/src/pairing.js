/** Local account linking. Keep invitations and camera frames out of storage and logs. */
export function createPairing({ send, invoke, tr, hasIdentity }) {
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
    if (active) {
      void send({type:'pairing_discover',enabled:false});
      void send({type:'pairing_cancel'});
    }
    active = false;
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
      void send({type:'pairing_discover',enabled:true});
    }
  }
  function display(next, message) {
    if (!modal) return;
    clearInterval(clock);
    stage = next;
    if (next !== 'scan') stopCamera();
    modal.dataset.stage = next;
    label('state', message);
    by('direction').textContent = tr(receiving ? 'Телефон → Компьютер' : 'Компьютер → Телефон');
    for (const el of modal.querySelectorAll('[data-stages]')) {
      el.hidden = !el.dataset.stages.split(' ').includes(next);
    }
    if (next !== 'qr') {
      by('image').removeAttribute('src');
      by('short').textContent = by('time').textContent = '';
    }
    if (next !== 'verify') by('password').value = by('check').textContent = '';
  }
  function failed() {
    if (!modal) return;
    if (session) void send({type:'pairing_cancel'});
    session = '';
    display('failed', 'Соединение не установлено. Проверьте общую сеть Wi-Fi и попробуйте ввести код с телефона.');
  }
  async function command(payload) {
    if (await send(payload) === false) failed();
  }
  function offer() {
    session = '';
    display('pending', 'Готовим QR…');
    void command({type:receiving ? 'pairing_listen' : 'pairing_offer'});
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
      '<p data-pairing-state role="status"></p>',
      '<div class="pair-qr" data-stages="qr"><img data-pairing-image><strong data-pairing-short></strong><small data-pairing-time></small></div>',
      '<video data-stages="scan" data-pairing-video muted playsinline></video>',
      '<form data-stages="join legacy"><input data-pairing-code autocomplete="off" spellcheck="false" maxlength="2048" placeholder="RRXT-5351"><button class="pair-primary" data-pairing-connect></button></form>',
      '<button class="pair-secondary" data-stages="join" data-pairing-scan></button>',
      '<button class="pair-secondary" data-stages="scan legacy join" data-pairing-back></button>',
      '<button class="pair-link" data-stages="qr failed" data-pairing-alternate></button>',
      '<strong data-stages="verify" data-pairing-check></strong>',
      '<input data-stages="verify" data-pairing-password type="password" autocomplete="off">',
      '<button data-stages="verify" data-pairing-confirm class="pair-primary"></button>',
      '<button data-stages="failed" data-pairing-again class="pair-primary"></button>',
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
    label('note','Оба устройства должны быть в одной сети Wi-Fi. Оставьте окна открытыми до конца переноса.');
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
    begin();
  }
  function event(e) {
    if (!active) return;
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
      session = e.session;
      display('qr', receiving
        ? 'На телефоне откройте профиль → «Подключить устройство». Отсканируйте QR и выберите перенос на компьютер.'
        : 'На телефоне выберите «Войти по QR или коду». Отсканируйте QR и выберите перенос на телефон.');
      by('image').src = 'data:image/svg+xml;base64,' + btoa(e.qr_svg);
      by('short').textContent = e.code || '';
      by('short').hidden = !e.code;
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
    } else if (e.state === 'failed') failed();
    else if (e.state === 'complete') {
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
  document.addEventListener('visibilitychange',()=>{ if (document.hidden) stop(); else {offered=false;start(hasIdentity());} });
  document.addEventListener('keydown',e=>{if (modal && e.key==='Escape'){e.preventDefault();e.stopImmediatePropagation();stop();}},true);
  window.addEventListener('beforeunload',stop);
  return {event,start,stop,failed};
}
