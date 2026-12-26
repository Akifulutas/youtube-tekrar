'use strict';

(() => {
  const MAX_MULTI_VIDEOS = 10;

  const form = document.getElementById('loop-form');
  const appModeSingleBtn = document.getElementById('app-mode-single');
  const appModeMultiBtn = document.getElementById('app-mode-multi');
  const singleSection = document.getElementById('single-section');
  const multiSection = document.getElementById('multi-section');
  const multiList = document.getElementById('multi-list');
  const addVideoBtn = document.getElementById('add-video-btn');

  const dropzone = document.getElementById('file-dropzone');
  const fileInput = document.getElementById('file-input');
  const dropzoneText = document.getElementById('dropzone-text');
  const dropzoneHint = document.getElementById('dropzone-hint');
  const fileMeta = document.getElementById('file-meta');
  const fileNameEl = document.getElementById('file-name');
  const fileDurationEl = document.getElementById('file-duration');

  const modeFullBtn = document.getElementById('mode-full');
  const modeRangeBtn = document.getElementById('mode-range');
  const rangePanel = document.getElementById('range-panel');
  const startInput = document.getElementById('start-input');
  const endInput = document.getElementById('end-input');

  const sliderWrap = document.getElementById('range-slider-wrap');
  const sliderStart = document.getElementById('slider-start');
  const sliderEnd = document.getElementById('slider-end');
  const sliderFill = document.getElementById('slider-fill');

  const repeatLabel = document.getElementById('repeat-label');
  const repeatInput = document.getElementById('repeat-input');
  const repeatMinusBtn = document.getElementById('repeat-minus');
  const repeatPlusBtn = document.getElementById('repeat-plus');
  const totalDurationEl = document.getElementById('total-duration');

  const formatLabel = document.getElementById('format-label');
  const formatMp3Btn = document.getElementById('format-mp3');
  const formatMp4Btn = document.getElementById('format-mp4');

  const downloadBtn = document.getElementById('download-btn');
  const downloadSpinner = document.getElementById('download-spinner');
  const downloadLabel = document.getElementById('download-label');
  const statusMsg = document.getElementById('status-msg');

  const state = {
    appMode: 'single', // 'single' | 'multi'
    mode: 'full',
    format: 'mp3',
    file: null,
    duration: null,
    hasVideo: true,
    busy: false,
    downloaded: false,
    lastBlobUrl: null,
    revokeTimer: null,
    multiItems: [],
  };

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
    if (total < 60) return `${total} sn`;
    if (total < 3600) {
      const m = Math.floor(total / 60);
      return `${m} dk`;
    }
    const hoursFloat = total / 3600;
    const hrStr = hoursFloat
      .toFixed(2)
      .replace(/0+$/, '')
      .replace(/\.$/, '')
      .replace('.', ',');
    return `${hrStr} saat`;
  }

  function formatSize(bytes) {
    if (bytes < 1024 * 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
    if (bytes < 1024 * 1024 * 1024) {
      return `${(bytes / (1024 * 1024)).toFixed(1).replace('.', ',')} MB`;
    }
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2).replace('.', ',')} GB`;
  }

  function sanitizeFilename(origName, repeats, ext) {
    const raw = String(origName || 'kuran')
      .replace(/ı/g, 'i').replace(/İ/g, 'I')
      .replace(/ğ/g, 'g').replace(/Ğ/g, 'G')
      .replace(/ü/g, 'u').replace(/Ü/g, 'U')
      .replace(/ş/g, 's').replace(/Ş/g, 'S')
      .replace(/ö/g, 'o').replace(/Ö/g, 'O')
      .replace(/ç/g, 'c').replace(/Ç/g, 'C');
    const dot = raw.lastIndexOf('.');
    const stem = dot > 0 ? raw.slice(0, dot) : raw;
    const base = stem
      .normalize('NFKD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/[^\w\s-]/g, '')
      .trim()
      .replace(/\s+/g, '-')
      .slice(0, 60) || 'kuran';
    const suffix = repeats > 1 ? `-${repeats}x` : '';
    return `${base}${suffix}.${ext}`;
  }

  function resetDownloadedLabel() {
    if (state.downloaded && !state.busy) {
      state.downloaded = false;
      downloadLabel.textContent = 'İndir';
    }
  }

  function clearStatus() {
    statusMsg.hidden = true;
    statusMsg.classList.remove('is-ready');
    statusMsg.textContent = '';
  }

  function setError(msg) {
    statusMsg.classList.remove('is-ready');
    if (!msg) {
      statusMsg.hidden = true;
      statusMsg.textContent = '';
    } else {
      statusMsg.hidden = false;
      statusMsg.textContent = msg;
    }
  }

  function setReadyFallback(url, filename, sizeBytes) {
    statusMsg.classList.add('is-ready');
    statusMsg.hidden = false;
    statusMsg.textContent = '';

    const prefix = document.createTextNode(`Hazır (${formatSize(sizeBytes)}) · `);
    const link = document.createElement('a');
    link.href = url;
    link.download = filename;
    link.className = 'status-link';
    link.textContent = 'İndirme başlamadıysa tıkla';
    statusMsg.appendChild(prefix);
    statusMsg.appendChild(link);
  }

  function setBusy(busy, label = 'İndir') {
    state.busy = busy;
    downloadBtn.disabled = busy;
    downloadSpinner.hidden = !busy;
    downloadLabel.textContent = label;
  }

  function revokeOldBlobUrl() {
    if (state.revokeTimer) {
      clearTimeout(state.revokeTimer);
      state.revokeTimer = null;
    }
    if (state.lastBlobUrl) {
      URL.revokeObjectURL(state.lastBlobUrl);
      state.lastBlobUrl = null;
    }
  }

  function triggerBlobDownload(blob, filename) {
    revokeOldBlobUrl();
    const url = URL.createObjectURL(blob);
    state.lastBlobUrl = url;

    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    a.style.display = 'none';
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);

    state.revokeTimer = setTimeout(() => {
      if (state.lastBlobUrl === url) {
        URL.revokeObjectURL(url);
        state.lastBlobUrl = null;
      }
    }, 5 * 60 * 1000);

    return url;
  }

  function probeLocalMedia(file) {
    return new Promise((resolve) => {
      const objectUrl = URL.createObjectURL(file);
      const isAudioHint = file.type.startsWith('audio/') || /\.(mp3|m4a|opus|wav|ogg|oga|aac|flac|wma|amr)$/i.test(file.name);
      const el = document.createElement(isAudioHint ? 'audio' : 'video');
      el.preload = 'metadata';
      el.muted = true;

      let done = false;
      const finish = (result) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        el.removeAttribute('src');
        el.load();
        URL.revokeObjectURL(objectUrl);
        resolve(result);
      };

      const timer = setTimeout(() => finish({ duration: null, hasVideo: !isAudioHint }), 6000);
      el.onloadedmetadata = () => {
        const dur = Number.isFinite(el.duration) && el.duration > 0 ? Math.round(el.duration) : null;
        const hasVideo = !isAudioHint && el.videoWidth > 0;
        finish({ duration: dur, hasVideo });
      };
      el.onerror = () => finish({ duration: null, hasVideo: !isAudioHint });
      el.src = objectUrl;
    });
  }

  function syncMp4Availability() {
    let canMp4 = true;
    if (state.appMode === 'single') {
      canMp4 = state.hasVideo;
    } else {
      const withFiles = state.multiItems.filter((it) => it.file);
      if (withFiles.length > 0) {
        canMp4 = withFiles.every((it) => it.hasVideo);
      }
    }
    formatMp4Btn.disabled = !canMp4;
    formatMp4Btn.title = canMp4 ? '' : 'MP4 çıktısı için video dosyası seç';
    if (!canMp4 && state.format === 'mp4') {
      setFormat('mp3');
    }
  }

  function getSingleClipSeconds() {
    if (!state.file) return null;
    if (state.mode === 'full') {
      return state.duration && state.duration > 0 ? state.duration : null;
    }
    const startSec = parseClock(startInput.value);
    const endSec = parseClock(endInput.value);
    if (startSec === null || endSec === null || endSec <= startSec) return null;
    return endSec - startSec;
  }

  function getOnePassSeconds() {
    if (state.appMode === 'single') return getSingleClipSeconds();
    let sum = 0;
    let any = false;
    for (const item of state.multiItems) {
      const sec = item.getClipSeconds();
      if (sec && sec > 0) {
        sum += sec;
        any = true;
      }
    }
    return any && sum > 0 ? sum : null;
  }

  function updateTotalDuration() {
    const clipSec = getOnePassSeconds();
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
    sliderFill.style.left = `${(s / max) * 100}%`;
    sliderFill.style.right = `${100 - (e / max) * 100}%`;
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

  function setAppMode(newMode) {
    if (state.appMode === newMode) return;
    resetDownloadedLabel();
    clearStatus();
    state.appMode = newMode;
    const isMulti = newMode === 'multi';
    appModeSingleBtn.classList.toggle('is-active', !isMulti);
    appModeSingleBtn.setAttribute('aria-checked', String(!isMulti));
    appModeMultiBtn.classList.toggle('is-active', isMulti);
    appModeMultiBtn.setAttribute('aria-checked', String(isMulti));
    singleSection.hidden = isMulti;
    multiSection.hidden = !isMulti;
    repeatLabel.textContent = isMulti ? 'Birleşik kaç tekrar' : '4. Kaç tekrar';
    formatLabel.textContent = isMulti ? 'Format' : '5. Format';

    if (isMulti && state.multiItems.length === 0) {
      const first = createMultiItem();
      createMultiItem();
      if (state.file) first.selectFile(state.file);
    }
    syncMp4Availability();
    updateTotalDuration();
  }

  function refreshMultiLabels() {
    const canRemove = state.multiItems.length > 2;
    state.multiItems.forEach((item, idx) => {
      item.titleEl.textContent = `Video ${idx + 1}`;
      item.removeBtn.hidden = !canRemove;
    });
    addVideoBtn.hidden = state.multiItems.length >= MAX_MULTI_VIDEOS;
  }

  function createMultiItem() {
    const card = document.createElement('div');
    card.className = 'multi-card';
    card.innerHTML = `
      <div class="multi-head">
        <span class="multi-title">Video</span>
        <button type="button" class="multi-remove" aria-label="Videoyu kaldır" hidden>×</button>
      </div>
      <div class="dropzone" tabindex="0" role="button">
        <input type="file" class="file-native">
        <span class="dropzone-text">Dosya seç</span>
        <span class="dropzone-hint"></span>
      </div>
      <div class="meta" hidden>
        <span class="meta-title"></span>
        <span class="meta-duration mono"></span>
      </div>
      <div class="segmented" role="radiogroup">
        <button type="button" class="seg-btn is-active" data-m="full">Tamamı</button>
        <button type="button" class="seg-btn" data-m="range">Dakika aralığı</button>
      </div>
      <div class="range-panel" hidden>
        <div class="range-inputs">
          <div class="sub-field">
            <span class="sub-label">Başlangıç</span>
            <input type="text" class="input mono m-start" value="00:00" placeholder="00:00" autocomplete="off">
          </div>
          <span class="range-sep" aria-hidden="true">–</span>
          <div class="sub-field">
            <span class="sub-label">Bitiş</span>
            <input type="text" class="input mono m-end" placeholder="05:00" autocomplete="off">
          </div>
        </div>
        <div class="slider-wrap" hidden>
          <div class="slider-track"><div class="slider-fill"></div></div>
          <input type="range" class="range-thumb m-s-range" min="0" max="60" value="0" step="1">
          <input type="range" class="range-thumb m-e-range" min="0" max="60" value="60" step="1">
        </div>
      </div>
    `;

    const titleEl = card.querySelector('.multi-title');
    const removeBtn = card.querySelector('.multi-remove');
    const dz = card.querySelector('.dropzone');
    const fi = card.querySelector('.file-native');
    const dzHint = card.querySelector('.dropzone-hint');
    const metaEl = card.querySelector('.meta');
    const nameEl = card.querySelector('.meta-title');
    const durEl = card.querySelector('.meta-duration');
    const btnFull = card.querySelector('[data-m="full"]');
    const btnRange = card.querySelector('[data-m="range"]');
    const rPanel = card.querySelector('.range-panel');
    const sIn = card.querySelector('.m-start');
    const eIn = card.querySelector('.m-end');
    const sWrap = card.querySelector('.slider-wrap');
    const sFill = card.querySelector('.slider-fill');
    const sRange = card.querySelector('.m-s-range');
    const eRange = card.querySelector('.m-e-range');

    const item = {
      el: card,
      titleEl,
      removeBtn,
      file: null,
      duration: null,
      hasVideo: true,
      mode: 'full',
      getClipSeconds() {
        if (!item.file) return null;
        if (item.mode === 'full') return item.duration && item.duration > 0 ? item.duration : null;
        const s = parseClock(sIn.value);
        const e = parseClock(eIn.value);
        return s !== null && e !== null && e > s ? e - s : null;
      },
      getStartSec() { return parseClock(sIn.value); },
      getEndSec() { return parseClock(eIn.value); },
      normalizeRange() {
        if (!item.duration || item.duration <= 1) return;
        const dur = item.duration;
        let s = parseClock(sIn.value);
        let e = parseClock(eIn.value);
        if (s === null || s < 0) s = 0;
        if (s > dur - 1) s = dur - 1;
        if (e === null || e > dur) e = dur;
        if (e <= s) e = Math.min(dur, s + 1);
        sIn.value = formatClock(s);
        eIn.value = formatClock(e);
        sRange.value = String(s);
        eRange.value = String(e);
        updateItemSlider();
        updateTotalDuration();
      },
      async selectFile(file) {
        resetDownloadedLabel();
        clearStatus();
        if (!file || file.size <= 0) return;
        item.file = file;
        dz.classList.add('has-file');
        dzHint.textContent = formatSize(file.size);
        metaEl.hidden = false;
        nameEl.textContent = file.name;
        durEl.textContent = '…';
        const info = await probeLocalMedia(file);
        if (item.file !== file) return;
        item.duration = info.duration;
        item.hasVideo = info.hasVideo;
        if (info.duration) {
          durEl.textContent = formatClock(info.duration);
          sIn.value = formatClock(0);
          eIn.value = formatClock(info.duration);
          sRange.max = String(info.duration);
          eRange.max = String(info.duration);
          sRange.value = '0';
          eRange.value = String(info.duration);
          sWrap.hidden = info.duration <= 1;
          updateItemSlider();
        } else {
          durEl.textContent = '—';
          sWrap.hidden = true;
        }
        syncMp4Availability();
        updateTotalDuration();
      },
    };

    function updateItemSlider() {
      const max = Number(sRange.max) || 1;
      sFill.style.left = `${(Number(sRange.value) / max) * 100}%`;
      sFill.style.right = `${100 - (Number(eRange.value) / max) * 100}%`;
    }

    dz.addEventListener('click', () => { if (!state.busy) fi.click(); });
    fi.addEventListener('change', () => {
      const f = fi.files && fi.files[0];
      if (f) item.selectFile(f);
    });
    ['dragenter', 'dragover'].forEach((evt) => {
      dz.addEventListener(evt, (ev) => { ev.preventDefault(); dz.classList.add('is-dragover'); });
    });
    ['dragleave', 'drop'].forEach((evt) => {
      dz.addEventListener(evt, (ev) => { ev.preventDefault(); dz.classList.remove('is-dragover'); });
    });
    dz.addEventListener('drop', (ev) => {
      const f = ev.dataTransfer && ev.dataTransfer.files && ev.dataTransfer.files[0];
      if (f && !state.busy) item.selectFile(f);
    });

    function setItemMode(m) {
      resetDownloadedLabel();
      item.mode = m;
      const isR = m === 'range';
      btnFull.classList.toggle('is-active', !isR);
      btnRange.classList.toggle('is-active', isR);
      rPanel.hidden = !isR;
      updateTotalDuration();
    }
    btnFull.addEventListener('click', () => setItemMode('full'));
    btnRange.addEventListener('click', () => setItemMode('range'));

    sIn.addEventListener('input', () => {
      resetDownloadedLabel();
      const sec = parseClock(sIn.value);
      if (sec !== null && item.duration && item.duration > 1) {
        const maxS = item.duration - 1;
        const cs = Math.max(0, Math.min(sec, maxS));
        if (sec > maxS) sIn.value = formatClock(cs);
        const ce = Math.max(cs + 1, Math.min(item.duration, Number(eRange.value) || item.duration));
        sRange.value = String(cs);
        eRange.value = String(ce);
        const pe = parseClock(eIn.value);
        if (pe !== null && pe <= cs) eIn.value = formatClock(ce);
        updateItemSlider();
      }
      updateTotalDuration();
    });
    eIn.addEventListener('input', () => {
      resetDownloadedLabel();
      const sec = parseClock(eIn.value);
      if (sec !== null && item.duration && item.duration > 1) {
        const ce = Math.max(1, Math.min(sec, item.duration));
        if (sec > item.duration) eIn.value = formatClock(ce);
        const cs = Math.min(ce - 1, Math.max(0, Number(sRange.value) || 0));
        sRange.value = String(cs);
        eRange.value = String(ce);
        updateItemSlider();
      }
      updateTotalDuration();
    });
    sIn.addEventListener('blur', () => item.normalizeRange());
    eIn.addEventListener('blur', () => item.normalizeRange());

    sRange.addEventListener('input', () => {
      resetDownloadedLabel();
      let s = Number(sRange.value);
      const e = Number(eRange.value);
      if (s >= e) { s = Math.max(0, e - 1); sRange.value = String(s); }
      sIn.value = formatClock(s);
      updateItemSlider();
      updateTotalDuration();
    });
    eRange.addEventListener('input', () => {
      resetDownloadedLabel();
      let e = Number(eRange.value);
      const s = Number(sRange.value);
      if (e <= s) { e = Math.min(Number(eRange.max), s + 1); eRange.value = String(e); }
      eIn.value = formatClock(e);
      updateItemSlider();
      updateTotalDuration();
    });

    removeBtn.addEventListener('click', () => {
      if (state.multiItems.length <= 2) return;
      resetDownloadedLabel();
      state.multiItems = state.multiItems.filter((x) => x !== item);
      card.remove();
      refreshMultiLabels();
      syncMp4Availability();
      updateTotalDuration();
    });

    state.multiItems.push(item);
    multiList.appendChild(card);
    refreshMultiLabels();
    return item;
  }

  function setMode(mode) {
    resetDownloadedLabel();
    state.mode = mode;
    const isRange = mode === 'range';
    modeFullBtn.classList.toggle('is-active', !isRange);
    modeFullBtn.setAttribute('aria-checked', String(!isRange));
    modeRangeBtn.classList.toggle('is-active', isRange);
    modeRangeBtn.setAttribute('aria-checked', String(isRange));
    rangePanel.hidden = !isRange;
    if (isRange && state.duration) {
      syncSlidersToDuration(state.duration);
    }
    updateTotalDuration();
  }

  function setFormat(format) {
    if (format === 'mp4' && formatMp4Btn.disabled) return;
    resetDownloadedLabel();
    state.format = format;
    const isMp3 = format === 'mp3';
    formatMp3Btn.classList.toggle('is-active', isMp3);
    formatMp3Btn.setAttribute('aria-checked', String(isMp3));
    formatMp4Btn.classList.toggle('is-active', !isMp3);
    formatMp4Btn.setAttribute('aria-checked', String(!isMp3));
  }

  async function selectFile(file) {
    resetDownloadedLabel();
    clearStatus();
    if (!file) return;

    if (file.size <= 0) {
      setError('Seçilen dosya boş.');
      return;
    }

    state.file = file;
    dropzone.classList.add('has-file');
    dropzoneText.textContent = 'Teyze burada seç dosyayı';
    dropzoneHint.textContent = formatSize(file.size);

    fileMeta.hidden = false;
    fileNameEl.textContent = file.name;
    fileDurationEl.textContent = '…';

    const info = await probeLocalMedia(file);
    if (state.file !== file) return;

    state.duration = info.duration;
    state.hasVideo = info.hasVideo;
    syncMp4Availability();

    if (info.duration) {
      fileDurationEl.textContent = formatClock(info.duration);
      startInput.value = formatClock(0);
      endInput.value = formatClock(info.duration);
      syncSlidersToDuration(info.duration);
    } else {
      fileDurationEl.textContent = '—';
      sliderWrap.hidden = true;
    }

    updateTotalDuration();
  }

  appModeSingleBtn.addEventListener('click', () => setAppMode('single'));
  appModeMultiBtn.addEventListener('click', () => setAppMode('multi'));
  addVideoBtn.addEventListener('click', () => {
    if (state.multiItems.length < MAX_MULTI_VIDEOS) {
      resetDownloadedLabel();
      createMultiItem();
    }
  });

  dropzone.addEventListener('click', () => {
    if (!state.busy) fileInput.click();
  });

  dropzone.addEventListener('keydown', (ev) => {
    if ((ev.key === 'Enter' || ev.key === ' ') && !state.busy) {
      ev.preventDefault();
      fileInput.click();
    }
  });

  fileInput.addEventListener('change', () => {
    const file = fileInput.files && fileInput.files[0];
    if (file) selectFile(file);
  });

  ['dragenter', 'dragover'].forEach((evt) => {
    dropzone.addEventListener(evt, (ev) => {
      ev.preventDefault();
      dropzone.classList.add('is-dragover');
    });
  });

  ['dragleave', 'drop'].forEach((evt) => {
    dropzone.addEventListener(evt, (ev) => {
      ev.preventDefault();
      dropzone.classList.remove('is-dragover');
    });
  });

  dropzone.addEventListener('drop', (ev) => {
    const file = ev.dataTransfer && ev.dataTransfer.files && ev.dataTransfer.files[0];
    if (file && !state.busy) selectFile(file);
  });

  modeFullBtn.addEventListener('click', () => setMode('full'));
  modeRangeBtn.addEventListener('click', () => setMode('range'));

  formatMp3Btn.addEventListener('click', () => setFormat('mp3'));
  formatMp4Btn.addEventListener('click', () => setFormat('mp4'));

  function normalizeRangeInputs() {
    if (!state.duration || state.duration <= 1) return;
    const dur = state.duration;
    let s = parseClock(startInput.value);
    let e = parseClock(endInput.value);
    if (s === null || s < 0) s = 0;
    if (s > dur - 1) s = dur - 1;
    if (e === null || e > dur) e = dur;
    if (e <= s) e = Math.min(dur, s + 1);
    startInput.value = formatClock(s);
    endInput.value = formatClock(e);
    sliderStart.value = String(s);
    sliderEnd.value = String(e);
    updateSliderVisual();
    updateTotalDuration();
  }

  function updateStepperButtons() {
    const val = parseInt(repeatInput.value, 10) || 1;
    repeatMinusBtn.disabled = val <= 1;
    repeatPlusBtn.disabled = val >= 500;
  }

  function setRepeatValue(val) {
    resetDownloadedLabel();
    const clamped = Math.max(1, Math.min(500, Math.round(val)));
    repeatInput.value = String(clamped);
    updateStepperButtons();
    updateTotalDuration();
  }

  function attachStepper(btn, delta) {
    let holdTimeout = null;
    let holdInterval = null;
    const stop = () => {
      if (holdTimeout) { clearTimeout(holdTimeout); holdTimeout = null; }
      if (holdInterval) { clearInterval(holdInterval); holdInterval = null; }
    };
    const step = () => {
      if (state.busy || btn.disabled) { stop(); return; }
      const cur = parseInt(repeatInput.value, 10) || 1;
      setRepeatValue(cur + delta);
    };
    btn.addEventListener('pointerdown', (ev) => {
      ev.preventDefault();
      step();
      stop();
      holdTimeout = setTimeout(() => {
        holdInterval = setInterval(step, 85);
      }, 420);
    });
    ['pointerup', 'pointerleave', 'pointercancel'].forEach((evt) => {
      btn.addEventListener(evt, stop);
    });
    btn.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter' || ev.key === ' ') {
        ev.preventDefault();
        step();
      }
    });
  }

  startInput.addEventListener('input', () => {
    resetDownloadedLabel();
    const sec = parseClock(startInput.value);
    if (sec !== null && state.duration && state.duration > 1) {
      const maxStart = state.duration - 1;
      const clampedStart = Math.max(0, Math.min(sec, maxStart));
      if (sec > maxStart) startInput.value = formatClock(clampedStart);
      const curEnd = Math.max(clampedStart + 1, Math.min(state.duration, Number(sliderEnd.value) || state.duration));
      sliderStart.value = String(clampedStart);
      sliderEnd.value = String(curEnd);
      const parsedEnd = parseClock(endInput.value);
      if (parsedEnd !== null && parsedEnd <= clampedStart) endInput.value = formatClock(curEnd);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  endInput.addEventListener('input', () => {
    resetDownloadedLabel();
    const sec = parseClock(endInput.value);
    if (sec !== null && state.duration && state.duration > 1) {
      const clampedEnd = Math.max(1, Math.min(sec, state.duration));
      if (sec > state.duration) endInput.value = formatClock(clampedEnd);
      const curStart = Math.min(clampedEnd - 1, Math.max(0, Number(sliderStart.value) || 0));
      sliderStart.value = String(curStart);
      sliderEnd.value = String(clampedEnd);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  startInput.addEventListener('blur', normalizeRangeInputs);
  endInput.addEventListener('blur', normalizeRangeInputs);

  sliderStart.addEventListener('input', () => {
    resetDownloadedLabel();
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
    resetDownloadedLabel();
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

  repeatInput.addEventListener('input', () => {
    resetDownloadedLabel();
    const val = parseInt(repeatInput.value, 10);
    if (Number.isFinite(val) && val > 500) repeatInput.value = '500';
    updateStepperButtons();
    updateTotalDuration();
  });

  repeatInput.addEventListener('blur', () => {
    const val = parseInt(repeatInput.value, 10);
    setRepeatValue(Number.isFinite(val) ? val : 1);
  });

  attachStepper(repeatMinusBtn, -1);
  attachStepper(repeatPlusBtn, 1);
  updateStepperButtons();

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    if (state.busy) return;
    clearStatus();

    const repeats = parseInt(repeatInput.value, 10);
    if (!Number.isInteger(repeats) || repeats < 1 || repeats > 500) {
      setError('Tekrar sayısı 1 ile 500 arasında olmalıdır.');
      repeatInput.focus();
      return;
    }

    if (state.appMode === 'single') {
      if (state.mode === 'range') normalizeRangeInputs();
      if (!state.file) {
        setError('Önce 2. adımdan bir ses veya video dosyası seç.');
        dropzone.focus();
        return;
      }

      let startSec = 0;
      let endSec = null;
      if (state.mode === 'range') {
        startSec = parseClock(startInput.value);
        endSec = parseClock(endInput.value);
        if (startSec === null || endSec === null) {
          setError('Dakika aralığını 00:00 biçiminde gir.');
          return;
        }
        if (endSec <= startSec) {
          setError('Bitiş süresi başlangıç süresinden büyük olmalıdır.');
          return;
        }
        if (state.duration && endSec > state.duration) {
          setError(`Bitiş süresi dosya süresini (${formatClock(state.duration)}) aşamaz.`);
          return;
        }
      }

      setBusy(true, 'Hazırlanıyor…');

      try {
        const file = state.file;
        let outBlob = null;

        if (state.format === 'mp3' && window.MediaMp3 && (await window.MediaMp3.canHandleMp3(file))) {
          outBlob = await window.MediaMp3.processMp3(file, {
            mode: state.mode,
            startSec,
            endSec,
            repeats,
            onProgress: (pct) => {
              if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
            },
          });
        }

        if (!outBlob && state.format === 'mp4' && window.MediaMp4 && (await window.MediaMp4.canHandleMp4(file))) {
          outBlob = await window.MediaMp4.processMp4(file, {
            mode: state.mode,
            startSec,
            endSec,
            repeats,
            onProgress: (pct) => {
              if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
            },
          });
        }

        if (!outBlob) {
          if (!window.MediaFfmpeg) {
            throw new Error('Dönüştürücü modülü yüklenemedi. Sayfayı yenileyip tekrar dene.');
          }
          outBlob = await window.MediaFfmpeg.processWithFfmpeg(file, {
            mode: state.mode,
            startSec,
            endSec,
            repeats,
            format: state.format,
            durationSec: state.duration,
            onStage: (text) => setBusy(true, text),
            onProgress: (pct) => {
              if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
            },
          });
        }

        const filename = sanitizeFilename(file.name, repeats, state.format);
        const url = triggerBlobDownload(outBlob, filename);
        setReadyFallback(url, filename, outBlob.size);
        state.downloaded = true;
        setBusy(false, 'İndirildi');
      } catch (err) {
        state.downloaded = false;
        setBusy(false, 'İndir');
        setError((err && err.message) ? err.message : 'Dosya hazırlanamadı. Lütfen tekrar dene.');
      }
      return;
    }

    // Multi-video merge & loop
    const itemsPayload = [];
    for (let i = 0; i < state.multiItems.length; i++) {
      const it = state.multiItems[i];
      if (it.mode === 'range') it.normalizeRange();
      if (!it.file) {
        setError(`Video ${i + 1} için bir dosya seç.`);
        return;
      }
      let startSec = 0;
      let endSec = null;
      if (it.mode === 'range') {
        startSec = it.getStartSec();
        endSec = it.getEndSec();
        if (startSec === null || endSec === null) {
          setError(`Video ${i + 1} dakika aralığını 00:00 biçiminde gir.`);
          return;
        }
        if (endSec <= startSec) {
          setError(`Video ${i + 1} bitiş süresi başlangıçtan büyük olmalıdır.`);
          return;
        }
        if (it.duration && endSec > it.duration) {
          setError(`Video ${i + 1} bitiş süresi dosya süresini (${formatClock(it.duration)}) aşamaz.`);
          return;
        }
      }
      itemsPayload.push({
        file: it.file,
        mode: it.mode,
        startSec,
        endSec,
        durationSec: it.duration,
      });
    }

    setBusy(true, 'Hazırlanıyor…');

    try {
      if (!window.MediaFfmpeg || !window.MediaFfmpeg.processMultipleWithFfmpeg) {
        throw new Error('Birleştirme motoru yüklenemedi. Sayfayı yenileyip tekrar dene.');
      }
      const outBlob = await window.MediaFfmpeg.processMultipleWithFfmpeg(itemsPayload, {
        repeats,
        format: state.format,
        onStage: (text) => setBusy(true, text),
        onProgress: (pct) => {
          if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
        },
      });
      const firstName = itemsPayload[0].file.name.replace(/\.[^.]+$/, '');
      const filename = sanitizeFilename(`${firstName}-ve-${itemsPayload.length - 1}-video`, repeats, state.format);
      const url = triggerBlobDownload(outBlob, filename);
      setReadyFallback(url, filename, outBlob.size);
      state.downloaded = true;
      setBusy(false, 'İndirildi');
    } catch (err) {
      state.downloaded = false;
      setBusy(false, 'İndir');
      setError((err && err.message) ? err.message : 'Videolar birleştirilemedi. Lütfen tekrar dene.');
    }
  });

  updateTotalDuration();
})();
