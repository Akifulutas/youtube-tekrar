'use strict';

const express = require('express');
const fs = require('fs');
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

app.get('/apk/Yaseminin-Kuran-Tekrarlayicisi.apk', (req, res) => {
  const apkPath = path.join(PUBLIC_DIR, 'apk', 'Yaseminin-Kuran-Tekrarlayicisi-arm64.apk');
  if (!fs.existsSync(apkPath)) {
    return res.status(404).send('APK bulunamadı.');
  }
  res.status(200);
  res.setHeader('Content-Type', 'application/vnd.android.package-archive');
  res.setHeader('Content-Disposition', 'attachment; filename="Yaseminin-Kuran-Tekrarlayicisi.apk"');
  res.setHeader('Cache-Control', 'no-store');
  if (req.method === 'HEAD') {
    return res.end();
  }
  // Stream with chunked transfer encoding (no Content-Length) so Cloud Run supports >32 MiB responses
  res.flushHeaders();
  const stream = fs.createReadStream(apkPath, { highWaterMark: 256 * 1024 });
  stream.on('error', () => {
    if (!res.headersSent) res.status(500).end();
    else res.end();
  });
  res.on('close', () => stream.destroy());
  stream.pipe(res);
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
