'use strict';

const express = require('express');
const path = require('path');

const app = express();
const PORT = parseInt(process.env.PORT || '8080', 10);
const HOST = process.env.K_SERVICE ? '0.0.0.0' : '127.0.0.1';
const PUBLIC_DIR = path.join(__dirname, 'public');

// Long-term immutable cache for self-hosted FFmpeg.wasm assets
app.use('/vendor/ffmpeg', express.static(path.join(PUBLIC_DIR, 'vendor', 'ffmpeg'), {
  immutable: true,
  maxAge: '365d',
  setHeaders(res, filePath) {
    if (filePath.endsWith('.wasm')) {
      res.setHeader('Content-Type', 'application/wasm');
    }
  },
}));

// Always revalidate HTML/JS/CSS so users immediately get updates
app.use(express.static(PUBLIC_DIR, {
  etag: true,
  setHeaders(res, filePath) {
    if (filePath.endsWith('.html') || filePath.endsWith('.js') || filePath.endsWith('.css')) {
      res.setHeader('Cache-Control', 'no-cache');
    }
  },
}));

app.get('/apk/Yaseminin-Kuran-Tekrarlayicisi.apk', (_req, res) => {
  const apkPath = path.join(PUBLIC_DIR, 'apk', 'Yaseminin-Kuran-Tekrarlayicisi-arm64.apk');
  res.setHeader('Content-Type', 'application/vnd.android.package-archive');
  res.setHeader('Content-Disposition', 'attachment; filename="Yaseminin-Kuran-Tekrarlayicisi.apk"');
  res.setHeader('Cache-Control', 'public, max-age=3600');
  res.sendFile(apkPath, { cacheControl: false }, (err) => {
    if (err && !res.headersSent) {
      res.status(err.statusCode || 404).send('APK bulunamadı.');
    }
  });
});

app.get('/health', (_req, res) => {
  res.json({ ok: true });
});

app.get(['/favicon.ico', '/apple-touch-icon.png', '/apple-touch-icon-precomposed.png'], (_req, res) => {
  res.status(204).end();
});

app.listen(PORT, HOST, () => {
  console.log(`Server listening on http://localhost:${PORT}`);
});
