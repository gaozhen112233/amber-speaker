#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""首次构建自检 + 自动补齐（给别人 clone 下来用）。

为什么需要它
------------
这个仓库**不含**三样东西，缺一样 `jni/build.py` 就会失败，而报错信息看不出缺什么：

1. `jni/local/libLive2DCubismCore_armv7_vfp.orig.a` — Live2D 专有静态库，得自己从官网下
2. `jni/local/CubismShader_OpenGLES2.cpp` — 由 SDK 源 + `tools/patch_shader.py` 生成
3. `jni/local/CubismRenderer_OpenGLES2.cpp` — 由 `tools/patch_renderer.py` 生成

它们被 `.gitignore` 排除（专有库不能分发、生成物不该入库），所以新人第一次编译必踩。

用法
----
    python tools/setup_first_build.py                 # 自检 + 能自动做的都做
    python tools/setup_first_build.py --check         # 只看现状，不动文件
    python tools/setup_first_build.py --sdk D:/cubism # 指定 Cubism SDK 根目录
    # 或先设环境变量 AMBER_CUBISM_SDK=D:/cubism

SDK 根目录下应能看到：
    Framework/src/Rendering/OpenGL/CubismRenderer_OpenGLES2.cpp
    Framework/src/Rendering/OpenGL/CubismShader_OpenGLES2.cpp
    Core/lib/experimental/rpi/libLive2DCubismCore.a
