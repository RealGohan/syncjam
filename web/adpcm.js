const INDEX_TABLE = new Int8Array([
  -1, -1, -1, -1, 2, 4, 6, 8,
  -1, -1, -1, -1, 2, 4, 6, 8,
]);

const STEP_TABLE = new Int32Array([
  7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
  19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
  50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
  130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
  337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
  876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
  2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
  5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
  15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
]);

function clamp(val, min, max) {
  return val < min ? min : val > max ? max : val;
}

/**
 * Encode interleaved 16-bit signed PCM samples into a self-contained SyncJam IMA ADPCM packet.
 * @param {Int16Array} pcmInterleaved
 * @param {number} channels
 * @param {number} sampleRate
 * @returns {Uint8Array}
 */
export function encodeImaAdpcmPacket(pcmInterleaved, channels = 2, sampleRate = 48000) {
  const frameCount = Math.floor(pcmInterleaved.length / channels);
  const headerSize = 12 + channels * 4;
  const totalNibbles = frameCount * channels;
  const payloadBytes = Math.ceil(totalNibbles / 2);
  const out = new Uint8Array(headerSize + payloadBytes);
  const view = new DataView(out.buffer);

  out[0] = 0x53; // 'S'
  out[1] = 0x4a; // 'J'
  out[2] = channels;
  out[3] = 0;
  view.setUint32(4, sampleRate, true);
  view.setUint32(8, frameCount, true);

  const predictors = new Int32Array(channels);
  const stepIndices = new Int32Array(channels);

  for (let ch = 0; ch < channels; ch += 1) {
    predictors[ch] = frameCount > 0 ? pcmInterleaved[ch] : 0;
    stepIndices[ch] = 0;
    const base = 12 + ch * 4;
    view.setInt16(base, clamp(predictors[ch], -32768, 32767), true);
    out[base + 2] = 0;
    out[base + 3] = 0;
  }

  let nibbleIdx = 0;
  for (let frame = 0; frame < frameCount; frame += 1) {
    for (let ch = 0; ch < channels; ch += 1) {
      const sample = pcmInterleaved[frame * channels + ch];
      let predictor = predictors[ch];
      let index = stepIndices[ch];
      let step = STEP_TABLE[index];

      let diff = sample - predictor;
      let nibble = 0;
      if (diff < 0) {
        nibble = 8;
        diff = -diff;
      }

      let vpdiff = step >> 3;
      if (diff >= step) {
        nibble |= 4;
        diff -= step;
        vpdiff += step;
      }
      step >>= 1;
      if (diff >= step) {
        nibble |= 2;
        diff -= step;
        vpdiff += step;
      }
      step >>= 1;
      if (diff >= step) {
        nibble |= 1;
        vpdiff += step;
      }

      predictor += (nibble & 8) ? -vpdiff : vpdiff;
      predictor = clamp(predictor, -32768, 32767);
      index = clamp(index + INDEX_TABLE[nibble], 0, 88);

      predictors[ch] = predictor;
      stepIndices[ch] = index;

      const byteOffset = headerSize + (nibbleIdx >> 1);
      if ((nibbleIdx & 1) === 0) {
        out[byteOffset] = nibble & 0x0f;
      } else {
        out[byteOffset] |= (nibble & 0x0f) << 4;
      }
      nibbleIdx += 1;
    }
  }

  return out;
}

/**
 * Decode a SyncJam IMA ADPCM packet into interleaved 16-bit signed PCM samples.
 * @param {ArrayBuffer | Uint8Array} input
 * @returns {{ channels: number, sampleRate: number, frameCount: number, pcm: Int16Array } | null}
 */
