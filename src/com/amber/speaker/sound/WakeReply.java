package com.amber.speaker.sound;

import com.amber.speaker.Text;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import com.amber.speaker.Clock;
import java.util.Set;

/**
 * 预录库：延迟敏感的高频短句，提前用她的音色录好打进 APK，命中就直接播，一毫秒都不等 TTS。
 *
 * <p>最典型的场景是唤醒应答——「大肥鱼」喊醒后她要立刻应一声「小鱼在的」。
 * 如果这句还要等 1.5~3 秒 TTS，那个「应一声」就没有意义了：人已经说完第二句。
 * 契约 §14.7 把这一级叫「预录命中」，排在「顺手合成」之前。
 *
 * <p>匹配规则是<b>台词原文精确命中</b>（规整掉首尾空白后全等）。不做模糊匹配：
 * 预录句就那么几个字，差一个字就是另一句话，硬凑反而答非所问。
 *
 * <p>音频放在 {@code assets/voice/} 下，用 {@code asset://} 前缀交给 {@link Voice} 读。
 */
public final class WakeReply {

    /** 台词原文（规整后）→ assets/voice/ 下的文件名。按需往里加。 */
    private static final Map<String, String> PRERECORDED = new LinkedHashMap<String, String>();

    static {
        // 语音唤醒应答（喊「大肥鱼」/「小鱼小鱼」）——多条候选，随机挑一条，别每次都同一句。
        PRERECORDED.put("小鱼在的", "xiaoyuzaide.wav");
        PRERECORDED.put("小鱼收到", "xiaoyushoudao.wav");
        // 走近唤醒应答（人体感应 + 摄像头确认）——多条候选，随机挑一条。
        PRERECORDED.put("你来啦", "nilaile.wav");
        PRERECORDED.put("怎么了", "zenmele.wav");
        PRERECORDED.put("你回来了？主人", "zhuren_nilaile.wav");
        PRERECORDED.put("我在呢", "wozaine.wav");
        PRERECORDED.put("怎么了？主人", "en.wav");
        PRERECORDED.put("你终于回来啦？我好想你呀", "zhongyu_xiangni.wav");
        PRERECORDED.put("你终于回来啦", "zhongyu.wav");
        PRERECORDED.put("你终于回来啦，我等你好久了", "zhongyu_dengni.wav");
        PRERECORDED.put("下次你早点回来呀", "xiaqizaodian.wav");
        PRERECORDED.put("你今天累不累啊", "leibulei.wav");
        // 在场停留搭话（人一直待旁边，持续在场超时后她主动搭话）——多条候选，随机挑一条。
        PRERECORDED.put("你在干嘛", "nizaiganma.wav");
        PRERECORDED.put("要不要我陪陪你", "yaowopeinima.wav");
        PRERECORDED.put("陪陪小鱼嘛", "wozaiting.wav");
        PRERECORDED.put("和我说说话嘛", "heshuoshuo.wav");
        PRERECORDED.put("坐太久起来运动一下嘛", "zuotaiyundong.wav");
        PRERECORDED.put("要不要我帮你捶捶背", "chuichuibei.wav");
        PRERECORDED.put("记得喝点水呀", "jideheshui.wav");
        PRERECORDED.put("你在旁边我很安心哦", "nihenanxin.wav");
        PRERECORDED.put("看我一下嘛", "kanwoyixia.wav");
        PRERECORDED.put("今天记得早点睡哦", "zaodian_shui.wav");
        // 定时播报（v1.17）——到点主动说，固定台词不随机。
        PRERECORDED.put("早上好呀主人", "zaoshanghao.wav");
        // 早晨走近唤醒的关心话（2026-12-28 用角色音色 dafeiyu3_r1 合成；原「早呀，今天外面天气不错」
        // 已从走近台词里移除——万一下雨/阴天会自相矛盾）
        PRERECORDED.put("早上好呀，昨晚睡得好吗", "zaochen_1.wav");
        PRERECORDED.put("早呀，记得吃早饭哦", "zaochen_2.wav");
        PRERECORDED.put("早安，先喝杯温水吧", "zaochen_3.wav");
        PRERECORDED.put("好困啊~我去睡了~晚安主人", "shuile_wanan.wav");
        // 早晚播报的扩展台词（2026-12-07 用 CosyVoice2 合成，text 与 WakeState 的台词池一一对应）。
        // 加句子时三处要一起改：WakeState 的池子、这里登记、assets/voice 里的 wav。
        PRERECORDED.put("天亮啦，该起床了", "zaoshang_2.wav");
        PRERECORDED.put("睡得好吗？我等你半天啦", "zaoshang_3.wav");
        PRERECORDED.put("闹钟响啦，起来喝口水", "zaoshang_4.wav");
        PRERECORDED.put("早安，今天也要好好的", "zaoshang_5.wav");
        PRERECORDED.put("你昨晚睡得好沉呀", "zaoshang_6.wav");
        PRERECORDED.put("早呀，今天外面天气不错", "zaoshang_7.wav");
        PRERECORDED.put("起床啦，看你睡一整晚", "zaoshang_8.wav");
        PRERECORDED.put("该睡啦，明天还得早起", "wanan_2.wav");
        PRERECORDED.put("我先眯一会儿，你也早点睡", "wanan_3.wav");
        PRERECORDED.put("晚安，做个好梦", "wanan_4.wav");
        PRERECORDED.put("眼睛该歇歇了，别熬夜啦", "wanan_5.wav");
        PRERECORDED.put("我先睡了，你也别太晚", "wanan_6.wav");
        PRERECORDED.put("晚安，明天见", "wanan_7.wav");
        PRERECORDED.put("困了就去睡吧，我等你明早叫我", "wanan_8.wav");
        // 早晚播报的扩展台词（2026-12-07 用 CosyVoice2 合成，text 与 WakeState 的台词池一一对应）。
        // 加句子时三处要一起改：WakeState 的池子、这里登记、assets/voice 里的 wav。
        PRERECORDED.put("天亮啦，该起床了", "zaoshang_2.wav");
        PRERECORDED.put("睡得好吗？我等你半天啦", "zaoshang_3.wav");
        PRERECORDED.put("闹钟响啦，起来喝口水", "zaoshang_4.wav");
        PRERECORDED.put("早安，今天也要好好的", "zaoshang_5.wav");
        PRERECORDED.put("你昨晚睡得好沉呀", "zaoshang_6.wav");
        PRERECORDED.put("早呀，今天外面天气不错", "zaoshang_7.wav");
        PRERECORDED.put("起床啦，看你睡一整晚", "zaoshang_8.wav");
        PRERECORDED.put("该睡啦，明天还得早起", "wanan_2.wav");
        PRERECORDED.put("我先眯一会儿，你也早点睡", "wanan_3.wav");
        PRERECORDED.put("晚安，做个好梦", "wanan_4.wav");
        PRERECORDED.put("眼睛该歇歇了，别熬夜啦", "wanan_5.wav");
        PRERECORDED.put("我先睡了，你也别太晚", "wanan_6.wav");
        PRERECORDED.put("晚安，明天见", "wanan_7.wav");
        PRERECORDED.put("困了就去睡吧，我等你明早叫我", "wanan_8.wav");
    }

