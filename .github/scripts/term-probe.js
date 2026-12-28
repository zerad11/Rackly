// Осматривает WebView терминала через DevTools-протокол: версия движка, размеры, буфер xterm
const port = process.argv[2] || 9333;
(async () => {
  const list = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
  const page = list.find(p => (p.url || '').includes('terminal/index.html'));
  if (!page) { console.log('страница терминала не найдена: ' + list.map(p => p.url).join(', ')); return; }
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise(r => ws.addEventListener('open', r));
  const expr = `(function(){
    var r = { ua: 'Chrome ' + (navigator.userAgent.split('Chrome/')[1] || '?').split(' ')[0], hasTerm: typeof term };
    function rect(sel) { var e = document.querySelector(sel); if (!e) return 'нет'; var b = e.getBoundingClientRect(); return Math.round(b.width) + 'x' + Math.round(b.height) + '@' + Math.round(b.top); }
    r.win = innerWidth + 'x' + innerHeight + ' dpr=' + devicePixelRatio;
    r.rects = 'body ' + rect('body') + ', #t ' + rect('#t') + ', .xterm ' + rect('.xterm') + ', viewport ' + rect('.xterm-viewport') + ', rows ' + rect('.xterm-rows');
    try {
      r.cols = term.cols; r.rows = term.rows;
      var b = term.buffer.active, lines = [];
      for (var i = 0; i < Math.min(b.length, 8); i++) { var l = b.getLine(i); lines.push(l ? l.translateToString(true) : '?'); }
      r.buffer = lines.join(' | ');
      var rowsEl = document.querySelector('.xterm-rows');
      r.dom = rowsEl ? rowsEl.innerText.slice(0, 200) : 'нет .xterm-rows';
      var s = document.querySelector('.xterm-screen');
      r.screen = s ? (s.offsetWidth + 'x' + s.offsetHeight) : 'нет';
      var c = document.querySelector('canvas');
      r.canvas = c ? (c.width + 'x' + c.height) : 'нет';
      var row = rowsEl && rowsEl.firstElementChild;
      if (row) { var cs = getComputedStyle(row); r.rowStyle = cs.color + ' ' + cs.fontSize + ' h=' + row.offsetHeight + ' ' + cs.visibility; }
      r.err = ((document.getElementById('err') || {}).textContent || '').slice(0, 300);
    } catch (e) { r.exc = String(e); }
    return JSON.stringify(r);
  })()`;
  ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression: expr, returnByValue: true } }));
  const msg = await new Promise(r => ws.addEventListener('message', e => r(JSON.parse(e.data))));
  console.log(msg.result && msg.result.result ? msg.result.result.value : JSON.stringify(msg));
  const out = process.argv[3];
  if (out) {
    ws.send(JSON.stringify({ id: 2, method: 'Page.captureScreenshot', params: { format: 'png' } }));
    const shot = await new Promise(r => ws.addEventListener('message', e => { const m = JSON.parse(e.data); if (m.id === 2) r(m); }));
    if (shot.result && shot.result.data) require('fs').writeFileSync(out, Buffer.from(shot.result.data, 'base64'));
    else console.log('screenshot: ' + JSON.stringify(shot).slice(0, 200));
  }
  ws.close();
})().catch(e => console.log('probe error: ' + e));
