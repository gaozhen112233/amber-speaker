"""修 WAV 头：把「流式录音留下的坏长度字段」改成真实值。

背景（2026-12-15 实测）：
  assets/voice/wanan_2..8.wav 都是 24kHz、RIFF size = 0xFFFFFFA6（约 4GB），
  data size 也同样是 0xFFFFFFxx —— 这是流式 TTS 边录边写时没回填长度造成的。
  Android 的 MediaExtractor 读到 4GB 直接判坏：
      Prepare failed.: status=0x1
      → 只有字幕没声音（定时播报「没有声音」的真因）

这套文件只改两个 4 字节字段（RIFF 总长、data 长度），音频数据一个字节不动。
"""
import os
import struct
import sys
import wave


def fix(path: str) -> str:
    b = bytearray(open(path, "rb").read())
    if b[:4] != b"RIFF" or b[8:12] != b"WAVE":
        return "不是 WAV"
    notes = []
    pos = 12
    while pos + 8 <= len(b):
        cid = bytes(b[pos:pos + 4])
        size = struct.unpack("<I", b[pos + 4:pos + 8])[0]
        if cid == b"data":
            real = len(b) - pos - 8
            if size != real:
                notes.append("data %d→%d" % (size, real))
                struct.pack_into("<I", b, pos + 4, real)
            break
        if size > len(b):          # 其它 chunk 也坏了就停
            notes.append("%s size 异常 %d" % (cid.decode("latin1"), size))
            break
        pos += 8 + size + (size & 1)
    want = len(b) - 8
    cur = struct.unpack("<I", b[4:8])[0]
    if cur != want:
        notes.append("RIFF %d→%d" % (cur, want))
        struct.pack_into("<I", b, 4, want)
    if notes:
        open(path, "wb").write(b)
    return "；".join(notes) if notes else "正常"


if __name__ == "__main__":
    targets = sys.argv[1:] or [
        os.path.join(r"C:\android\amber\assets\voice", n)
        for n in sorted(os.listdir(r"C:\android\amber\assets\voice"))
        if n.endswith(".wav")
    ]
    bad = 0
    for p in targets:
        r = fix(p)
        print("%-24s %s" % (os.path.basename(p), r))
        if r not in ("正常", "不是 WAV"):
            bad += 1
    print("\n修复 %d 个" % bad)
    # 回读验证
    for p in targets:
        try:
            w = wave.open(p, "rb")
            sec = w.getnframes() / float(w.getframerate())
            print("  验证 %-22s %dHz %dch %.2fs" % (os.path.basename(p), w.getframerate(), w.getnchannels(), sec))
            w.close()
        except Exception as e:  # noqa: BLE001
            print("  验证 %-22s 仍失败：%s" % (os.path.basename(p), e))
