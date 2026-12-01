"""按需挂载工具（Tool Gate）。

## 为什么要这个

把工具权限整体搬进「另一个会话」确实省 token，但代价是**主会话看不见工具在干什么**：
不知道跑到第几步、卡在哪、用户说「先不点了」也传不过去 —— 表现就是「她一直在重试，停不下来」。

这个插件换一种省法：**工具始终在同一个会话里执行，只是「闲聊时」不把重型工具的
定义发给模型**。省下的是工具 schema 那几千 token，丢掉的信息是零。

- 消息命中关键词（点/买/下单/外卖/搜/放歌…）→ 全量挂载，和以前一样；
- 闲聊、问候、撒娇 → 只保留轻量工具（记忆、时间这类），重型工具摘掉；
- 每一轮都在日志里打一行「挂载了几个、摘掉了谁」，便于调关键词。

## 怎么配

`config.json` 三项：

```json
{
  "enable": true,
  "dry_run": true,
  "trigger_keywords": ["点", "买", "下单", "外卖", "奶茶", "订", "搜", "查一下", "放歌", "播放", "打开"],
  "heavy_patterns": ["*phone*", "*adb*", "*order*", "*takeout*", "*meituan*", "*eleme*", "*browser*", "*web*", "*shell*", "*exec*", "*code*"],
  "always_keep": []
}
```

- `dry_run: true` 只打日志、不改工具集 —— **先跑一天看日志，确认关键词命中合理再改成 false**。
- `heavy_patterns` 支持通配符，匹配工具名（不分大小写）。你的点单工具叫什么名字，把关键词加进去即可。
- `always_keep` 里的永远保留（一般不用，因为默认只摘 heavy）。
"""

from __future__ import annotations

import fnmatch
import json
import os
import time

# AstrBot 的运行时依赖。本机（没有 astrbot 包）也要能 import 这个文件跑单测，
# 所以做成软依赖：缺了就退化成空壳，纯逻辑函数照样可用。
try:
    from astrbot.api.event import AstrMessageEvent, filter
    from astrbot.api.star import Context, Star, register
    HAS_ASTRBOT = True
except Exception:  # pragma: no cover - 只在 AstrBot 里走真正分支
    HAS_ASTRBOT = False
    AstrMessageEvent = object

    class Star:  # type: ignore
        def __init__(self, context=None, config=None):
            pass

    class Context:  # type: ignore
        pass

    def register(*_a, **_k):  # type: ignore
        def wrap(cls):
            return cls

        return wrap

    class _Filter:  # type: ignore
        def on_llm_request(self, *_a, **_k):
            def wrap(fn):
                return fn

            return wrap

    filter = _Filter()

DEFAULTS = {
    "enable": True,
    # 先观察再执行：true 只写日志
    "dry_run": True,
    # 粘性窗口：一旦某轮挂上了全量工具，这个会话在 N 分钟内继续全量。
    # 没有它就会出现「第一句『放首歌』能放，第二句『再来一首』工具已经没了」——
    # 按单条消息判断意图，一定会打断多轮操作。
    "sticky_minutes": 10,
    "trigger_keywords": [
        # 点单 / 购物
        "点", "买", "下单", "外卖", "奶茶", "订", "付款",
        # 查找 / 打开
        "搜", "查一下", "查查", "找一下", "打开", "关掉", "帮我操作", "截图",
        # 影音 / App
        "放", "听", "看", "唱", "来一首", "下一首", "上一首", "暂停", "继续播",
        "网易云", "小红书", "B站", "抖音", "视频",
    ],
    # 工具名匹配（小写比较，支持 * ?）。
    # ⚠️ 默认只摘「有副作用、烧钱、难撤销」的工具：点单 / 支付 / 执行命令。
    # **不要把 *phone* / *adb* 加进来**：如果她的「看小红书 / 放网易云」也走同一个
    # 手机操作入口，加了它就等于把放歌看视频一起摘掉——那正是「怎么又调不起来了」。
    # 确认真实工具名之后，只把「点单」那一个加进来就够了。
    "heavy_patterns": [
        "*order*", "*meituan*", "*eleme*", "*takeout*", "*payment*", "*pay*",
        "*shell*", "*exec*", "*cmd*",
    ],
    "always_keep": [],
}


def _norm(name: str) -> str:
    return (name or "").lower()


def is_heavy(name: str, patterns) -> bool:
    n = _norm(name)
    return any(fnmatch.fnmatch(n, _norm(p)) for p in patterns)


