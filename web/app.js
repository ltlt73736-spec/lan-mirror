/**
 * lan-mirror 浏览器客户端
 *
 * 三个连接：
 *   /info     拿设备名和分辨率
 *   /video    收 H.264（首帧带 SPS/PPS），交给 WebCodecs 硬解
 *   /control  发归一化坐标的控制事件
 */
(() => {
  'use strict';

  const $ = (id) => document.getElementById(id);

  const els = {
    host: $('host'),
    connect: $('connect'),
    status: $('status'),
    meta: $('meta'),
    canvas: $('screen'),
    hint: $('hint'),
    fps: $('fps'),
  };

  const ctx = els.canvas.getContext('2d', { alpha: false });

  let videoWs = null;
  let controlWs = null;
  let decoder = null;
  let connected = false;

  let ts = 0;
  let frameCount = 0;
  let fpsMark = performance.now();

  let dragging = false;
  let movePending = null;
  let rafPending = false;

  /** config 还没到时先存住第一个关键帧，configure 完立刻补解 */
  let pendingKey = null;

  // ---------- UI ----------

  function setStatus(text, kind) {
    els.status.textContent = text;
    els.status.className = kind || '';
  }

  // ---------- 连接 ----------

  async function connect() {
    const host = els.host.value.trim()
      .replace(/^https?:\/\//, '')
      .replace(/\/.*$/, '');

    if (!host) {
      setStatus('先填手机 IP', 'err');
      return;
    }
    if (!('VideoDecoder' in window)) {
      setStatus('此浏览器不支持 WebCodecs，换 Chrome/Edge 110+', 'err');
      return;
    }

    disconnect();
    els.connect.disabled = true;
    setStatus('连接中…', 'warn');
    localStorage.setItem('lanmirror.host', host);

    try {
      const info = await fetchInfo(host);
      els.meta.textContent = `${info.device} · ${info.width}×${info.height}`;
      els.hint.style.display = 'none';

      openVideo(host);
      openControl(host);

      connected = true;
      setStatus('已连接', 'ok');
      els.connect.textContent = '断开';
      els.connect.disabled = false;
      els.connect.onclick = () => disconnect();
    } catch (e) {
      setStatus('连不上：' + (e.message || e), 'err');
      els.connect.disabled = false;
    }
  }

  function fetchInfo(host) {
    return new Promise((resolve, reject) => {
      let done = false;
      const timer = setTimeout(() => {
        if (done) return;
        done = true;
        try { ws.close(); } catch (_) {}
        reject(new Error('超时'));
      }, 5000);

      const ws = new WebSocket(`ws://${host}:27184/info`);

      ws.onmessage = (e) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        try {
          resolve(JSON.parse(e.data));
        } catch (err) {
          reject(err);
        }
        try { ws.close(); } catch (_) {}
      };

      ws.onerror = () => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        reject(new Error('握手失败，检查手机是否已开始投屏'));
      };
    });
  }

  function openVideo(host) {
    videoWs = new WebSocket(`ws://${host}:27184/video`);
    videoWs.binaryType = 'arraybuffer';

    videoWs.onmessage = (e) => onPacket(e.data);
    videoWs.onclose = () => {
      if (connected) setStatus('视频连接已断开', 'warn');
    };
    videoWs.onerror = () => setStatus('视频连接出错', 'err');
  }

  function openControl(host) {
    controlWs = new WebSocket(`ws://${host}:27184/control`);
    controlWs.binaryType = 'arraybuffer';
    controlWs.onopen = () => setStatus('已连接 · 可控', 'ok');
    controlWs.onclose = () => {
      if (connected) setStatus('控制连接已断开', 'warn');
    };
  }

  function disconnect() {
    connected = false;
    dragging = false;

    if (videoWs) { try { videoWs.close(); } catch (_) {} videoWs = null; }
    if (controlWs) { try { controlWs.close(); } catch (_) {} controlWs = null; }
    if (decoder) { try { decoder.close(); } catch (_) {} decoder = null; }

    pendingKey = null;
    els.meta.textContent = '';
    els.fps.textContent = '';
    els.hint.style.display = '';
    els.connect.textContent = '连接';
    els.connect.onclick = connect;
    els.connect.disabled = false;
    setStatus('未连接');
  }

  // ---------- 视频 ----------

  function onPacket(buf) {
    if (!buf || buf.byteLength < 5) return;

    const dv = new DataView(buf);
    const len = dv.getUint32(0);
    const flag = dv.getUint8(4);
    if (5 + len > dv.byteLength) return;

    const payload = new Uint8Array(buf, 5, len);

    if (flag === 0) {
      setupDecoder(payload);
      return;
    }

    if (!decoder || decoder.state !== 'configured') {
      if (flag === 1) pendingKey = payload.slice();
      return;
    }

    feed(flag, payload);
  }

  /**
   * payload 是 AVCC：[4B len][SPS][4B len][PPS]
   * WebCodecs 要的是 AVCDecoderConfigurationRecord，得按 avcC 的字段排一次，
   * 直接把 SPS/PPS 拼起来喂进去会报 EncodingError。
   */
  function setupDecoder(avcc) {
    const sps = readNal(avcc, 0);
    if (sps.length < 4) return;
    const pps = readNal(avcc, 4 + sps.length);
    if (!pps.length) return;

    const codec = 'avc1.' + hex2(sps[1]) + hex2(sps[2]) + hex2(sps[3]);
    const description = buildAvcC(sps, pps);

    if (decoder) { try { decoder.close(); } catch (_) {} }

    decoder = new VideoDecoder({
      output: (frame) => {
        const w = frame.displayWidth;
        const h = frame.displayHeight;
        if (els.canvas.width !== w || els.canvas.height !== h) {
          els.canvas.width = w;
          els.canvas.height = h;
        }
        ctx.drawImage(frame, 0, 0, w, h);
        frame.close();
        bumpFps();
      },
      error: (e) => setStatus('解码错误：' + e.message, 'err'),
    });

    try {
      decoder.configure({
        codec,
        description,
        optimizeForLatency: true,
      });
    } catch (e) {
      setStatus('解码器初始化失败：' + e.message, 'err');
      return;
    }

    if (pendingKey) {
      feed(1, pendingKey);
      pendingKey = null;
    }
  }

  function feed(flag, payload) {
    if (!decoder || decoder.state !== 'configured') return;
    // 解码排队超过 10 帧说明吃不下，直接丢，宁可少帧也不要延迟越积越大
    if (decoder.decodeQueueSize > 10) return;

    ts += 1000;
    try {
      decoder.decode(new EncodedVideoChunk({
        type: flag === 1 ? 'key' : 'delta',
        timestamp: ts,
        data: payload,
      }));
    } catch (_) {
      // 丢参考帧的情况，等下一个 I 帧自己恢复
    }
  }

  function readNal(buf, off) {
    if (off + 4 > buf.length) return new Uint8Array(0);
    const len = ((buf[off] << 24) | (buf[off + 1] << 16) | (buf[off + 2] << 8) | buf[off + 3]) >>> 0;
    if (off + 4 + len > buf.length) return new Uint8Array(0);
    return buf.subarray(off + 4, off + 4 + len);
  }

  function buildAvcC(sps, pps) {
    const out = new Uint8Array(11 + sps.length + pps.length);
    let i = 0;
    out[i++] = 1;            // configurationVersion
    out[i++] = sps[1];       // AVCProfileIndication
    out[i++] = sps[2];       // profile_compatibility
    out[i++] = sps[3];       // AVCLevelIndication
    out[i++] = 0xFF;         // reserved(6) + lengthSizeMinusOne = 3
    out[i++] = 0xE1;         // reserved(3) + numOfSequenceParameterSets = 1
    out[i++] = (sps.length >> 8) & 0xFF;
    out[i++] = sps.length & 0xFF;
    out.set(sps, i); i += sps.length;
    out[i++] = 1;            // numOfPictureParameterSets
    out[i++] = (pps.length >> 8) & 0xFF;
    out[i++] = pps.length & 0xFF;
    out.set(pps, i);
    return out;
  }

  function hex2(v) {
    return v.toString(16).padStart(2, '0').toUpperCase();
  }

  function bumpFps() {
    frameCount++;
    const now = performance.now();
    if (now - fpsMark >= 1000) {
      els.fps.textContent = `${Math.round(frameCount * 1000 / (now - fpsMark))} fps`;
      frameCount = 0;
      fpsMark = now;
    }
  }

  // ---------- 输入 ----------

  function toNorm(e) {
    const r = els.canvas.getBoundingClientRect();
    let x = (e.clientX - r.left) / r.width;
    let y = (e.clientY - r.top) / r.height;
    x = Math.min(1, Math.max(0, x));
    y = Math.min(1, Math.max(0, y));
    return { x: Math.round(x * 65535), y: Math.round(y * 65535) };
  }

  function send(bytes) {
    if (controlWs && controlWs.readyState === WebSocket.OPEN) {
      controlWs.send(bytes);
    }
  }

  function sendBtn(type, button, p) {
    const b = new Uint8Array(6);
    b[0] = type;
    b[1] = button;
    b[2] = p.x >> 8; b[3] = p.x & 0xFF;
    b[4] = p.y >> 8; b[5] = p.y & 0xFF;
    send(b);
  }

  function sendSimple(type) {
    send(new Uint8Array([type]));
  }

  function queueMove(p) {
    movePending = p;
    if (rafPending) return;
    rafPending = true;
    requestAnimationFrame(() => {
      rafPending = false;
      if (!movePending) return;
      const b = new Uint8Array(5);
      b[0] = 0x01;
      b[1] = movePending.x >> 8; b[2] = movePending.x & 0xFF;
      b[3] = movePending.y >> 8; b[4] = movePending.y & 0xFF;
      send(b);
      movePending = null;
    });
  }

  function bindInput() {
    const c = els.canvas;

    c.addEventListener('contextmenu', (e) => e.preventDefault());

    c.addEventListener('mousedown', (e) => {
      e.preventDefault();
      const p = toNorm(e);
      if (e.button === 2) { sendBtn(0x02, 2, p); return; }
      if (e.button === 1) { sendSimple(0x07); return; }
      dragging = true;
      sendBtn(0x02, 0, p);
    });

    c.addEventListener('mousemove', (e) => {
      if (!dragging) return;
      queueMove(toNorm(e));
    });

    window.addEventListener('mouseup', (e) => {
      if (!dragging) return;
      dragging = false;
      sendBtn(0x03, 0, toNorm(e));
    });

    c.addEventListener('wheel', (e) => {
      e.preventDefault();
      const p = toNorm(e);
      const b = new Uint8Array(6);
      b[0] = 0x04;
      b[1] = e.deltaY < 0 ? 1 : -1;
      b[2] = p.x >> 8; b[3] = p.x & 0xFF;
      b[4] = p.y >> 8; b[5] = p.y & 0xFF;
      send(b);
    }, { passive: false });

    window.addEventListener('keydown', (e) => {
      if (e.key === 'Escape') { sendSimple(0x06); e.preventDefault(); }
      else if (e.key === 'Home') { sendSimple(0x07); e.preventDefault(); }
    });
  }

  // ---------- 启动 ----------

  bindInput();

  const saved = localStorage.getItem('lanmirror.host');
  if (saved) els.host.value = saved;

  els.connect.onclick = connect;
  els.host.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') connect();
  });
})();
