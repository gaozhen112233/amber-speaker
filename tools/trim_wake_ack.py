"""裁掉语音唤醒应声 WAV 尾部的静音（只动 PCM 结尾，不变音色）。

为什么：语音唤醒应答（「小鱼在的」/「小鱼收到」）录的时候带了 0.36~0.40 秒尾静音，
播放期间麦克风是关着的（HAL 拆采集流），这段静音也是「听不见你」的时间。
2026-12-22 实测：裁掉尾静音可把应声轮的无麦窗口再缩短约 0.4 秒。

只用于 assets/voice/ 下三条语音唤醒应答里尾巴偏长的那两条；可重复执行（幂等）。
"""
import array
import math
import os
import shutil
import sys
import wave

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VOICE = os.path.join(ROOT, "assets", "voice")
TARGETS = ["xiaoyuzaide.wav", "xiaoyushoudao.wav"]
KEEP_TAIL_MS = 40        # 留 40ms 余量，别裁到字的尾音
ACTIVE_RATIO = 0.03      # 低于峰值 3% 的 20ms 帧算静音
MIN_RMS = 60.0


def trim_one(name: str) -> str:
    p = os.path.join(VOICE, name)
    w = wave.open(p, "rb")
    ch, sw, fr, nf = w.getnchannels(), w.getsampwidth(), w.getframerate(), w.getnframes()
    raw = w.readframes(nf)
    w.close()
    if sw != 2 or ch != 1:
        return "%s 跳过（不是 16bit 单声道）" % name
    a = array.array("h")
    a.frombytes(raw)
    step = max(1, int(fr * 0.02))
    rms = []
    for i in range(0, len(a) - step + 1, step):
        s = sum(float(x) * x for x in a[i:i + step]) / step
        rms.append(math.sqrt(s))
    if not rms:
        return "%s 空文件" % name
    th = max(MIN_RMS, max(rms) * ACTIVE_RATIO)
    last = max((i for i, v in enumerate(rms) if v >= th), default=len(rms) - 1)
    end_ms = (last + 1) * 20 + KEEP_TAIL_MS
    end_frames = min(nf, int(end_ms / 1000.0 * fr))
    if end_frames >= nf - int(0.05 * fr):
        return "%s 已经是干净的（%.2fs）" % (name, nf / fr)
    shutil.copyfile(p, p + ".bak")
    out = wave.open(p, "wb")
    out.setnchannels(ch)
    out.setsampwidth(sw)
    out.setframerate(fr)
    out.writeframes(raw[: end_frames * sw * ch])
    out.close()
    return "%s %.2fs → %.2fs（省 %.2fs）" % (name, nf / fr, end_frames / fr, (nf - end_frames) / fr)


if __name__ == "__main__":
    for n in TARGETS:
        print(trim_one(n))