export function decodeImaAdpcmPacket(input) {
  const bytes = input instanceof Uint8Array ? input : new Uint8Array(input);
  if (bytes.length < 16 || bytes[0] !== 0x53 || (bytes[1] !== 0x4a && bytes[1] !== 0x32)) {
    return null;
  }

  const isSequenced = bytes[1] === 0x32;
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const channels = bytes[2];
  if (channels < 1 || channels > 2) return null;

  const sampleRate = view.getUint32(4, true);
  const frameCount = view.getUint32(8, true);
  const stateBase = isSequenced ? 16 : 12;
  const headerSize = stateBase + channels * 4;
  const requiredBytes = headerSize + Math.ceil((frameCount * channels) / 2);
  if (bytes.length < requiredBytes || sampleRate <= 0) {
    return null;
  }

  const predictors = new Int32Array(channels);
  const stepIndices = new Int32Array(channels);
  for (let ch = 0; ch < channels; ch += 1) {
    const base = stateBase + ch * 4;
    predictors[ch] = view.getInt16(base, true);
    stepIndices[ch] = clamp(bytes[base + 2], 0, 88);
  }

  const pcm = new Int16Array(frameCount * channels);
  let nibbleIdx = 0;
  for (let frame = 0; frame < frameCount; frame += 1) {
    for (let ch = 0; ch < channels; ch += 1) {
      const byteVal = bytes[headerSize + (nibbleIdx >> 1)];
      const nibble = (nibbleIdx & 1) === 0 ? byteVal & 0x0f : (byteVal >> 4) & 0x0f;
      nibbleIdx += 1;

      let predictor = predictors[ch];
      let index = stepIndices[ch];
      const step = STEP_TABLE[index];

      let vpdiff = step >> 3;
      if (nibble & 4) vpdiff += step;
      if (nibble & 2) vpdiff += step >> 1;
      if (nibble & 1) vpdiff += step >> 2;

      predictor += (nibble & 8) ? -vpdiff : vpdiff;
      predictor = clamp(predictor, -32768, 32767);
      index = clamp(index + INDEX_TABLE[nibble], 0, 88);

      predictors[ch] = predictor;
      stepIndices[ch] = index;
      pcm[frame * channels + ch] = predictor;
    }
  }

  return { channels, sampleRate, frameCount, pcm };
}

/**
 * Low-latency Web Audio player for decoded IMA ADPCM PCM packets.
 */
export class WebAudioPcmPlayer {
  constructor() {
    this.ctx = null;
    this.nextPlayTime = 0;
  }

  ensureContext() {
    if (!this.ctx) {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (!AudioCtx) return null;
      this.ctx = new AudioCtx();
    }
    return this.ctx;
  }

  async resume() {
    const ctx = this.ensureContext();
    if (!ctx) return false;
    if (ctx.state === 'suspended') {
      await ctx.resume();
    }
    return ctx.state === 'running';
  }

  isRunning() {
    return Boolean(this.ctx && this.ctx.state === 'running');
  }

  enqueuePacket(buffer) {
    const decoded = decodeImaAdpcmPacket(buffer);
    if (!decoded || decoded.frameCount === 0) return;

    const ctx = this.ensureContext();
    if (!ctx || ctx.state !== 'running') return;

    const audioBuffer = ctx.createBuffer(decoded.channels, decoded.frameCount, decoded.sampleRate);
    for (let ch = 0; ch < decoded.channels; ch += 1) {
      const channelData = audioBuffer.getChannelData(ch);
      for (let i = 0; i < decoded.frameCount; i += 1) {
        channelData[i] = decoded.pcm[i * decoded.channels + ch] / 32768.0;
      }
    }

    const source = ctx.createBufferSource();
    source.buffer = audioBuffer;
    source.connect(ctx.destination);

    const now = ctx.currentTime;
    if (this.nextPlayTime < now || this.nextPlayTime - now > 0.35) {
      this.nextPlayTime = now + 0.06;
    }
    source.start(this.nextPlayTime);
    this.nextPlayTime += audioBuffer.duration;
  }

  reset() {
    this.nextPlayTime = 0;
  }
}
