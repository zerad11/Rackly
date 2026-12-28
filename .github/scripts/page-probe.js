// Осмотр всех страниц WebView приложения через DevTools: адрес, текст, флаги
const port = process.argv[2] || 9334;
const run = process.argv[3]; // необязательное выражение, выполняется на странице перед осмотром
(async () => {
  const list = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
  for (const page of list) {
    const ws = new WebSocket(page.webSocketDebuggerUrl);
    await new Promise(r => ws.addEventListener('open', r));
    if (run) {
      ws.send(JSON.stringify({ id: 9, method: 'Runtime.evaluate', params: { expression: run, userGesture: true } }));
      await new Promise(r => ws.addEventListener('message', function h(e) { if (JSON.parse(e.data).id === 9) { ws.removeEventListener('message', h); r(); } }));
    }
    const expr = "JSON.stringify({href: location.href.slice(0,80), dl: !!window.__racklyDl, bridge: typeof RacklyDl, " +
      "text: (document.body ? document.body.innerText : '').slice(0,120), w: innerWidth, h: innerHeight, y: scrollY})";
    ws.send(JSON.stringify({ id: 1, method: 'Runtime.evaluate', params: { expression: expr, returnByValue: true } }));
    const msg = await new Promise(r => ws.addEventListener('message', e => r(JSON.parse(e.data))));
    console.log('page ' + page.type + ' ' + (page.url || '').slice(0, 60) + ' => ' + (msg.result && msg.result.result ? msg.result.result.value : JSON.stringify(msg).slice(0, 200)));
    ws.close();
  }
  if (!list.length) console.log('нет страниц');
})().catch(e => console.log('probe error: ' + e));
