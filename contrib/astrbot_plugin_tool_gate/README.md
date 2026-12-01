# astrbot_plugin_tool_gate · 按需挂载工具

闲聊时不把**重型工具**（点单 / 手机控制 / 浏览器 / 执行命令）的定义发给模型，
消息命中关键词时才全量挂载。

省下的是工具 schema 那几千 token —— 和「把工具权限搬进另一个会话」省的是同一笔钱，
但**工具始终在主会话里执行**，中间过程看得见，也不会出现「主会话不知道子会话在干什么」。

## 装

```bash
cd C:/android/amber/contrib
NAS_HOST=192.168.31.107 NAS_USER=gaozhen NAS_PASS=<密码> \
ASTRBOT_DATA=/vol1/docker/volumes/qqbot-astrbot-data/_data \
python deploy_plugin_dir.py astrbot_plugin_tool_gate --restart
```

装完在面板「插件」里确认加载，然后**先把 `dry_run` 保持 `true`** 跑一天。

## 配置

插件目录下建 `config.json`（不建就用默认值）：

```json
{
  "enable": true,
  "dry_run": true,
  "sticky_minutes": 10,
  "trigger_keywords": ["点", "买", "下单", "外卖", "奶茶", "订", "付款", "搜", "查一下", "找一下", "打开", "关掉", "帮我操作", "截图", "放", "听", "看", "唱", "来一首", "下一首", "上一首", "暂停", "继续播", "网易云", "小红书", "B站", "抖音", "视频"],
  "heavy_patterns": ["*order*", "*meituan*", "*eleme*", "*takeout*", "*payment*", "*pay*", "*shell*", "*exec*", "*cmd*"],
  "always_keep": []
}
```

| 项 | 说明 |
|---|---|
| `dry_run` | `true` 只打日志、不改工具集。**必须先观察**，否则可能把她常用的小工具也摘了 |
| `sticky_minutes` | 粘性窗口。一旦某轮挂上全量，这个会话 N 分钟内继续全量——**没有它就会出现「第一句『放首歌』能放，第二句『再来一首』工具已经没了」** |
| `trigger_keywords` | 命中任意一个 → 全量挂载。要按她平时的说法补：放 / 听 / 看 / 来一首 / 打开 / 关掉 都在里面 |
| `heavy_patterns` | 工具名通配符（不分大小写）。**默认只摘点单 / 支付 / 命令执行**，这三类有副作用、烧钱、难撤销 |
| `always_keep` | 永远保留，用来兜住个别被误伤的工具 |

### ⚠️ 别把 `*phone*` / `*adb*` 写进 heavy_patterns

如果她的「看小红书」「放网易云」和「点奶茶」走的是**同一个手机操作入口**（比如都叫 `phone_*`），
把 `*phone*` 加进 heavy 就会把它们一起摘掉 —— 表现就是「放歌怎么又调不起来了」。
默认只摘 `order / pay / shell`，就是为了保这一条。

## 怎么验证

日志里每轮会打一行：

```
工具挂载：闲聊，保留 6 个、摘掉 3 个（phone_click, meituan_order, web_search）
工具挂载：命中「点」，全量 9 个（保持原样）
工具挂载[试运行]：闲聊，本该摘掉 3 个（...），实际未改动
```

看到「本该摘掉」的名单**都是真该摘的**，再把 `dry_run` 改成 `false`。

## 它不解决什么

**它不解决「停不下来」。** 按需挂载只保证工具在主会话里、过程可见；
要让「先不点了」真正中断，还需要一条取消通道（工具每步开头检查一个 cancel 标记）。
但有了这个插件，取消逻辑就有地方落 —— 因为工具调用回到主会话了。
