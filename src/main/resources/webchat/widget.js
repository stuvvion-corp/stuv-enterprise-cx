/*
 * Chat web de CX. Se pone en cualquier página con:
 *   <script src="https://SERVIDOR/public/webchat/CANAL/widget.js" defer></script>
 * Vive en un shadow root: ni hereda ni cambia los estilos de la página. Todo el texto recibido se pinta como texto, nunca como HTML.
 */
(() => {
  const base = document.currentScript.src.replace(/\/widget\.js.*$/, '');
  const key = 'cx-chat:' + base;
  const stored = { get: () => { try { return localStorage.getItem(key); } catch { return null; } }, set: (v) => { try { v ? localStorage.setItem(key, v) : localStorage.removeItem(key); } catch { /* sin almacenamiento, la sesión dura lo que la página */ } } };
  let token = stored.get(), last = 0, visible = false, timer = null, loading = false;

  const el = (tag, props = {}, ...children) => { const e = Object.assign(document.createElement(tag), props); e.append(...children); return e; };
  const call = async (path, options = {}) => {
    const response = await fetch(base + path, { ...options, credentials: 'omit', headers: { ...(options.body ? { 'Content-Type': options.type || 'application/json' } : {}), ...(token ? { 'X-Chat-Token': token } : {}) } });
    if (!response.ok) { const body = await response.json().catch(() => ({})); throw Object.assign(new Error(body.message || 'No pudimos conectar. Inténtalo de nuevo.'), { status: response.status }); }
    return response;
  };

  const host = el('div');
  const root = host.attachShadow({ mode: 'open' });
  root.append(el('style', { textContent: `
    :host { all: initial; } * { box-sizing: border-box; font: 15px/1.45 system-ui, sans-serif; }
    .open { position: fixed; right: 20px; bottom: 20px; z-index: 2147483000; border: 0; border-radius: 28px; padding: 14px 20px; background: #1f3a5f; color: #fff; cursor: pointer; box-shadow: 0 4px 16px #0004; }
    .panel { position: fixed; right: 20px; bottom: 20px; z-index: 2147483000; width: min(370px, calc(100vw - 24px)); height: min(560px, calc(100vh - 40px)); display: flex; flex-direction: column; background: #fff; color: #1c2430; border-radius: 14px; overflow: hidden; box-shadow: 0 8px 32px #0005; }
    [hidden] { display: none !important; } header { display: flex; align-items: center; gap: 8px; padding: 12px 14px; background: #1f3a5f; color: #fff; } header strong { flex: 1; font-weight: 600; }
    header button { border: 0; background: none; color: #fff; cursor: pointer; font-size: 20px; padding: 4px 8px; } .lines { flex: 1; overflow-y: auto; padding: 14px; display: flex; flex-direction: column; gap: 8px; }
    .line { max-width: 85%; padding: 8px 12px; border-radius: 12px; background: #eef1f5; align-self: flex-start; white-space: pre-wrap; overflow-wrap: anywhere; } .line.mine { background: #d8e6f7; align-self: flex-end; }
    .line button { display: block; margin-top: 4px; border: 0; padding: 0; background: none; color: #1f4f8f; text-decoration: underline; cursor: pointer; text-align: left; } .note { padding: 8px 14px; font-size: 13px; color: #56606d; } .error { color: #a3201b; }
    form { display: flex; gap: 8px; padding: 10px; border-top: 1px solid #dde2e8; } form.start { flex-direction: column; border: 0; padding: 14px; } input, textarea { width: 100%; border: 1px solid #8a94a1; border-radius: 8px; padding: 9px 10px; color: inherit; background: #fff; resize: none; }
    form button { border: 0; border-radius: 8px; padding: 9px 16px; background: #1f3a5f; color: #fff; cursor: pointer; } form button:disabled { opacity: .5; } :focus-visible { outline: 3px solid #f0a92e; outline-offset: 1px; }` }));

  const launcher = el('button', { className: 'open', type: 'button', textContent: 'Escríbenos' });
  const title = el('strong', { textContent: 'Chat' });
  const dismiss = el('button', { type: 'button', textContent: '×', ariaLabel: 'Cerrar el chat' });
  const lines = el('div', { className: 'lines', role: 'log', ariaLive: 'polite' });
  const status = el('div', { className: 'note', role: 'status', hidden: true });
  const name = el('input', { placeholder: 'Tu nombre (opcional)', ariaLabel: 'Tu nombre', maxLength: 120, autocomplete: 'name' });
  const email = el('input', { type: 'email', placeholder: 'Tu correo (opcional)', ariaLabel: 'Tu correo', maxLength: 200, autocomplete: 'email' });
  const start = el('form', { className: 'start' }, name, email, el('button', { textContent: 'Empezar a conversar' }));
  const text = el('textarea', { rows: 2, placeholder: 'Escribe tu mensaje', ariaLabel: 'Tu mensaje', maxLength: 4000 });
  const send = el('button', { textContent: 'Enviar' });
  const picker = el('input', { type: 'file', hidden: true, accept: 'image/*,audio/ogg,audio/mpeg,video/mp4,application/pdf,.docx,.xlsx,.txt' });
  const attach = el('button', { type: 'button', textContent: '📎', ariaLabel: 'Enviar un archivo', title: 'Enviar un archivo', hidden: true });
  const write = el('form', {}, attach, picker, text, send);
  const panel = el('div', { className: 'panel', role: 'dialog', ariaLabel: 'Chat', hidden: true }, el('header', {}, title, dismiss), lines, status, start, write);
  root.append(launcher, panel);

  const say = (message, error) => { status.textContent = message || ''; status.hidden = !message; status.classList.toggle('error', !!error); };
  const show = () => { start.hidden = !!token; write.hidden = !token; };
  const forget = () => { token = null; last = 0; stored.set(null); lines.replaceChildren(); show(); };

  const download = async (file) => {
    try {
      const url = URL.createObjectURL(await (await call('/attachments/' + file.id)).blob());
      el('a', { href: url, download: file.name }).click();
      setTimeout(() => URL.revokeObjectURL(url), 60000);
    } catch (e) { say(e.message, true); }
  };
  const refresh = async () => {
    if (!token || loading) return;
    loading = true;
    try {
      const news = await (await call('/messages?after=' + last)).json();
      for (const m of news) {
        const line = el('div', { className: m.mine ? 'line mine' : 'line', textContent: m.text });
        for (const f of m.files) line.append(el('button', { type: 'button', textContent: 'Descargar ' + f.name, onclick: () => download(f) }));
        lines.append(line);
        last = m.seq;
      }
      if (news.length) { lines.scrollTop = lines.scrollHeight; say(''); }
    } catch (e) { if (e.status === 404) forget(); else say(e.message, true); } finally { loading = false; }
  };
  const poll = () => { clearTimeout(timer); if (visible) timer = setTimeout(async () => { if (!document.hidden) await refresh(); poll(); }, 4000); };

  launcher.onclick = async () => {
    visible = true; panel.hidden = false; launcher.hidden = true; show();
    try { const info = await (await call('')).json(); title.textContent = info.name; attach.hidden = !info.files; if (!info.open) say('Ahora estamos fuera de horario. Déjanos tu mensaje y te responderemos.'); } catch (e) { say(e.message, true); }
    await refresh(); poll(); (token ? text : name).focus();
  };
  dismiss.onclick = () => { visible = false; clearTimeout(timer); panel.hidden = true; launcher.hidden = false; launcher.focus(); };
  panel.onkeydown = (e) => { if (e.key === 'Escape') dismiss.onclick(); };
  start.onsubmit = async (e) => {
    e.preventDefault();
    try { token = (await (await call('/sessions', { method: 'POST', body: JSON.stringify({ name: name.value, email: email.value }) })).json()).token; stored.set(token); say(''); show(); text.focus(); } catch (x) { say(x.message, true); }
  };
  write.onsubmit = async (e) => {
    e.preventDefault();
    if (!text.value.trim() || send.disabled) return;
    send.disabled = true;
    try { await call('/messages', { method: 'POST', body: JSON.stringify({ text: text.value }) }); text.value = ''; await refresh(); } catch (x) { if (x.status === 404) forget(); say(x.message, true); } finally { send.disabled = false; text.focus(); }
  };
  attach.onclick = () => picker.click();
  picker.onchange = async () => {
    const file = picker.files[0]; picker.value = '';
    if (!file) return;
    if (file.size > 10485760) return say('Un archivo pesa como máximo 10 MB.', true);
    attach.disabled = true; say('Enviando ' + file.name + '…');
    try { await call('/attachments?name=' + encodeURIComponent(file.name), { method: 'POST', body: file, type: file.type || 'text/plain' }); say(''); await refresh(); } catch (x) { if (x.status === 404) forget(); say(x.message, true); } finally { attach.disabled = false; }
  };
  text.onkeydown = (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); write.requestSubmit(); } };

  document.body.append(host);
})();