    /**
     * 语音唤醒（喊「大肥鱼」/「小鱼小鱼」）的应答，<b>几条候选随机挑一条</b>。
     *
     * <p>这里反复过两轮，结论记下来免得再来一次：
     * <ul>
     *   <li>用户说「说唤醒词没有固定回答」——那次的问题其实是<b>时有时无</b>（识别把
     *       「大肥鱼」听成「大培鱼」，唤醒词根本没命中），不是「应该固定成一句」。
     *       我误读成后者，把它收敛成了一条。</li>
     *   <li>收敛之后用户又说「每次都只有这一个回答词」——<b>单条候选听起来像复读机</b>，
     *       而且三个字就没了，不像有人在应你。</li>
     * </ul>
     * 所以真正的需求是两件事同时成立：<b>每次都必须有应答</b>（这是确认信号，不能漏），
     * 但<b>话可以换着说</b>（这是人味）。三条都短、都是「我在」的意思，
     * 换着说不影响它作为信号的可预期性。
     */
    private static final String[] VOICE_OPENERS = {
            "小鱼在的", "小鱼收到", "我在呢",
    };

    /**
     * 走近唤醒（人体感应 + 摄像头确认）的应答候选，随机挑一条。
     */
    private static final String[] PROXIMITY_OPENERS = {
            "你来啦", "怎么了", "你回来了？主人", "我在呢", "怎么了？主人",
            "你终于回来啦？我好想你呀", "你终于回来啦", "你终于回来啦，我等你好久了",
            "下次你早点回来呀", "你今天累不累啊",
    };

    /**
     * 早晨时段（08:01–10:30）走近唤醒的应答候选。
     *
     * <p>为什么单独分一组（2026-12-28 用户提出；时段定为 08:01–10:30）：原来的 PROXIMITY_OPENERS 里全是
     * 「你终于回来啦？我好想你呀」「下次你早点回来呀」这种「从外面回家」才合适的话。
     * 早晨触发走近唤醒，人往往刚睡醒从卧室走出来，说「你终于回来了」很怪；
     * 这时只需要「早上好 / 你来了」的意思。
     *
     * <p>六句都已登记在 {@link #PRERECORDED}：早上好呀主人 / 早安，今天也要好好的 /
     * 早上好呀，昨晚睡得好吗 / 早呀，记得吃早饭哦 / 早安，先喝杯温水吧 / 你来啦。
     * 不写「外面天气不错」这类会被天气打脸的话（2026-12-28 用户去掉）。
     */
    private static final String[] MORNING_PROXIMITY_OPENERS = {
            "早上好呀主人", "早安，今天也要好好的",
            "早上好呀，昨晚睡得好吗", "早呀，记得吃早饭哦", "早安，先喝杯温水吧",
            "你来啦",
    };

    /** 早晨窗口：当天第 481 分钟（08:01）起，到第 631 分钟（10:31）前，即 08:01–10:30。 */
    private static final int MORNING_START_MIN = 8 * 60 + 1;
    private static final int MORNING_END_MIN = 10 * 60 + 31;

