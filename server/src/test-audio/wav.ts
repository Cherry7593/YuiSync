import { Readable } from 'node:stream';

/**
 * 程序合成的可控测试音频（16-bit PCM 单声道 WAV）。
 * 任意字节区间都可由采样序号直接算出，无需把整段音频放进内存，天然支持 Range / 精确 Seek。
 *
 * 结构：每 500ms 一个音符（按音阶循环），每个整秒开头叠加 30ms 高音「滴答」标记，
 * 方便双客户端用耳朵或录音对比同步误差。
 */
export interface ToneSpec {
  trackId: string;
  title: string;
  /** 音阶频率（Hz），按 500ms 一个音符循环。 */
  scale: number[];
  markerHz: number;
}

export const SAMPLE_RATE = 22_050;
export const BYTES_PER_SAMPLE = 2;
export const HEADER_BYTES = 44;
export const NOTE_MS = 500;
const MARKER_MS = 30;
const FADE_SAMPLES = Math.round(SAMPLE_RATE * 0.005);

export const TONES: Record<string, ToneSpec> = {
  'tone-a': {
    trackId: 'tone-a',
    title: 'YuiSync Test Tone A（C 大调音阶）',
    scale: [261.63, 293.66, 329.63, 349.23, 392.0, 440.0, 493.88, 523.25],
    markerHz: 1760,
  },
  'tone-b': {
    trackId: 'tone-b',
    title: 'YuiSync Test Tone B（A 小调五声音阶）',
    scale: [220.0, 261.63, 293.66, 329.63, 392.0, 440.0, 392.0, 329.63],
    markerHz: 1318.51,
  },
  'tone-c': {
    trackId: 'tone-c',
    title: 'YuiSync Test Tone C（全音阶下行）',
    scale: [523.25, 466.16, 415.3, 369.99, 329.63, 293.66],
    markerHz: 2093,
  },
};

export const DEFAULT_DURATION_SEC = 120;

export function totalSamples(durationSec: number): number {
  return SAMPLE_RATE * durationSec;
}

export function wavByteLength(durationSec: number): number {
  return HEADER_BYTES + totalSamples(durationSec) * BYTES_PER_SAMPLE;
}

export function wavHeader(durationSec: number): Buffer {
  const dataBytes = totalSamples(durationSec) * BYTES_PER_SAMPLE;
  const h = Buffer.alloc(HEADER_BYTES);
  h.write('RIFF', 0, 'ascii');
  h.writeUInt32LE(36 + dataBytes, 4);
  h.write('WAVE', 8, 'ascii');
  h.write('fmt ', 12, 'ascii');
  h.writeUInt32LE(16, 16); // PCM fmt chunk size
  h.writeUInt16LE(1, 20); // PCM
  h.writeUInt16LE(1, 22); // mono
  h.writeUInt32LE(SAMPLE_RATE, 24);
  h.writeUInt32LE(SAMPLE_RATE * BYTES_PER_SAMPLE, 28); // byte rate
  h.writeUInt16LE(BYTES_PER_SAMPLE, 32); // block align
  h.writeUInt16LE(16, 34); // bits per sample
  h.write('data', 36, 'ascii');
  h.writeUInt32LE(dataBytes, 40);
  return h;
}

/** 第 n 个采样的 16 位有符号值（确定性）。 */
export function sampleAt(spec: ToneSpec, n: number): number {
  const samplesPerNote = (SAMPLE_RATE * NOTE_MS) / 1000;
  const noteIndex = Math.floor(n / samplesPerNote);
  const inNote = n - noteIndex * samplesPerNote;
  const freq = spec.scale[noteIndex % spec.scale.length]!;
  const t = n / SAMPLE_RATE;
  // 音符首尾 5ms 线性淡入淡出，避免爆音。
  const env = Math.min(1, inNote / FADE_SAMPLES, (samplesPerNote - inNote) / FADE_SAMPLES);
  let v = 0.35 * env * Math.sin(2 * Math.PI * freq * t);
  const inSecond = n % SAMPLE_RATE;
  const markerSamples = (SAMPLE_RATE * MARKER_MS) / 1000;
  if (inSecond < markerSamples) {
    const menv = Math.min(1, inSecond / 20, (markerSamples - inSecond) / 20);
    v += 0.3 * menv * Math.sin(2 * Math.PI * spec.markerHz * t);
  }
  return Math.max(-32768, Math.min(32767, Math.round(v * 32767)));
}

/** 生成 [start, end]（含）字节区间的数据流。 */
export function wavRangeStream(spec: ToneSpec, durationSec: number, start: number, end: number): Readable {
  const header = wavHeader(durationSec);
  const CHUNK = 64 * 1024;
  let pos = start;
  return new Readable({
    read() {
      if (pos > end) {
        this.push(null);
        return;
      }
      const chunkEnd = Math.min(end, pos + CHUNK - 1);
      const buf = Buffer.alloc(chunkEnd - pos + 1);
      for (let off = pos; off <= chunkEnd; off++) {
        const i = off - pos;
        if (off < HEADER_BYTES) {
          buf[i] = header[off]!;
          continue;
        }
        const dataOff = off - HEADER_BYTES;
        const sampleIndex = Math.floor(dataOff / BYTES_PER_SAMPLE);
        const value = sampleAt(spec, sampleIndex) & 0xffff;
        buf[i] = dataOff % 2 === 0 ? value & 0xff : (value >> 8) & 0xff;
      }
      pos = chunkEnd + 1;
      this.push(buf);
    },
  });
}
