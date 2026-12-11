#!/usr/bin/env bash
# 生成 MP3 测试夹具：完全由程序合成（每秒一个音高：第 k 秒 = 300 + 100k Hz），无任何第三方版权音频。
# 需要本机 ffmpeg（libmp3lame）。生成结果已提交到 core/src/test/resources/mp3/，测试运行时不依赖 ffmpeg。
set -euo pipefail
out="$(cd "$(dirname "$0")/.." && pwd)/core/src/test/resources/mp3"
mkdir -p "$out"
src="aevalsrc=0.4*sin(2*PI*(300+100*floor(t))*t)|0.4*sin(2*PI*(300+100*floor(t))*t):s=44100:d=12"
# CBR 128k（LAME Info 标签）+ ID3v2 标签
ffmpeg -v error -y -f lavfi -i "$src" -c:a libmp3lame -b:a 128k -id3v2_version 3 \
  -metadata title="YuiSync Fixture CBR" -metadata artist="YuiSync" "$out/steps-cbr128.mp3"
# VBR（LAME Xing 标签）
ffmpeg -v error -y -f lavfi -i "$src" -c:a libmp3lame -q:a 4 -id3v2_version 3 \
  -metadata title="YuiSync Fixture VBR" "$out/steps-vbr.mp3"
# 单声道 CBR 64k，无 ID3
ffmpeg -v error -y -f lavfi -i "aevalsrc=0.4*sin(2*PI*(300+100*floor(t))*t):s=44100:d=6" -c:a libmp3lame -b:a 64k \
  -write_xing 0 -id3v2_version 0 "$out/steps-mono64-noxing.mp3"
ls -l "$out"