def should_mount_all(text: str, keywords) -> tuple[bool, str]:
    """命中关键词就全量挂载，返回 (是否命中, 命中的词)。"""
    t = text or ""
    for k in keywords:
        if k and k in t:
            return True, k
    return False, ""


def pick_tools(tools, cfg):
    """把工具分成「保留」和「摘掉」两堆。tools 是对象列表，只读它们的 name。"""
    patterns = cfg.get("heavy_patterns") or DEFAULTS["heavy_patterns"]
    keep_extra = cfg.get("always_keep") or []
    kept, dropped = [], []
    for tool in tools:
        name = getattr(tool, "name", None) or getattr(tool, "tool_name", "") or ""
        if is_heavy(name, keep_extra):
            kept.append(tool)
        elif is_heavy(name, patterns):
            dropped.append(tool)
        else:
            kept.append(tool)
    return kept, dropped


def _tool_list(func_tool):
    """兼容几种可能的容器：ToolSet.tools / .func_list / 直接 list。"""
    if func_tool is None:
        return None, None
    for attr in ("tools", "func_list", "_tools"):
        if hasattr(func_tool, attr):
            value = getattr(func_tool, attr)
            if isinstance(value, list):
                return value, attr
    if isinstance(func_tool, list):
        return func_tool, "list"
    return None, None


@register("tool_gate", "gaozhen", "按需挂载工具，闲聊时不发重型工具定义", "0.1.0")
class ToolGate(Star):
    def __init__(self, context: Context, config: dict | None = None):
        super().__init__(context)
        merged = dict(DEFAULTS)
        if config:
            merged.update(config)
        self.cfg = merged
        self.log = _Logger()
        # 会话 → 粘性到期时间戳（见 sticky_minutes）
        self._sticky: dict[str, float] = {}

    @filter.on_llm_request()
    async def on_llm_request(self, event: AstrMessageEvent, req):
        if not self.cfg.get("enable", True):
            return
        func_tool = getattr(req, "func_tool", None)
        tools, holder = _tool_list(func_tool)
        if not tools:
            return

        text = getattr(event, "message_str", "") or ""
        umo = getattr(event, "unified_msg_origin", "") or ""
        now = time.time()

        hit, word = should_mount_all(text, self.cfg.get("trigger_keywords") or [])
        # 粘性：上一轮挂过全量，这一轮即使没说关键词也继续挂着。
        # 否则「放首歌」→「再来一首」的第二句就调不到工具了。
        if not hit:
            left = int(self._sticky.get(umo, 0) - now)
            if left > 0:
                hit, word = True, "粘性窗口剩 %ds" % left

        if hit:
            minutes = float(self.cfg.get("sticky_minutes") or 0)
            if minutes > 0 and umo:
                self._sticky[umo] = now + minutes * 60
                if len(self._sticky) > 200:  # 防止长期运行堆积
                    self._sticky = {k: v for k, v in self._sticky.items() if v > now}
            self.log.info(
                "工具挂载：命中「%s」，全量 %d 个（保持原样）", word, len(tools))
            return

        kept, dropped = pick_tools(tools, self.cfg)
        if not dropped:
            self.log.info("工具挂载：闲聊，无可摘工具（共 %d 个）", len(tools))
            return
        names = ", ".join(
            (getattr(t, "name", None) or getattr(t, "tool_name", "") or "?")
            for t in dropped)
        if self.cfg.get("dry_run", True):
            self.log.info(
                "工具挂载[试运行]：闲聊，本该摘掉 %d 个（%s），实际未改动", len(dropped), names)
            return

        try:
            if holder == "list":
                req.func_tool = kept
            else:
                setattr(func_tool, holder, kept)
        except Exception as exc:  # 结构对不上就别硬改，宁可多花 token
            self.log.warn("工具挂载失败（不影响对话）：%s", exc)
            return
        self.log.info(
            "工具挂载：闲聊，保留 %d 个、摘掉 %d 个（%s）",
            len(kept), len(dropped), names)


class _Logger:
    """AstrBot 的 logger 拿法各版本不同，坏了大不了少一行日志，不能因此报错。"""

    def _impl(self):
        try:
            from astrbot.api import logger

            return logger
        except Exception:
            return None

    def info(self, fmt, *args):
        impl = self._impl()
        if impl:
            impl.info(fmt, *args)

    def warn(self, fmt, *args):
        impl = self._impl()
        if impl:
            impl.warning(fmt, *args)
