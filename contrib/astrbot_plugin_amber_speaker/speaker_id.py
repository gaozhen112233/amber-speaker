"""声纹识别：判断这句话是谁说的。

为什么放 NAS 不放音箱：音箱那颗 2015 年的 armv7 跑一动模型要 1~3 秒，而音频本来就要
送到 NAS 做语音识别，顺手多算一个向量是 113 毫秒（N150 实测），零额外传输。

模型：3D-Speaker eres2net_base_200k（中文，512 维）。
注意：官方的 campplus 中文模型那个 asset 是坏的（protobuf 解析失败，onnxruntime 也认不了），
已换成 eres2net，别再用 campplus。

用法（在容器里）：
    PYTHONPATH=/AstrBot/data/pylibs python speaker_id.py enroll 主人 a.wav b.wav c.wav
    PYTHONPATH=/AstrBot/data/pylibs python speaker_id.py identify x.wav
"""

from __future__ import annotations

import io
import json
import os
import time
import wave
from pathlib import Path
from typing import Optional

# 同一句认出来的最低分。eres2net 对同一人通常 0.62~0.85，不同人 0.15~0.45。
# 宁可认不出来（unknown），也不要把陌生人认成主人——这一步后面要接权限。
DEFAULT_THRESHOLD = 0.62

# 少于这个时长不判：唤醒词「大肥鱼」只有 0.6 秒，声纹基本不可靠。
MIN_SECONDS = 1.2