    /**
     * 在场停留搭话（持续在场超时）的候选，随机挑一条。语气更「主动关心」，
     * 和走近唤醒的「打招呼」区分开。
     */
    private static final String[] PRESENCE_OPENERS = {
            "你在干嘛", "要不要我陪陪你", "陪陪小鱼嘛",
            "和我说说话嘛", "坐太久起来运动一下嘛", "要不要我帮你捶捶背",
            "记得喝点水呀", "你在旁边我很安心哦", "看我一下嘛", "今天记得早点睡哦",
    };

    /** 随机源：只用来挑开场白，不要求加密级均匀。 */
    private static final Random RANDOM = new Random();

    private WakeReply() {
    }

    /**
     * 台词原文命中预录句时返回对应的 {@code asset://} 地址，否则返回 {@code null}。
     * 调用方拿非空结果替换 audio_url，就能让这一句走本地预录音，不等网络。
     */
    public static String match(String text) {
        if (Text.isBlank(text)) {
            return null;
        }
        String key = Text.trim(text);
        String file = PRERECORDED.get(key);
        // 空壳包（build.py --no-model）里 assets 没有 voice/，这时**必须回落到 TTS**：
        // 返回 asset:// 而文件不存在，Voice 会抛 IOException，表现就是「喊她不应声」。
        if (file == null || (available != null && !available.contains(file))) {
            return null;
        }
        return "asset://" + file;
    }

    /** assets/voice/ 里实际有哪些文件；{@code null} 表示还没探测过（按“都在”处理）。 */
    private static Set<String> available;

    /**
     * 把整张预录台词表交出去（调参台「固定台词库」用）。
     *
     * <p>返回 {@code [台词, 文件名, 是否真的有这个文件]} 三元组，顺序就是代码里的顺序——
     * 顺序有意义：同一个来源的候选台词是挨着写的，界面上也按这个顺序分组展示。
     */
    public static java.util.List<String[]> table() {
        java.util.List<String[]> rows = new java.util.ArrayList<String[]>();
        for (Map.Entry<String, String> e : PRERECORDED.entrySet()) {
            boolean exists = available == null || available.contains(e.getValue());
            rows.add(new String[]{e.getKey(), e.getValue(), exists ? "1" : "0"});
        }
        return rows;
    }

    /**
     * 启动时把 assets/voice/ 的文件清单报进来。
     *
     * <p>没有预录库的包（空壳包 / 别人 clone 下来还没录音）会拿到空集合，
     * 于是所有应答自动走 TTS —— 慢一两秒，但一定有声音，不会静默失败。
     */
    public static void setAvailableFiles(Collection<String> names) {
        available = new HashSet<String>(names);
    }

    /**
     * 按唤醒来源选开场白台词（随机挑一条候选）。不同唤醒方式对应不同的应答集：
     * <ul>
     *   <li>{@code voice} → 「小鱼在的 / 小鱼收到」里随机一条（被喊名字，应一声）</li>
     *   <li>{@code proximity} → 「你来啦 / 怎么了 / 你回来了？主人 / 我在呢 / 怎么了？主人 /
     *       你终于回来啦？我好想你呀 / 你终于回来啦 / 你终于回来啦，我等你好久了 /
     *       下次你早点回来呀 / 你今天累不累啊」里随机一条（有人走近，主动招呼）</li>
     *   <li>{@code presence} → 「你在干嘛 / 要不要我陪陪你 / 陪陪小鱼嘛 / 和我说说话嘛 /
     *       坐太久起来运动一下嘛 / 要不要我帮你捶捶背 / 记得喝点水呀 / 你在旁边我很安心哦 / 看我一下嘛 /
     *       今天记得早点睡哦」里随机一条（人一直待旁边，主动搭话）</li>
     *   <li>{@code button} 或未知 → 回落到语音唤醒那组</li>
     * </ul>
     *
     * <p>为什么随机：固定一句每次唤醒都一样，听多了像复读机。多候选随机，应答更自然。
     * 候选都已在 {@link #match} 的预录库里，保证能命中 {@code asset://} 内置音频、零延迟。
     *
     * @param source 唤醒来源（WakeState.SOURCE_VOICE 等）
     * @return 开场白台词，永不返回 null
     */
    public static String openingFor(String source) {
        String[] pool;
        if ("proximity".equals(source)) {
            // 早晨（08:01–10:30）用「早上好/你来了」那组，其余时间用「你回来啦」那组。
            // 墙钟不可信时 Clock.minuteOfDay() 返回 -1，落到普通那组（宁可按平时说，不说错话）。
            int m = Clock.minuteOfDay();
            pool = (m >= MORNING_START_MIN && m < MORNING_END_MIN)
                    ? MORNING_PROXIMITY_OPENERS : PROXIMITY_OPENERS;
        } else if ("presence".equals(source)) {
            pool = PRESENCE_OPENERS;
        } else {
            pool = VOICE_OPENERS;
        }
        return pool[RANDOM.nextInt(pool.length)];
    }
}
