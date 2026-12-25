'use strict';

(() => {
  const form = document.getElementById('loop-form');
  const urlInput = document.getElementById('url-input');
  const videoMeta = document.getElementById('video-meta');
  const videoTitle = document.getElementById('video-title');
  const videoDurationEl = document.getElementById('video-duration');

  const modeFullBtn = document.getElementById('mode-full');
  const modeRangeBtn = document.getElementById('mode-range');
  const rangePanel = document.getElementById('range-panel');
  const startInput = document.getElementById('start-input');
  const endInput = document.getElementById('end-input');

  const sliderWrap = document.getElementById('range-slider-wrap');
  const sliderStart = document.getElementById('slider-start');
  const sliderEnd = document.getElementById('slider-end');
  const sliderFill = document.getElementById('slider-fill');

  const repeatInput = document.getElementById('repeat-input');
  const totalDurationEl = document.getElementById('total-duration');

  const formatMp3Btn = document.getElementById('format-mp3');
  const formatMp4Btn = document.getElementById('format-mp4');

  const downloadBtn = document.getElementById('download-btn');
  const downloadSpinner = document.getElementById('download-spinner');
  const downloadLabel = document.getElementById('download-label');
  const statusMsg = document.getElementById('status-msg');

  const state = {
    mode: 'full',
    format: 'mp3',
    videoId: null,
    videoDuration: null,
    busy: false,
    infoTimer: null,
    infoAbort: null,
  };

  function extractYouTubeId(raw) {
    if (!raw) return null;
    const trimmed = raw.trim();
    if (/^[A-Za-z0-9_-]{11}$/.test(trimmed)) return trimmed;
    let u;
    try {
      u = new URL(trimmed);
    } catch {
      try {
        u = new URL(`https://${trimmed}`);
      } catch {
        return null;
      }
    }
    const host = u.hostname.toLowerCase().replace(/^www\./, '');
    let id = null;
    if (host === 'youtu.be') {
      id = u.pathname.split('/').filter(Boolean)[0] || null;
    } else if (host === 'youtube.com' || host === 'm.youtube.com' || host === 'music.youtube.com') {
      if (u.pathname === '/watch') {
        id = u.searchParams.get('v');
      } else {
        const parts = u.pathname.split('/').filter(Boolean);
        if (parts.length >= 2 && ['shorts', 'embed', 'live', 'v'].includes(parts[0])) {
          id = parts[1];
        }
      }
    }
    return id && /^[A-Za-z0-9_-]{11}$/.test(id) ? id : null;
  }

  function formatClock(totalSeconds) {
    const s = Math.max(0, Math.floor(totalSeconds));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const r = s % 60;
    if (h > 0) {
      return `${h}:${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
    }
    return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
  }

  function parseClock(text) {
    if (typeof text !== 'string') return null;
    const clean = text.trim();
    if (!clean) return null;
    if (/^\d+$/.test(clean)) {
      // Plain number treated as minutes for convenience when user types e.g. "5"
      return parseInt(clean, 10) * 60;
    }
    const parts = clean.split(':').map((p) => p.trim());
    if (parts.length < 2 || parts.length > 3) return null;
    if (parts.some((p) => !/^\d+$/.test(p))) return null;
    const nums = parts.map((p) => parseInt(p, 10));
    if (nums.length === 2) {
      const [m, s] = nums;
      if (s >= 60) return null;
      return m * 60 + s;
    }
    const [h, m, s] = nums;
    if (m >= 60 || s >= 60) return null;
    return h * 3600 + m * 60 + s;
  }

  function formatTotalDuration(totalSeconds) {
    if (!Number.isFinite(totalSeconds) || totalSeconds <= 0) return null;
    const total = Math.round(totalSeconds);
    const hoursFloat = total / 3600;
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = total % 60;

    if (total < 60) {
      return `${s} sn`;
    }
    if (h === 0) {
      const hrStr = hoursFloat.toFixed(2).replace('.', ',');
      return s > 0 ? `${m} dk ${s} sn · ${hrStr} saat` : `${m} dk · ${hrStr} saat`;
    }
    if (m === 0 && s === 0) {
      return `${h} saat`;
    }
    if (s === 0) {
      return `${h} saat ${m} dk`;
    }
    return `${h} sa ${m} dk ${s} sn`;
  }

  function setStatus(msg) {
    if (!msg) {
      statusMsg.hidden = true;
      statusMsg.textContent = '';
    } else {
      statusMsg.hidden = false;
      statusMsg.textContent = msg;
    }
  }

  function setBusy(busy, label = 'İndir') {
    state.busy = busy;
    downloadBtn.disabled = busy;
    downloadSpinner.hidden = !busy;
    downloadLabel.textContent = label;
  }

  function getClipSeconds() {
    if (state.mode === 'full') {
      return state.videoDuration && state.videoDuration > 0 ? state.videoDuration : null;
    }
    const startSec = parseClock(startInput.value);
    const endSec = parseClock(endInput.value);
    if (startSec === null || endSec === null || endSec <= startSec) return null;
    return endSec - startSec;
  }

  function updateTotalDuration() {
    const clipSec = getClipSeconds();
    const repeats = parseInt(repeatInput.value, 10);
    if (!clipSec || !Number.isInteger(repeats) || repeats < 1) {
      totalDurationEl.textContent = '—';
      totalDurationEl.classList.add('is-empty');
      return;
    }
    const formatted = formatTotalDuration(clipSec * repeats);
    if (!formatted) {
      totalDurationEl.textContent = '—';
      totalDurationEl.classList.add('is-empty');
      return;
    }
    totalDurationEl.textContent = formatted;
    totalDurationEl.classList.remove('is-empty');
  }

  function updateSliderVisual() {
    const max = Number(sliderStart.max) || 1;
    const s = Number(sliderStart.value);
    const e = Number(sliderEnd.value);
    const leftPct = (s / max) * 100;
    const rightPct = 100 - (e / max) * 100;
    sliderFill.style.left = `${leftPct}%`;
    sliderFill.style.right = `${rightPct}%`;
  }

  function syncSlidersToDuration(duration) {
    if (!duration || duration <= 1) {
      sliderWrap.hidden = true;
      return;
    }
    sliderStart.max = String(duration);
    sliderEnd.max = String(duration);

    let s = parseClock(startInput.value);
    let e = parseClock(endInput.value);
    if (s === null || s < 0 || s >= duration) s = 0;
    if (e === null || e <= s || e > duration) e = duration;

    sliderStart.value = String(s);
    sliderEnd.value = String(e);
    startInput.value = formatClock(s);
    endInput.value = formatClock(e);
    sliderWrap.hidden = false;
    updateSliderVisual();
  }

  function setMode(mode) {
    state.mode = mode;
    const isRange = mode === 'range';
    modeFullBtn.classList.toggle('is-active', !isRange);
    modeFullBtn.setAttribute('aria-checked', String(!isRange));
    modeRangeBtn.classList.toggle('is-active', isRange);
    modeRangeBtn.setAttribute('aria-checked', String(isRange));
    rangePanel.hidden = !isRange;
    if (isRange && state.videoDuration) {
      syncSlidersToDuration(state.videoDuration);
    }
    updateTotalDuration();
  }

  function setFormat(format) {
    state.format = format;
    const isMp3 = format === 'mp3';
    formatMp3Btn.classList.toggle('is-active', isMp3);
    formatMp3Btn.setAttribute('aria-checked', String(isMp3));
    formatMp4Btn.classList.toggle('is-active', !isMp3);
    formatMp4Btn.setAttribute('aria-checked', String(!isMp3));
  }

  let ytApiPromise = null;
  function loadYouTubeIframeApi() {
    if (window.YT && window.YT.Player) return Promise.resolve(window.YT);
    if (ytApiPromise) return ytApiPromise;
    ytApiPromise = new Promise((resolve, reject) => {
      const prev = window.onYouTubeIframeAPIReady;
      window.onYouTubeIframeAPIReady = () => {
        if (typeof prev === 'function') prev();
        resolve(window.YT);
      };
      const script = document.createElement('script');
      script.src = 'https://www.youtube.com/iframe_api';
      script.async = true;
      script.onerror = () => reject(new Error('YT API load failed'));
      document.head.appendChild(script);
      setTimeout(() => reject(new Error('YT API timeout')), 8000);
    });
    return ytApiPromise;
  }

  async function fetchDurationInBrowser(videoId) {
    const YT = await loadYouTubeIframeApi();
    return new Promise((resolve) => {
      const holder = document.createElement('div');
      holder.style.cssText = 'position:fixed;width:1px;height:1px;opacity:0;pointer-events:none;left:-9999px;top:0;';
      const target = document.createElement('div');
      holder.appendChild(target);
      document.body.appendChild(holder);

      let settled = false;
      let player = null;
      const done = (result) => {
        if (settled) return;
        settled = true;
        clearTimeout(timeout);
        try { if (player && player.destroy) player.destroy(); } catch { /* ignore */ }
        holder.remove();
        resolve(result);
      };

      const timeout = setTimeout(() => done(null), 8000);

      player = new YT.Player(target, {
        width: '1',
        height: '1',
        videoId,
        playerVars: { autoplay: 0, controls: 0, modestbranding: 1 },
        events: {
          onReady: (ev) => {
            const dur = Math.round(Number(ev.target.getDuration()) || 0);
            const vdata = ev.target.getVideoData ? ev.target.getVideoData() : null;
            if (dur > 0) {
              done({ duration: dur, title: vdata && vdata.title ? vdata.title : null });
            } else {
              setTimeout(() => {
                const dur2 = Math.round(Number(ev.target.getDuration()) || 0);
                done(dur2 > 0 ? { duration: dur2, title: vdata && vdata.title ? vdata.title : null } : null);
              }, 700);
            }
          },
          onError: () => done(null),
        },
      });
    });
  }

  async function lookupVideoInfo(url, videoId) {
    if (state.infoAbort) state.infoAbort.abort();
    const abort = new AbortController();
    state.infoAbort = abort;

    videoMeta.hidden = false;
    videoTitle.textContent = 'Süre alınıyor…';
    videoDurationEl.textContent = '…';

    try {
      const res = await fetch(`/api/info?url=${encodeURIComponent(url)}`, {
        signal: abort.signal,
      });
      const data = await res.json().catch(() => ({}));
      if (state.videoId !== videoId) return;

      let title = data && data.title ? data.title : null;
      let duration = data && data.duration ? Number(data.duration) : null;

      if (!duration) {
        const browserInfo = await fetchDurationInBrowser(videoId).catch(() => null);
        if (state.videoId !== videoId) return;
        if (browserInfo && browserInfo.duration) {
          duration = browserInfo.duration;
          if (!title && browserInfo.title) title = browserInfo.title;
        }
      }

      if (!duration && !title) {
        throw new Error(data.error || 'Video bilgisi alınamadı.');
      }

      state.videoDuration = duration;
      videoTitle.textContent = title || `YouTube (${videoId})`;
      videoDurationEl.textContent = duration ? formatClock(duration) : '—';
      videoMeta.hidden = false;

      if (duration) {
        startInput.value = formatClock(0);
        endInput.value = formatClock(duration);
        syncSlidersToDuration(duration);
      } else {
        sliderWrap.hidden = true;
      }
      setStatus('');
      updateTotalDuration();
    } catch (err) {
      if (err.name === 'AbortError') return;
      state.videoDuration = null;
      videoMeta.hidden = true;
      sliderWrap.hidden = true;
      updateTotalDuration();
    }
  }

  function handleUrlChange() {
    setStatus('');
    const raw = urlInput.value.trim();
    const id = extractYouTubeId(raw);

    if (state.infoTimer) clearTimeout(state.infoTimer);

    if (!id) {
      state.videoId = null;
      state.videoDuration = null;
      videoMeta.hidden = true;
      sliderWrap.hidden = true;
      updateTotalDuration();
      return;
    }

    if (id === state.videoId && state.videoDuration) {
      return;
    }

    state.videoId = id;
    state.videoDuration = null;
    updateTotalDuration();

    state.infoTimer = setTimeout(() => {
      lookupVideoInfo(raw, id);
    }, 280);
  }

  urlInput.addEventListener('input', handleUrlChange);
  urlInput.addEventListener('paste', () => {
    setTimeout(handleUrlChange, 0);
  });

  modeFullBtn.addEventListener('click', () => setMode('full'));
  modeRangeBtn.addEventListener('click', () => setMode('range'));

  formatMp3Btn.addEventListener('click', () => setFormat('mp3'));
  formatMp4Btn.addEventListener('click', () => setFormat('mp4'));

  startInput.addEventListener('input', () => {
    const sec = parseClock(startInput.value);
    if (sec !== null && state.videoDuration) {
      const clamped = Math.max(0, Math.min(sec, Number(sliderEnd.value) - 1));
      sliderStart.value = String(clamped);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  endInput.addEventListener('input', () => {
    const sec = parseClock(endInput.value);
    if (sec !== null && state.videoDuration) {
      const clamped = Math.min(state.videoDuration, Math.max(sec, Number(sliderStart.value) + 1));
      sliderEnd.value = String(clamped);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  sliderStart.addEventListener('input', () => {
    let s = Number(sliderStart.value);
    const e = Number(sliderEnd.value);
    if (s >= e) {
      s = Math.max(0, e - 1);
      sliderStart.value = String(s);
    }
    startInput.value = formatClock(s);
    updateSliderVisual();
    updateTotalDuration();
  });

  sliderEnd.addEventListener('input', () => {
    let e = Number(sliderEnd.value);
    const s = Number(sliderStart.value);
    if (e <= s) {
      e = Math.min(Number(sliderEnd.max), s + 1);
      sliderEnd.value = String(e);
    }
    endInput.value = formatClock(e);
    updateSliderVisual();
    updateTotalDuration();
  });

  repeatInput.addEventListener('input', updateTotalDuration);

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    if (state.busy) return;
    setStatus('');

    const rawUrl = urlInput.value.trim();
    const id = extractYouTubeId(rawUrl);
    if (!id) {
      setStatus('Geçerli bir YouTube bağlantısı gir.');
      urlInput.focus();
      return;
    }

    const repeats = parseInt(repeatInput.value, 10);
    if (!Number.isInteger(repeats) || repeats < 1 || repeats > 500) {
      setStatus('Tekrar sayısı 1 ile 500 arasında olmalıdır.');
      repeatInput.focus();
      return;
    }

    const payload = {
      url: rawUrl,
      mode: state.mode,
      repeats,
      format: state.format,
    };

    if (state.mode === 'range') {
      const startSec = parseClock(startInput.value);
      const endSec = parseClock(endInput.value);
      if (startSec === null || endSec === null) {
        setStatus('Dakika aralığını 00:00 biçiminde gir.');
        return;
      }
      if (endSec <= startSec) {
        setStatus('Bitiş süresi başlangıç süresinden büyük olmalıdır.');
        return;
      }
      if (state.videoDuration && endSec > state.videoDuration) {
        setStatus(`Bitiş süresi video süresini (${formatClock(state.videoDuration)}) aşamaz.`);
        return;
      }
      payload.start = startSec;
      payload.end = endSec;
    }

    setBusy(true, 'Hazırlanıyor…');

    try {
      const res = await fetch('/api/prepare', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        throw new Error(data.error || 'İndirme hazırlanamadı.');
      }

      setBusy(true, 'İndiriliyor…');

      const link = document.createElement('a');
      link.href = `/api/file/${encodeURIComponent(data.jobId)}`;
      link.download = data.filename || `youtube.${state.format}`;
      document.body.appendChild(link);
      link.click();
      link.remove();

      setTimeout(() => {
        setBusy(false, 'İndir');
      }, 1200);
    } catch (err) {
      setBusy(false, 'İndir');
      setStatus(err.message || 'Bir hata oluştu.');
    }
  });

  updateTotalDuration();
})();