"""

import argparse
import os
import shutil
import subprocess
import sys

PROJ = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LOCAL = os.path.join(PROJ, "jni", "local")

CORE_ORIG = os.path.join(LOCAL, "libLive2DCubismCore_armv7_vfp.orig.a")
CORE_PATCHED = os.path.join(LOCAL, "libLive2DCubismCore_armv7_vfp.a")
SHADER_CPP = os.path.join(LOCAL, "CubismShader_OpenGLES2.cpp")
RENDERER_CPP = os.path.join(LOCAL, "CubismRenderer_OpenGLES2.cpp")

DEFAULT_SDK = os.environ.get("AMBER_CUBISM_SDK") or r"E:/toolchain/sdk"

ok, todo, bad = [], [], []


def say(mark, text):
    print("  " + mark + " " + text)


def exists(path):
    return os.path.isfile(path) and os.path.getsize(path) > 0


def voice_tail_ms(path):
    """WAV 末尾连续静音多少毫秒（20ms 一帧，低于峰值 3% 算静音）。读不了返回 -1。"""
    try:
        import array
        import math
        import wave
        w = wave.open(path, "rb")
        ch, sw, fr, nf = w.getnchannels(), w.getsampwidth(), w.getframerate(), w.getnframes()
        raw = w.readframes(nf)
        w.close()
        if sw != 2 or ch != 1 or nf <= 0:
            return -1
        a = array.array("h")
        a.frombytes(raw)
        step = max(1, int(fr * 0.02))
        rms = []
        for i in range(0, len(a) - step + 1, step):
            t = sum(float(x) * x for x in a[i:i + step]) / step
            rms.append(math.sqrt(t))
        if not rms:
            return -1
        th = max(60.0, max(rms) * 0.03)
        tail = 0
        for v in reversed(rms):
            if v >= th:
                break
            tail += 1
        return tail * 20
    except Exception:
        return -1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sdk", default=DEFAULT_SDK, help="Cubism SDK 根目录")
    ap.add_argument("--check", action="store_true", help="只检查，不改文件")
    args = ap.parse_args()

    sdk = os.path.abspath(args.sdk)
    print("工程：%s" % PROJ)
    print("SDK ：%s%s" % (sdk, "（目录不存在）" if not os.path.isdir(sdk) else ""))
    print()

    # ---- 1. Cubism Core 静态库 ----
    print("[1/6] Cubism Core 静态库")
    if exists(CORE_PATCHED):
        say("✓", "已就绪：%s" % os.path.basename(CORE_PATCHED))
        ok.append("core")
    elif exists(CORE_ORIG):
        say("·", "有原始库，只差打补丁（下一步自动做）")
        todo.append("core_patch")
    else:
        src = os.path.join(sdk, "Core", "lib", "experimental", "rpi", "libLive2DCubismCore.a")
        if exists(src) and not args.check:
            shutil.copyfile(src, CORE_ORIG)
            say("✓", "已从 SDK 拷入 %s" % os.path.basename(CORE_ORIG))
            todo.append("core_patch")
        elif exists(src):
            say("·", "SDK 里有，--check 模式不复制")
            todo.append("core_patch")
        else:
            say("✗", "缺库：%s" % src)
            say(" ", "去 https://www.live2d.com/sdk/download/native/ 下载，")
            say(" ", "把 Core/lib/experimental/rpi/libLive2DCubismCore.a 放到 %s" % CORE_ORIG)
            bad.append("core")

    # ---- 2. libm 硬浮点补丁 ----
    print("[2/6] libm 硬浮点补丁（旋转塌陷那个）")
    if "core_patch" in todo or not exists(CORE_PATCHED):
        if args.check:
            say("·", "待执行 tools/patch_core_armv7.py")
        elif exists(CORE_ORIG):
            r = subprocess.run([sys.executable, os.path.join(PROJ, "tools", "patch_core_armv7.py")],
                               cwd=PROJ, capture_output=True, text=True)
            if r.returncode == 0:
                say("✓", "已生成 %s" % os.path.basename(CORE_PATCHED))
                ok.append("core_patch")
            else:
                say("✗", "补丁失败：%s" % (r.stdout + r.stderr).strip()[-200:])
                bad.append("core_patch")
        else:
            say("✗", "没有原始库，跳过")
            bad.append("core_patch")
    else:
        say("✓", "已就绪")

    # ---- 3. 着色器源 + 补丁 ----
    print("[3/6] 着色器（CubismShader_OpenGLES2.cpp）")
    if exists(SHADER_CPP):
        with open(SHADER_CPP, "rb") as f:
            patched = b"AMBER_SHADER_PREFIX" in f.read()
        say("✓", "已就绪%s" % ("（已打补丁）" if patched else "（未打补丁，建议重跑 patch_shader.py）"))
        ok.append("shader")
    else:
        src = os.path.join(sdk, "Framework", "src", "Rendering", "OpenGL", "CubismShader_OpenGLES2.cpp")
        if exists(src) and not args.check:
            shutil.copyfile(src, SHADER_CPP)
            r = subprocess.run([sys.executable, os.path.join(PROJ, "tools", "patch_shader.py")],
                               cwd=PROJ, capture_output=True, text=True)
            if r.returncode == 0:
                say("✓", "已从 SDK 复制并打补丁")
                ok.append("shader")
            else:
                say("✗", "补丁失败：%s" % (r.stdout + r.stderr).strip()[-200:])
                bad.append("shader")
        elif exists(src):
            say("·", "SDK 里有，--check 模式不生成")
            todo.append("shader")
        else:
            say("✗", "缺 SDK 源：%s" % src)
            bad.append("shader")

    # ---- 4. 渲染器补丁 ----
    print("[4/6] 渲染器（CubismRenderer_OpenGLES2.cpp）")
    if exists(RENDERER_CPP):
        say("✓", "已就绪")
        ok.append("renderer")
    else:
        src = os.path.join(sdk, "Framework", "src", "Rendering", "OpenGL", "CubismRenderer_OpenGLES2.cpp")
        if exists(src) and not args.check:
            env = dict(os.environ, AMBER_CUBISM_SDK=sdk)
            r = subprocess.run([sys.executable, os.path.join(PROJ, "tools", "patch_renderer.py")],
                               cwd=PROJ, capture_output=True, text=True, env=env)
            if r.returncode == 0:
                say("✓", "已生成（含绘制诊断计数器）")
                ok.append("renderer")
            else:
                say("✗", "补丁失败：%s" % (r.stdout + r.stderr).strip()[-200:])
                bad.append("renderer")
        elif exists(src):
            say("·", "SDK 里有，--check 模式不生成")
            todo.append("renderer")
        else:
            say("✗", "缺 SDK 源：%s" % src)
            bad.append("renderer")

    # ---- 5. 着色器 + 模型（分开判：缺着色器是全黑，缺模型是只有灯光）----
    print("[5/6] 着色器与模型")
    model_dir = os.path.join(PROJ, "assets", "model")
    shader_dir = os.path.join(model_dir, "shaders")
    shader_n = len(os.listdir(shader_dir)) if os.path.isdir(shader_dir) else 0
    if shader_n >= 20:
        say("✓", "着色器 %d 个（包内会带上）" % shader_n)
        ok.append("shader_assets")
    else:
        say("✗", "着色器只有 %d 个（应 ≥20）—— 构建出的包会**全黑**，只有字幕" % shader_n)
        say(" ", "着色器随仓库提供，缺了说明 clone 不完整或又被 .gitignore 忽略")
        bad.append("shader_assets")

    if os.path.isdir(model_dir):
        moc3 = 0
        tex = 0
        for _r, _d, files in os.walk(model_dir):
            for f in files:
                if f.endswith(".moc3"):
                    moc3 += 1
                elif f.endswith(".png"):
                    tex += 1
        if moc3 and tex:
            say("✓", "模型 %d 个 .moc3 / %d 张贴图" % (moc3, tex))
            ok.append("model")
        else:
            say("!", "没有模型（0 个 .moc3 / 0 张贴图）—— 场景能跑，但只有灯光没有她")
            say(" ", "模型有版权、不入库，放进 assets/model/ 再构建，或放 /sdcard/amber/model/ 后用空壳包")
            todo.append("model")
    else:
        say("!", "缺 assets/model —— 同上，只有灯光没有她")
        todo.append("model")

    # ---- 6. 预录台词（assets/voice 不入库，自备）----
    print("[6/6] 预录台词（assets/voice）")
    voice_dir = os.path.join(PROJ, "assets", "voice")
    wavs = []
    if os.path.isdir(voice_dir):
        wavs = [f for f in os.listdir(voice_dir) if f.lower().endswith(".wav")]
    if not wavs:
        say("!", "没有预录音（assets/voice 为空）—— 应声/播报会回落到 TTS；设备端没有 TTS，会只有字幕")
        todo.append("voice")
    else:
        say("✓", "预录 %d 个 wav" % len(wavs))
        ok.append("voice")
        long_tail = []
        for name in ("xiaoyuzaide.wav", "xiaoyushoudao.wav"):
            fpath = os.path.join(voice_dir, name)
            if os.path.isfile(fpath):
                tail_ms = voice_tail_ms(fpath)
                if tail_ms > 150:
                    long_tail.append("%s（尾静音 %dms）" % (name, tail_ms))
        if long_tail:
            say("!", "应声 wav 尾巴静音偏长：%s" % "、".join(long_tail))
            say(" ", "应声播放期间麦克风是关着的，尾静音会推迟重新开麦 → 跑一次 python tools/trim_wake_ack.py")
            todo.append("voice_trim")
        else:
            say("✓", "应声 wav 无过长尾静音（或已裁过）")

    # ---- 结论 ----
    print()
    if bad:
        print("还缺 %d 项，先补齐再跑 jni/build.py：" % len(bad))
        for b in bad:
            print("  - " + b)
        return 1
    if todo:
        print("全部就绪（有 %d 项可用 --check 复看）。下一步：" % len(todo))
    else:
        print("全部就绪。下一步：")
    print("  export ANDROID_NDK_HOME=<ndk 路径>")
    print("  python jni/build.py        # 编 native（产出 libambergl.so）")
    print("  python build.py            # 打 APK")
    print("  tools/adbx.sh install amber-speaker.apk")
    return 0


if __name__ == "__main__":
    sys.exit(main())