class SpeakerID:
    def __init__(self, model_path: str, voices_path: str,
                 threshold: float = DEFAULT_THRESHOLD, num_threads: int = 2):
        self.model_path = model_path
        self.voices_path = Path(voices_path)
        self.threshold = float(threshold)
        self.num_threads = int(num_threads)
        self._extractor = None
        self._voices: dict[str, list[float]] = {}
        self._load_voices()

    # ---------------------------------------------------------------- 模型

    def available(self) -> bool:
        return os.path.exists(self.model_path)

    def _ensure_extractor(self):
        if self._extractor is not None:
            return self._extractor
        if not self.available():
            return None
        import sherpa_onnx  # 延迟导入：没装模型时插件照样能跑

        cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
            model=self.model_path, num_threads=self.num_threads
        )
        t0 = time.time()
        self._extractor = sherpa_onnx.SpeakerEmbeddingExtractor(cfg)
        print("[声纹] 模型就绪 dim=%d 耗时 %.1fs" % (self._extractor.dim, time.time() - t0))
        return self._extractor

    # ---------------------------------------------------------------- 向量

    def embed(self, wav: bytes) -> Optional[list[float]]:
        """从一段 WAV 算声纹向量；太短或解析失败返回 None。"""
        ex = self._ensure_extractor()
        if ex is None:
            return None
        try:
            with wave.open(io.BytesIO(wav), "rb") as w:
                sr = w.getframerate()
                ch = w.getnchannels()
                width = w.getsampwidth()
                raw = w.readframes(w.getnframes())
        except Exception:
            return None
        if not raw or width != 2:
            return None
        if len(raw) / 2.0 / max(1, ch) / max(1, sr) < MIN_SECONDS:
            return None
        if ch > 1:  # 多声道只要第一声道
            import array
            a = array.array("h")
            a.frombytes(raw)
            raw = a[::ch].tobytes()
        import numpy as np

        x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        # 只拿「有声那一段」做声纹。真机踩过：整段 24.8 秒里只有 1.6 秒是人在说，
        # 剩下 23 秒静音会把向量稀释掉——同一个人的分数从 0.94 掉到 0.71。
        x = self._trim_voice(x, sr)
        stream = ex.create_stream()
        stream.accept_waveform(sr, x)
        stream.input_finished()
        try:
            return list(ex.compute(stream))
        except Exception:
            return None

    @staticmethod
    def _trim_voice(x, sr: int):
        """掐掉首尾静音，只留有声段（前后各留 100ms）。

        用 20ms 帧的 RMS：底噪取 20 分位，阈值取 max(底噪×2.5, 峰值×0.12)。
        找不到足够的有声帧就原样返回——宁可分数低一点，也别把向量算坏。
        """
        try:
            import numpy as np

            fl = max(1, sr // 50)              # 20ms
            n = len(x) // fl
            if n < 5:
                return x
            rms = np.sqrt((x[: n * fl].reshape(n, fl).astype(np.float64) ** 2).mean(axis=1))
            noise = float(np.percentile(rms, 20))
            peak = float(rms.max())
            thr = max(noise * 2.5, peak * 0.12)
            idx = np.where(rms > thr)[0]
            if len(idx) < 5:
                return x
            a = max(0, int(idx[0]) - 5)
            b = min(n, int(idx[-1]) + 6)
            seg = x[a * fl: b * fl]
            if len(seg) < sr * 0.8:
                return x
            return seg
        except Exception:
            return x

    # ---------------------------------------------------------------- 比对

    @staticmethod
    def _cos(a: list[float], b: list[float]) -> float:
        """余弦相似度（0~1）。

        注意：eres2net 的输出**没有归一化**（范数约 20 多），直接点积会得到几百的
        数值——2026-12-06 踩过：注册时「最像的一组」相似度算出 484，等于任何人
        都会被判成主人。必须自己除范数。
        """
        import math

        n = min(len(a), len(b))
        dot = sum(a[i] * b[i] for i in range(n))
        na = math.sqrt(sum(a[i] * a[i] for i in range(n)))
        nb = math.sqrt(sum(b[i] * b[i] for i in range(n)))
        if not na or not nb:
            return 0.0
        return float(dot / (na * nb))

    def identify(self, wav: bytes) -> tuple[str, float]:
        """返回 (名字, 相似度)。

        <p>相似度返回 <b>-1</b> 表示「这段没判」（太短或解码失败）——调用方要把它
        和「判了但认不出来」（0~1 之间的低分）区分开：没判就不要覆盖上一次的结论，
        否则一段 400 毫秒的杂音就能把「主人」刷成「未知」。
        """
        v = self.embed(wav)
        if v is None:
            return "", -1.0
        best_name, best = "", 0.0
        for name, ref in self._voices.items():
            s = self._cos(v, ref)
            if s > best:
                best_name, best = name, s
        if best < self.threshold:
            return "", best
        return best_name, best

    # ---------------------------------------------------------------- 注册

    def enroll(self, name: str, wavs: list[bytes]) -> tuple[bool, str]:
        """用几段样本注册一个人（取平均向量）。"""
        vecs = [self.embed(w) for w in wavs]
        vecs = [v for v in vecs if v]
        if not vecs:
            return False, "样本都太短（每段至少 1 秒）"
        n = len(vecs[0])
        avg = [sum(v[i] for v in vecs) / len(vecs) for i in range(n)]
        self._voices[name] = avg
        self._save_voices()
        return True, "已记住 %s（用了 %d 段样本）" % (name, len(vecs))

    def forget(self, name: str) -> bool:
        if name in self._voices:
            del self._voices[name]
            self._save_voices()
            return True
        return False

    def names(self) -> list[str]:
        return list(self._voices.keys())

    def _load_voices(self):
        try:
            if self.voices_path.exists():
                self._voices = json.loads(self.voices_path.read_text(encoding="utf-8"))
        except Exception:
            self._voices = {}

    def _save_voices(self):
        self.voices_path.parent.mkdir(parents=True, exist_ok=True)
        self.voices_path.write_text(
            json.dumps(self._voices, ensure_ascii=False), encoding="utf-8"
        )


if __name__ == "__main__":
    import sys

    base = Path(__file__).resolve().parent
    sid = SpeakerID(
        os.environ.get("SPK_MODEL", "/AstrBot/data/models/speaker/eres2net.onnx"),
        str(base / "voices.json"),
    )
    cmd = sys.argv[1] if len(sys.argv) > 1 else "identify"
    if cmd == "enroll":
        name = sys.argv[2]
        files = sys.argv[3:]
        ok, msg = sid.enroll(name, [open(f, "rb").read() for f in files])
        print(msg)
    elif cmd == "list":
        print(sid.names())
    elif cmd == "forget":
        print("removed" if sid.forget(sys.argv[2]) else "not found")
    else:
        t0 = time.time()
        name, score = sid.identify(open(sys.argv[-1], "rb").read())
        print("说话人=%s 相似度=%.3f 耗时=%.0fms" % (name or "unknown", score, (time.time() - t0) * 1000))
