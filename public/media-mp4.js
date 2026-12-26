'use strict';

(() => {
  const MAX_MOOV_BYTES = 48 * 1024 * 1024; // 48 MiB safety ceiling for metadata atom

  async function readSlice(blob, start, end) {
    const slice = blob.slice(start, end);
    if (typeof slice.arrayBuffer === 'function') {
      return new Uint8Array(await slice.arrayBuffer());
    }
    return new Uint8Array(await new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(reader.result);
      reader.onerror = () => reject(new Error('Dosya okunamadı.'));
      reader.readAsArrayBuffer(slice);
    }));
  }

  function readFourCC(bytes, offset) {
    return String.fromCharCode(
      bytes[offset],
      bytes[offset + 1],
      bytes[offset + 2],
      bytes[offset + 3]
    );
  }

  function readU64(dv, offset) {
    const hi = dv.getUint32(offset, false);
    const lo = dv.getUint32(offset + 4, false);
    return hi * 4294967296 + lo;
  }

  function writeU64(dv, offset, value) {
    const hi = Math.floor(value / 4294967296);
    const lo = value >>> 0;
    dv.setUint32(offset, hi >>> 0, false);
    dv.setUint32(offset + 4, lo, false);
  }

  function concatUint8(arrays) {
    let total = 0;
    for (let i = 0; i < arrays.length; i++) total += arrays[i].byteLength;
    const out = new Uint8Array(total);
    let pos = 0;
    for (let i = 0; i < arrays.length; i++) {
      out.set(arrays[i], pos);
      pos += arrays[i].byteLength;
    }
    return out;
  }

  function makeBox(type, payloadArrays) {
    const payloads = Array.isArray(payloadArrays) ? payloadArrays : [payloadArrays];
    let payloadLen = 0;
    for (let i = 0; i < payloads.length; i++) payloadLen += payloads[i].byteLength;
    const size = 8 + payloadLen;
    const out = new Uint8Array(size);
    const dv = new DataView(out.buffer);
    dv.setUint32(0, size >>> 0, false);
    out[4] = type.charCodeAt(0);
    out[5] = type.charCodeAt(1);
    out[6] = type.charCodeAt(2);
    out[7] = type.charCodeAt(3);
    let pos = 8;
    for (let i = 0; i < payloads.length; i++) {
      out.set(payloads[i], pos);
      pos += payloads[i].byteLength;
    }
    return out;
  }

  function makeFullBox(type, version, flags, payloadArrays) {
    const hdr = new Uint8Array(4);
    hdr[0] = version & 0xff;
    hdr[1] = (flags >>> 16) & 0xff;
    hdr[2] = (flags >>> 8) & 0xff;
    hdr[3] = flags & 0xff;
    const payloads = Array.isArray(payloadArrays) ? [hdr, ...payloadArrays] : [hdr, payloadArrays];
    return makeBox(type, payloads);
  }

  function iterChildBoxes(bytes, start, end) {
    const boxes = [];
    const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    let pos = start;
    while (pos + 8 <= end) {
      let size = dv.getUint32(pos, false);
      const type = readFourCC(bytes, pos + 4);
      let headerSize = 8;
      if (size === 1) {
        if (pos + 16 > end) break;
        size = readU64(dv, pos + 8);
        headerSize = 16;
      } else if (size === 0) {
        size = end - pos;
      }
      if (size < headerSize || pos + size > end) break;
      boxes.push({
        type,
        start: pos,
        dataStart: pos + headerSize,
        end: pos + size,
        size,
      });
      pos += size;
    }
    return boxes;
  }

  function findChild(boxes, type) {
    for (let i = 0; i < boxes.length; i++) {
      if (boxes[i].type === type) return boxes[i];
    }
    return null;
  }

  async function scanTopLevelBoxes(blob) {
    const boxes = [];
    let pos = 0;
    const fileSize = blob.size;
    let safety = 0;

    while (pos + 8 <= fileSize && safety < 1024) {
      safety += 1;
      const hdr = await readSlice(blob, pos, Math.min(fileSize, pos + 16));
      if (hdr.length < 8) break;
      const dv = new DataView(hdr.buffer, hdr.byteOffset, hdr.byteLength);
      let size = dv.getUint32(0, false);
      const type = readFourCC(hdr, 4);
      let headerSize = 8;
      if (size === 1) {
        if (hdr.length < 16) break;
        size = readU64(dv, 8);
        headerSize = 16;
      } else if (size === 0) {
        size = fileSize - pos;
      }
      if (size < headerSize || pos + size > fileSize) break;
      boxes.push({
        type,
        start: pos,
        dataStart: pos + headerSize,
        end: pos + size,
        size,
      });
      pos += size;
    }

    return boxes;
  }

  async function canHandleMp4(blob) {
    if (!blob || blob.size < 64) return false;
    try {
      const top = await scanTopLevelBoxes(blob);
      const ftyp = findChild(top, 'ftyp');
      const moov = findChild(top, 'moov');
      const mdat = findChild(top, 'mdat');
      const moof = findChild(top, 'moof');
      if (!ftyp || !moov || !mdat || moof) return false;
      if (moov.size > MAX_MOOV_BYTES) return false;
      return true;
    } catch {
      return false;
    }
  }

  function parseTrack(moovBytes, trakBox) {
    const dv = new DataView(moovBytes.buffer, moovBytes.byteOffset, moovBytes.byteLength);
    const trakChildren = iterChildBoxes(moovBytes, trakBox.dataStart, trakBox.end);
    const tkhd = findChild(trakChildren, 'tkhd');
    const mdia = findChild(trakChildren, 'mdia');
    if (!tkhd || !mdia) return null;

    const mdiaChildren = iterChildBoxes(moovBytes, mdia.dataStart, mdia.end);
    const mdhd = findChild(mdiaChildren, 'mdhd');
    const hdlr = findChild(mdiaChildren, 'hdlr');
    const minf = findChild(mdiaChildren, 'minf');
    if (!mdhd || !hdlr || !minf) return null;

    const handlerType = readFourCC(moovBytes, hdlr.dataStart + 8);
    if (handlerType !== 'vide' && handlerType !== 'soun') return null;

    const minfChildren = iterChildBoxes(moovBytes, minf.dataStart, minf.end);
    const stbl = findChild(minfChildren, 'stbl');
    if (!stbl) return null;

    const vmhd = findChild(minfChildren, 'vmhd');
    const smhd = findChild(minfChildren, 'smhd');
    const dinf = findChild(minfChildren, 'dinf');

    const stblChildren = iterChildBoxes(moovBytes, stbl.dataStart, stbl.end);
    const stsd = findChild(stblChildren, 'stsd');
    const stts = findChild(stblChildren, 'stts');
    const ctts = findChild(stblChildren, 'ctts');
    const stsc = findChild(stblChildren, 'stsc');
    const stsz = findChild(stblChildren, 'stsz');
    const stco = findChild(stblChildren, 'stco');
    const co64 = findChild(stblChildren, 'co64');
    const stss = findChild(stblChildren, 'stss');

    if (!stsd || !stts || !stsc || !stsz || (!stco && !co64)) return null;

    // Parse tkhd
    const tkhdVer = moovBytes[tkhd.dataStart];
    const tkhdFlags =
      (moovBytes[tkhd.dataStart + 1] << 16) |
      (moovBytes[tkhd.dataStart + 2] << 8) |
      moovBytes[tkhd.dataStart + 3];
    let tkhdOff = tkhd.dataStart + 4;
    let trackId;
    if (tkhdVer === 1) {
      tkhdOff += 16; // creation + modification
      trackId = dv.getUint32(tkhdOff, false);
      tkhdOff += 4 + 4 + 8; // trackId + reserved + duration
    } else {
      tkhdOff += 8;
      trackId = dv.getUint32(tkhdOff, false);
      tkhdOff += 4 + 4 + 4;
    }
    // remaining 60 bytes: reserved(8), layer(2), altGroup(2), volume(2), reserved(2), matrix(36), width(4), height(4)
    const tkhdTail = moovBytes.slice(tkhdOff, tkhdOff + 60);

    // Parse mdhd
    const mdhdVer = moovBytes[mdhd.dataStart];
    let mdhdOff = mdhd.dataStart + 4;
    let timescale;
    let mdhdLang;
    if (mdhdVer === 1) {
      mdhdOff += 16;
      timescale = dv.getUint32(mdhdOff, false);
      mdhdOff += 4 + 8;
      mdhdLang = dv.getUint16(mdhdOff, false);
    } else {
      mdhdOff += 8;
      timescale = dv.getUint32(mdhdOff, false);
      mdhdOff += 4 + 4;
      mdhdLang = dv.getUint16(mdhdOff, false);
    }
    if (!timescale) return null;

    // Parse stsz (sample count and sizes)
    const stszSampleSize = dv.getUint32(stsz.dataStart + 4, false);
    const sampleCount = dv.getUint32(stsz.dataStart + 8, false);
    if (sampleCount === 0) return null;

    const sizes = new Uint32Array(sampleCount);
    if (stszSampleSize > 0) {
      sizes.fill(stszSampleSize);
    } else {
      let off = stsz.dataStart + 12;
      for (let i = 0; i < sampleCount; i++) {
        sizes[i] = dv.getUint32(off, false);
        off += 4;
      }
    }

    // Parse chunk offsets (stco or co64)
    let chunkOffsets;
    if (co64) {
      const count = dv.getUint32(co64.dataStart + 4, false);
      chunkOffsets = new Float64Array(count);
      let off = co64.dataStart + 8;
      for (let i = 0; i < count; i++) {
        chunkOffsets[i] = readU64(dv, off);
        off += 8;
      }
    } else {
      const count = dv.getUint32(stco.dataStart + 4, false);
      chunkOffsets = new Float64Array(count);
      let off = stco.dataStart + 8;
      for (let i = 0; i < count; i++) {
        chunkOffsets[i] = dv.getUint32(off, false);
        off += 4;
      }
    }

    // Parse stsc -> expand sample offsets and sample->chunk index
    const stscCount = dv.getUint32(stsc.dataStart + 4, false);
    const stscFirst = new Uint32Array(stscCount);
    const stscSpc = new Uint32Array(stscCount);
    let stscOff = stsc.dataStart + 8;
    for (let i = 0; i < stscCount; i++) {
      stscFirst[i] = dv.getUint32(stscOff, false);
      stscSpc[i] = dv.getUint32(stscOff + 4, false);
      stscOff += 12;
    }

    const offsets = new Float64Array(sampleCount);
    let sampleIdx = 0;
    for (let entry = 0; entry < stscCount && sampleIdx < sampleCount; entry++) {
      const firstChunk = stscFirst[entry];
      const nextFirstChunk = entry + 1 < stscCount ? stscFirst[entry + 1] : chunkOffsets.length + 1;
      const spc = stscSpc[entry];
      for (let chunkNum = firstChunk; chunkNum < nextFirstChunk && sampleIdx < sampleCount; chunkNum++) {
        if (chunkNum < 1 || chunkNum > chunkOffsets.length) return null;
        let byteOff = chunkOffsets[chunkNum - 1];
        for (let k = 0; k < spc && sampleIdx < sampleCount; k++) {
          offsets[sampleIdx] = byteOff;
          byteOff += sizes[sampleIdx];
          sampleIdx += 1;
        }
      }
    }
    if (sampleIdx !== sampleCount) return null;

    // Parse stts -> sample durations + cumulative DTS
    const sttsCount = dv.getUint32(stts.dataStart + 4, false);
    const durations = new Uint32Array(sampleCount);
    const dts = new Float64Array(sampleCount);
    let dtsAcc = 0;
    let sIdx = 0;
    let sttsOff = stts.dataStart + 8;
    for (let i = 0; i < sttsCount && sIdx < sampleCount; i++) {
      const cnt = dv.getUint32(sttsOff, false);
      const delta = dv.getUint32(sttsOff + 4, false);
      sttsOff += 8;
      for (let k = 0; k < cnt && sIdx < sampleCount; k++) {
        durations[sIdx] = delta;
        dts[sIdx] = dtsAcc;
        dtsAcc += delta;
        sIdx += 1;
      }
    }

    // Parse optional ctts
    let cttsVersion = 0;
    let cttsValues = null;
    if (ctts) {
      cttsVersion = moovBytes[ctts.dataStart];
      const cttsCount = dv.getUint32(ctts.dataStart + 4, false);
      cttsValues = new Int32Array(sampleCount);
      let cIdx = 0;
      let cOff = ctts.dataStart + 8;
      for (let i = 0; i < cttsCount && cIdx < sampleCount; i++) {
        const cnt = dv.getUint32(cOff, false);
        const val = cttsVersion === 1 ? dv.getInt32(cOff + 4, false) : dv.getUint32(cOff + 4, false);
        cOff += 8;
        for (let k = 0; k < cnt && cIdx < sampleCount; k++) {
          cttsValues[cIdx] = val;
          cIdx += 1;
        }
      }
    }

    // Parse optional stss (1-based sync sample indices)
    let syncSamples = null;
    if (stss) {
      const stssCount = dv.getUint32(stss.dataStart + 4, false);
      syncSamples = new Uint32Array(stssCount);
      let ssOff = stss.dataStart + 8;
      for (let i = 0; i < stssCount; i++) {
        syncSamples[i] = dv.getUint32(ssOff, false) - 1; // store 0-based
        ssOff += 4;
      }
    }

    return {
      handlerType,
      trackId,
      tkhdFlags: tkhdFlags || 3,
      tkhdTail,
      timescale,
      mdhdLang,
      hdlrRaw: moovBytes.slice(hdlr.start, hdlr.end),
      mediaHeaderRaw: (vmhd || smhd) ? moovBytes.slice((vmhd || smhd).start, (vmhd || smhd).end) : null,
      dinfRaw: dinf ? moovBytes.slice(dinf.start, dinf.end) : null,
      stsdRaw: moovBytes.slice(stsd.start, stsd.end),
      sampleCount,
      sizes,
      offsets,
      durations,
      dts,
      totalDuration: dtsAcc,
      cttsVersion,
      cttsValues,
      syncSamples,
    };
  }

  function buildSttsBox(durations, start, end, repeats) {
    const runsCount = [];
    const runsDelta = [];
    for (let r = 0; r < repeats; r++) {
      for (let i = start; i < end; i++) {
        const d = durations[i];
        const last = runsDelta.length - 1;
        if (last >= 0 && runsDelta[last] === d) {
          runsCount[last] += 1;
        } else {
          runsCount.push(1);
          runsDelta.push(d);
        }
      }
    }
    const body = new Uint8Array(4 + runsCount.length * 8);
    const dv = new DataView(body.buffer);
    dv.setUint32(0, runsCount.length >>> 0, false);
    let off = 4;
    for (let i = 0; i < runsCount.length; i++) {
      dv.setUint32(off, runsCount[i] >>> 0, false);
      dv.setUint32(off + 4, runsDelta[i] >>> 0, false);
      off += 8;
    }
    return makeFullBox('stts', 0, 0, body);
  }

  function buildCttsBox(cttsValues, cttsVersion, start, end, repeats) {
    const runsCount = [];
    const runsVal = [];
    let hasNegative = false;
    for (let r = 0; r < repeats; r++) {
      for (let i = start; i < end; i++) {
        const v = cttsValues[i];
        if (v < 0) hasNegative = true;
        const last = runsVal.length - 1;
        if (last >= 0 && runsVal[last] === v) {
          runsCount[last] += 1;
        } else {
          runsCount.push(1);
          runsVal.push(v);
        }
      }
    }
    const ver = hasNegative ? 1 : cttsVersion;
    const body = new Uint8Array(4 + runsCount.length * 8);
    const dv = new DataView(body.buffer);
    dv.setUint32(0, runsCount.length >>> 0, false);
    let off = 4;
    for (let i = 0; i < runsCount.length; i++) {
      dv.setUint32(off, runsCount[i] >>> 0, false);
      if (ver === 1) {
        dv.setInt32(off + 4, runsVal[i], false);
      } else {
        dv.setUint32(off + 4, runsVal[i] >>> 0, false);
      }
      off += 8;
    }
    return makeFullBox('ctts', ver, 0, body);
  }

  function buildStszBox(sizes, start, end, repeats) {
    const clipLen = end - start;
    const totalSamples = clipLen * repeats;
    const firstSize = sizes[start];
    let uniform = true;
    for (let i = start + 1; i < end; i++) {
      if (sizes[i] !== firstSize) {
        uniform = false;
        break;
      }
    }
    if (uniform) {
      const body = new Uint8Array(8);
      const dv = new DataView(body.buffer);
      dv.setUint32(0, firstSize >>> 0, false);
      dv.setUint32(4, totalSamples >>> 0, false);
      return makeFullBox('stsz', 0, 0, body);
    }

    const body = new Uint8Array(8 + totalSamples * 4);
    const dv = new DataView(body.buffer);
    dv.setUint32(0, 0, false);
    dv.setUint32(4, totalSamples >>> 0, false);
    let off = 8;
    for (let r = 0; r < repeats; r++) {
      for (let i = start; i < end; i++) {
        dv.setUint32(off, sizes[i] >>> 0, false);
        off += 4;
      }
    }
    return makeFullBox('stsz', 0, 0, body);
  }

  function buildStssBox(syncSamples, start, end, repeats) {
    if (!syncSamples) return null;
    const clipSyncs = [];
    for (let i = 0; i < syncSamples.length; i++) {
      const idx = syncSamples[i];
      if (idx >= start && idx < end) {
        clipSyncs.push(idx - start);
      }
    }
    if (clipSyncs.length === 0) return null;

    const clipLen = end - start;
    const totalSyncs = clipSyncs.length * repeats;
    const body = new Uint8Array(4 + totalSyncs * 4);
    const dv = new DataView(body.buffer);
    dv.setUint32(0, totalSyncs >>> 0, false);
    let off = 4;
    for (let r = 0; r < repeats; r++) {
      const base = r * clipLen + 1; // 1-based sample number
      for (let i = 0; i < clipSyncs.length; i++) {
        dv.setUint32(off, (base + clipSyncs[i]) >>> 0, false);
        off += 4;
      }
    }
    return makeFullBox('stss', 0, 0, body);
  }

  function groupContiguousChunks(offsets, sizes, start, end) {
    // Group adjacent samples in the same byte run into chunks to keep stsc & co64 compact
    const chunkRelOffsets = [];
    const chunkSampleCounts = [];
    let i = start;
    while (i < end) {
      const runStart = offsets[i];
      let expectedNext = runStart + sizes[i];
      let count = 1;
      i += 1;
      while (i < end && offsets[i] === expectedNext) {
        expectedNext += sizes[i];
        count += 1;
        i += 1;
      }
      chunkRelOffsets.push(runStart);
      chunkSampleCounts.push(count);
    }
    return { chunkRelOffsets, chunkSampleCounts };
  }

  function buildStscAndOffsets(chunkInfo, minByte, clipSpanLen, repeats, mdatDataStart, use64Offsets) {
    const { chunkRelOffsets, chunkSampleCounts } = chunkInfo;
    const chunksPerClip = chunkRelOffsets.length;
    const totalChunks = chunksPerClip * repeats;

    // Build run-length compressed stsc
    const stscFirst = [];
    const stscSpc = [];
    let chunkNum = 1;
    for (let r = 0; r < repeats; r++) {
      for (let c = 0; c < chunksPerClip; c++) {
        const spc = chunkSampleCounts[c];
        if (stscSpc.length === 0 || stscSpc[stscSpc.length - 1] !== spc) {
          stscFirst.push(chunkNum);
          stscSpc.push(spc);
        }
        chunkNum += 1;
      }
    }

    const stscBody = new Uint8Array(4 + stscFirst.length * 12);
    const stscDv = new DataView(stscBody.buffer);
    stscDv.setUint32(0, stscFirst.length >>> 0, false);
    let sOff = 4;
    for (let i = 0; i < stscFirst.length; i++) {
      stscDv.setUint32(sOff, stscFirst[i] >>> 0, false);
      stscDv.setUint32(sOff + 4, stscSpc[i] >>> 0, false);
      stscDv.setUint32(sOff + 8, 1, false); // sample_description_index
      sOff += 12;
    }
    const stscBox = makeFullBox('stsc', 0, 0, stscBody);

    let offsetBox;
    if (use64Offsets) {
      const coBody = new Uint8Array(4 + totalChunks * 8);
      const coDv = new DataView(coBody.buffer);
      coDv.setUint32(0, totalChunks >>> 0, false);
      let cOff = 4;
      for (let r = 0; r < repeats; r++) {
        const baseShift = mdatDataStart + r * clipSpanLen - minByte;
        for (let c = 0; c < chunksPerClip; c++) {
          writeU64(coDv, cOff, baseShift + chunkRelOffsets[c]);
          cOff += 8;
        }
      }
      offsetBox = makeFullBox('co64', 0, 0, coBody);
    } else {
      const coBody = new Uint8Array(4 + totalChunks * 4);
      const coDv = new DataView(coBody.buffer);
      coDv.setUint32(0, totalChunks >>> 0, false);
      let cOff = 4;
      for (let r = 0; r < repeats; r++) {
        const baseShift = mdatDataStart + r * clipSpanLen - minByte;
        for (let c = 0; c < chunksPerClip; c++) {
          coDv.setUint32(cOff, (baseShift + chunkRelOffsets[c]) >>> 0, false);
          cOff += 4;
        }
      }
      offsetBox = makeFullBox('stco', 0, 0, coBody);
    }

    return { stscBox, offsetBox };
  }

  function buildMvhdBox(timescale, duration, nextTrackId) {
    const use64 = duration > 0x7fffffff;
    const body = new Uint8Array(use64 ? 108 : 96);
    const dv = new DataView(body.buffer);
    let off = 0;
    if (use64) {
      off += 16; // creation + modification
      dv.setUint32(off, timescale >>> 0, false); off += 4;
      writeU64(dv, off, Math.round(duration)); off += 8;
    } else {
      off += 8;
      dv.setUint32(off, timescale >>> 0, false); off += 4;
      dv.setUint32(off, Math.round(duration) >>> 0, false); off += 4;
    }
    dv.setUint32(off, 0x00010000, false); off += 4; // rate = 1.0
    dv.setUint16(off, 0x0100, false); off += 2;     // volume = 1.0
    off += 10; // reserved
    // unity matrix
    dv.setUint32(off, 0x00010000, false);
    dv.setUint32(off + 16, 0x00010000, false);
    dv.setUint32(off + 32, 0x40000000, false);
    off += 36;
    off += 24; // pre_defined
    dv.setUint32(off, nextTrackId >>> 0, false);
    return makeFullBox('mvhd', use64 ? 1 : 0, 0, body);
  }

  function buildTkhdBox(track, movieDuration) {
    const use64 = movieDuration > 0x7fffffff;
    const headLen = use64 ? 32 : 20;
    const body = new Uint8Array(headLen + 60);
    const dv = new DataView(body.buffer);
    let off = 0;
    if (use64) {
      off += 16;
      dv.setUint32(off, track.trackId >>> 0, false); off += 4;
      off += 4;
      writeU64(dv, off, Math.round(movieDuration)); off += 8;
    } else {
      off += 8;
      dv.setUint32(off, track.trackId >>> 0, false); off += 4;
      off += 4;
      dv.setUint32(off, Math.round(movieDuration) >>> 0, false); off += 4;
    }
    body.set(track.tkhdTail, off);
    return makeFullBox('tkhd', use64 ? 1 : 0, track.tkhdFlags, body);
  }

  function buildMdhdBox(track, trackDuration) {
    const use64 = trackDuration > 0x7fffffff;
    const body = new Uint8Array(use64 ? 32 : 20);
    const dv = new DataView(body.buffer);
    let off = 0;
    if (use64) {
      off += 16;
      dv.setUint32(off, track.timescale >>> 0, false); off += 4;
      writeU64(dv, off, Math.round(trackDuration)); off += 8;
    } else {
      off += 8;
      dv.setUint32(off, track.timescale >>> 0, false); off += 4;
      dv.setUint32(off, Math.round(trackDuration) >>> 0, false); off += 4;
    }
    dv.setUint16(off, track.mdhdLang || 0x55c4, false);
    return makeFullBox('mdhd', use64 ? 1 : 0, 0, body);
  }

  function defaultDinf() {
    const url = makeFullBox('url ', 0, 1, new Uint8Array(0));
    const drefBody = new Uint8Array(4 + url.length);
    new DataView(drefBody.buffer).setUint32(0, 1, false);
    drefBody.set(url, 4);
    const dref = makeFullBox('dref', 0, 0, drefBody);
    return makeBox('dinf', dref);
  }

  function defaultMediaHeader(handlerType) {
    if (handlerType === 'vide') {
      return makeFullBox('vmhd', 0, 1, new Uint8Array(8));
    }
    return makeFullBox('smhd', 0, 0, new Uint8Array(4));
  }

  function findRangeIndices(track, startSec, endSec, snapToKeyframe) {
    const startTs = startSec * track.timescale;
    const endTs = endSec * track.timescale;

    let startIdx = 0;
    if (snapToKeyframe && track.syncSamples && track.syncSamples.length > 0) {
      // Last keyframe at or before startSec
      let best = track.syncSamples[0];
      for (let i = 0; i < track.syncSamples.length; i++) {
        const idx = track.syncSamples[i];
        if (idx < track.sampleCount && track.dts[idx] <= startTs + 1) {
          best = idx;
        } else {
          break;
        }
      }
      startIdx = best;
    } else {
      for (let i = 0; i < track.sampleCount; i++) {
        if (track.dts[i] + track.durations[i] > startTs) {
          startIdx = i;
          break;
        }
      }
    }

    let endIdx = track.sampleCount;
    for (let i = startIdx + 1; i < track.sampleCount; i++) {
      if (track.dts[i] >= endTs) {
        endIdx = i;
        break;
      }
    }
    if (endIdx <= startIdx) {
      endIdx = Math.min(track.sampleCount, startIdx + 1);
    }

    const actualStartSec = track.dts[startIdx] / track.timescale;
    const lastIdx = endIdx - 1;
    const actualEndSec = (track.dts[lastIdx] + track.durations[lastIdx]) / track.timescale;
    return { startIdx, endIdx, actualStartSec, actualEndSec };
  }

  async function processMp4(blob, options = {}) {
    const {
      mode = 'full',
      startSec = 0,
      endSec = null,
      repeats = 1,
      onProgress = null,
    } = options;

    if (onProgress) onProgress(5);
    const top = await scanTopLevelBoxes(blob);
    const ftypBox = findChild(top, 'ftyp');
    const moovBox = findChild(top, 'moov');
    const mdatBox = findChild(top, 'mdat');
    const moofBox = findChild(top, 'moof');
    if (!ftypBox || !moovBox || !mdatBox || moofBox || moovBox.size > MAX_MOOV_BYTES) {
      return null;
    }

    const ftypBytes = await readSlice(blob, ftypBox.start, ftypBox.end);
    const moovBytes = await readSlice(blob, moovBox.start, moovBox.end);
    const moovChildren = iterChildBoxes(moovBytes, moovBox.dataStart - moovBox.start, moovBytes.length);

    if (findChild(moovChildren, 'mvex')) return null; // fragmented MP4 -> let FFmpeg handle

    const mvhdBox = findChild(moovChildren, 'mvhd');
    if (!mvhdBox) return null;
    const moovDv = new DataView(moovBytes.buffer, moovBytes.byteOffset, moovBytes.byteLength);
    const mvhdVer = moovBytes[mvhdBox.dataStart];
    const movieTimescale = moovDv.getUint32(mvhdBox.dataStart + (mvhdVer === 1 ? 20 : 12), false) || 1000;

    const tracks = [];
    for (let i = 0; i < moovChildren.length; i++) {
      if (moovChildren[i].type === 'trak') {
        const parsed = parseTrack(moovBytes, moovChildren[i]);
        if (parsed) tracks.push(parsed);
      }
    }

    const videoTrack = tracks.find((t) => t.handlerType === 'vide') || null;
    const audioTrack = tracks.find((t) => t.handlerType === 'soun') || null;
    if (!videoTrack) return null; // MP4 output requires a video track

    const activeTracks = audioTrack ? [videoTrack, audioTrack] : [videoTrack];
    const isRange = mode === 'range' && Number.isFinite(endSec) && endSec > startSec;

    if (onProgress) onProgress(30);

    const ranges = new Map();
    if (!isRange) {
      for (const tr of activeTracks) {
        ranges.set(tr, { startIdx: 0, endIdx: tr.sampleCount });
      }
    } else {
      const vRange = findRangeIndices(videoTrack, startSec, endSec, true);
      ranges.set(videoTrack, vRange);
      if (audioTrack) {
        const aRange = findRangeIndices(audioTrack, vRange.actualStartSec, vRange.actualEndSec, false);
        ranges.set(audioTrack, aRange);
      }
    }

    // Compute tight byte span covering all kept samples across active tracks
    let minByte = Infinity;
    let maxByte = 0;
    let usefulSampleBytes = 0;
    for (const tr of activeTracks) {
      const { startIdx, endIdx } = ranges.get(tr);
      for (let i = startIdx; i < endIdx; i++) {
        const off = tr.offsets[i];
        const sz = tr.sizes[i];
        if (off < minByte) minByte = off;
        if (off + sz > maxByte) maxByte = off + sz;
        usefulSampleBytes += sz;
      }
    }

    if (!Number.isFinite(minByte) || maxByte <= minByte || maxByte > blob.size) {
      return null;
    }

    const clipSpanLen = maxByte - minByte;
    // If file isn't interleaved (huge wasted gap between tracks), fall back to FFmpeg remux
    if (clipSpanLen > usefulSampleBytes * 2.2 + 4 * 1024 * 1024) {
      return null;
    }

    if (onProgress) onProgress(55);

    const totalMdatPayload = clipSpanLen * repeats;
    const mdatHeaderLen = totalMdatPayload + 8 > 0xffffffff ? 16 : 8;
    const estFileSize = ftypBytes.byteLength + moovBytes.byteLength * Math.min(repeats, 4) + mdatHeaderLen + totalMdatPayload;
    const use64Offsets = estFileSize > 0x7fffffff;

    // Precompute per-track static boxes and chunk groups
    const trackBuildInfo = activeTracks.map((tr) => {
      const { startIdx, endIdx } = ranges.get(tr);
      let clipDur = 0;
      for (let i = startIdx; i < endIdx; i++) clipDur += tr.durations[i];
      const totalTrackDur = clipDur * repeats;
      const movieDur = Math.round((totalTrackDur / tr.timescale) * movieTimescale);
      const chunkInfo = groupContiguousChunks(tr.offsets, tr.sizes, startIdx, endIdx);
      const sttsBox = buildSttsBox(tr.durations, startIdx, endIdx, repeats);
      const cttsBox = tr.cttsValues ? buildCttsBox(tr.cttsValues, tr.cttsVersion, startIdx, endIdx, repeats) : null;
      const stszBox = buildStszBox(tr.sizes, startIdx, endIdx, repeats);
      const stssBox = buildStssBox(tr.syncSamples, startIdx, endIdx, repeats);
      return {
        track: tr,
        totalTrackDur,
        movieDur,
        chunkInfo,
        sttsBox,
        cttsBox,
        stszBox,
        stssBox,
      };
    });

    const maxMovieDuration = Math.max(...trackBuildInfo.map((t) => t.movieDur));
    const maxTrackId = Math.max(...activeTracks.map((t) => t.trackId));
    const mvhdOut = buildMvhdBox(movieTimescale, maxMovieDuration, maxTrackId + 1);

    function assembleMoov(mdatDataStart) {
      const trakBoxes = trackBuildInfo.map((info) => {
        const tr = info.track;
        const { stscBox, offsetBox } = buildStscAndOffsets(
          info.chunkInfo,
          minByte,
          clipSpanLen,
          repeats,
          mdatDataStart,
          use64Offsets
        );
        const stblParts = [tr.stsdRaw, info.sttsBox];
        if (info.cttsBox) stblParts.push(info.cttsBox);
        if (info.stssBox) stblParts.push(info.stssBox);
        stblParts.push(stscBox, info.stszBox, offsetBox);
        const stblBox = makeBox('stbl', stblParts);

        const minfBox = makeBox('minf', [
          tr.mediaHeaderRaw || defaultMediaHeader(tr.handlerType),
          tr.dinfRaw || defaultDinf(),
          stblBox,
        ]);

        const mdiaBox = makeBox('mdia', [
          buildMdhdBox(tr, info.totalTrackDur),
          tr.hdlrRaw,
          minfBox,
        ]);

        return makeBox('trak', [buildTkhdBox(tr, info.movieDur), mdiaBox]);
      });

      return makeBox('moov', [mvhdOut, ...trakBoxes]);
    }

    // Pass 1: measure exact moov length
    const dummyMoov = assembleMoov(0);
    const actualMdatDataStart = ftypBytes.byteLength + dummyMoov.byteLength + mdatHeaderLen;

    // Pass 2: write exact offsets
    const finalMoov = assembleMoov(actualMdatDataStart);
    if (finalMoov.byteLength !== dummyMoov.byteLength) {
      return null;
    }

    const mdatHeader = new Uint8Array(mdatHeaderLen);
    const mdatDv = new DataView(mdatHeader.buffer);
    if (mdatHeaderLen === 16) {
      mdatDv.setUint32(0, 1, false);
      mdatHeader[4] = 0x6d; mdatHeader[5] = 0x64; mdatHeader[6] = 0x61; mdatHeader[7] = 0x74;
      writeU64(mdatDv, 8, totalMdatPayload + 16);
    } else {
      mdatDv.setUint32(0, (totalMdatPayload + 8) >>> 0, false);
      mdatHeader[4] = 0x6d; mdatHeader[5] = 0x64; mdatHeader[6] = 0x61; mdatHeader[7] = 0x74;
    }

    if (onProgress) onProgress(95);

    const clipSlice = blob.slice(minByte, maxByte);
    const parts = [ftypBytes, finalMoov, mdatHeader];
    for (let r = 0; r < repeats; r++) {
      parts.push(clipSlice);
    }

    if (onProgress) onProgress(100);
    return new Blob(parts, { type: 'video/mp4' });
  }

  const api = { canHandleMp4, processMp4 };
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    window.MediaMp4 = api;
  }
})();
