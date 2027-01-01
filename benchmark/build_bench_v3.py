"""Build the frozen Phase 0 corpus with WSL Python and pypinyin 0.55.0."""
import hashlib
import json
import re
from collections import Counter, defaultdict
from pathlib import Path

import pypinyin
from pypinyin import lazy_pinyin

ROOT = Path(__file__).resolve().parent
OUT = ROOT / "datasets/zh_ime_bench_v3"
inventory = (ROOT.parent / "fcitx5-android/rust/crates/nona-pinyin/src/syllable.rs").read_text()
VALID = set(re.findall('"([a-z]+)"', inventory.split('pub const VALID_SYLLABLES')[1].split('];')[0]))
T9 = str.maketrans("abcdefghijklmnopqrstuvwxyz", "22233344455566677778889999")
rows = []
used = set()


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def syllables(text):
    py = [s.lower() for s in lazy_pinyin(text, errors=lambda s: list(s))]
    # Context-specific readings missed by the default phrase dictionary.
    for phrase, reading in {"长上下文": "chang", "都会": "dou", "给水降温": "gei",
                            "还愿意": "hai"}.items():
        if phrase in text:
            py[text.index(phrase)] = reading
    if text.endswith("利率上行"):
        py[-1] = "xing"
    return py


def add(domain, bucket, text, *, group=None, source="curated", left="", kind="full",
        t9_only=False, cuts=(), noise=None):
    py = syllables(text)
    q = "".join(py)
    if kind == "initial":
        q = "".join(s[0] for s in py)
    elif kind == "mixed_abbrev":
        q = "".join(py[:2]) + "".join(s[0] for s in py[2:])
    digits = q.translate(T9)
    group = group or digest(text)[:16]
    inputs = []
    for layout in (["t9"] if t9_only or noise else ["qwerty", "t9"]):
        keys = q if layout == "qwerty" else digits
        inputs.append(dict(layout=layout, keys=keys, kind=layout+"_abbrev" if kind=="initial" else kind))
    row = dict(schema_version=3, id=f"{domain}_{len(rows)+1:04}", group_id=group,
               source=source, domain=domain, bucket=bucket, reference=text, syllables=py,
               context=dict(left=left), inputs=inputs, is_noise=bool(noise))
    if noise:
        if noise == "adjacent":
            i = len(py[0])
            new = digits[i].translate(str.maketrans("23456789", "32549856"))
        else:
            i = next(len("".join(py[:j])) + k for j, syl in enumerate(py)
                     for k in range(1, len(syl)-1) if syl[k] in "aeiouv")
            new = ""
        inputs[0]["keys"] = digits[:i] + new + digits[i+1:]
        row.update(noise=noise, clean_t9=digits, edit_offset=i)
    if cuts:
        row["preferred_prefixes"] = [
            dict(text=text[:n], consume_end_qwerty=len("".join(py[:n])),
                 consume_end_t9=len("".join(py[:n]).translate(T9))) for n in cuts]
        row["events"] = [dict(type="type"), dict(type="checkpoint", stage="before"),
                         dict(type="select_text", text=text[:cuts[0]]),
                         dict(type="checkpoint", stage="after")]
    rows.append(row)
    used.add(text)
    return row


# Each line is a contrast set. T9-only sets may have distinct spellings.
contrasts = """
陕西省会是:西安 我还没准备好你:先
请给我一份实施:方案 这种做法令人:反感
这孩子真有:劲儿 提高效率:进而
会议开始的:时间 一起突发:事件 理论联系:实践
这件事我:其实 给我们带来:启示 骑马的:骑士
学习科学:知识 我没有生气我:只是 等待上级:指示
这个词是什么:意思 检查发现:疑似
展望美好:未来 这辆电车是:蔚来
成立一家新:公司 处理好个人和集体的关系要分清:公私
戴耳机听:音乐 远处传来歌声我:隐约
请听我的:解释 这张桌子很:结实
这是一封:电子 我想到一个好:点子
球队整体:实力 保护眼睛和:视力 下面是代码:示例
明天开始:正式 消息得到:证实
请把注意力:集中 子弹准确:击中
我爱:你 还有三百:米
真是太:好 山峰很:高 衣服晒:干
答案就:是 数到:十 有件小:事 我想试一:试
一台计算:机 一年:级 你有:几 住在家:里
这座城市的:历史 工程前后:历时
需要更多的:支持 画线用的:直尺
他为人很:老实 我们的语文:老师
他们正在打电话:联系 多做听力:练习
坐下来好好:休息 在大学:修习
给客户发:邮件 点击鼠标:右键
还有一堆家庭:作业 大雨下在:昨夜
穿一双新:鞋子 用铅笔:写字
公司通知大家周末:加班 站在船的:甲板
别忘了带上门:钥匙 如果换成我:要是
保护自己的:权利 我会尽:全力
请提出宝贵:意见 我买了:一件
遇到一个:问题 说明文是一种:文体
去附近的:公园 这一年是:公元
看得很:清楚 把杂草:清除
这个项目很:重要 医生开了几副:中药
数据还要继续:收集 我的新:手机
明天有:大雨 五:大于
换一种表达:方式 房地产市场简称:房市
扫码完成:支付 穿上校服和:制服
听妈妈讲:故事 今天开盘的:股市
收到生日:礼物 走进院子的:里屋
老师准备:上课 这个成绩还算:尚可
大小刚好很:合适 不知道他:何时
有丰富的工作:经历 他是部门:经理
请填写收件:地址 大家联合起来:抵制
谢谢你的:建议 搭建一座:简易
一段难忘的:回忆 马上开个:会议
注意个人:卫生 故事接近:尾声
我们要遵守:规则 追究责任叫:归责
价格出现了上涨的:趋势 他因为年迈而:去世
河边有一棵:树 请从头开始:数
我家的宠物是:猫 我买了一顶草:帽
太阳从东方升:起 下象:棋
一朵鲜:花 请说普通:话
今天又下:雨 我想学英:语
早上刷:牙 小树发了新:芽
我在读一本:书 这场球不能:输
我收到一封:信 他有一颗善良的:心
我想喝杯:茶 这件事要仔细:查
远处有一座:山 把文件删一:删
请给我一杯:酒 一二三四五六七八:九
我看见一只:鹿 沿着这条:路
我想吃白:饭 不要再:犯
蓝天白:云 批准就是应:允
我用铅笔:画 冰雪正在融:化
我非常想:睡 他在交个人所得:税
已经到:期 打开油:漆
这个人的年:龄 温度降到:零
这杯水有点:凉 仓库里存了很多:粮
请你帮个:忙 夜色苍:茫
妈妈正在做:菜 请你随便:猜
比上次好得:多 美丽的花:朵
厨师正在切:肉 我喜欢温:柔
我想回到故:乡 这朵花很:香
过生日点蜡:烛 山里长满了:竹
这双鞋有点:小 他听完哈哈大:笑
真的非常感:谢 我喜欢吃螃:蟹
这匹马跑得很:快 使用一次性竹:筷
打开窗户通:风 一只蜜:蜂
我在银行存:钱 请往:前
报纸上登了新:诗 衣服淋:湿
我爱我的:家 这道题用:加
天气预报明天有:雪 去大学上:学
池塘里有条:鱼 还剩少许结:余
这件衣服很:贵 把东西放进衣:柜
他是我的哥:哥 我想唱一首:歌
我家附近有条:河 大家要讲:和
晴朗的一:天 请再给我:添
路边种着一棵:松 请把礼物寄:送
我每天坐公:交 小朋友摔了一:跤
请问您贵:姓 天上有颗:星
他今年十:岁 玻璃摔:碎
"""

for i, line in enumerate(contrasts.strip().splitlines()):
    members = [p.split(":") for p in line.split()]
    qs = {"".join(syllables(word)) for _, word in members}
    assert len({q.translate(T9) for q in qs}) == 1, line
    for left, word in members:
        add("contextual", "head" if len(word) == 1 else "mid", word,
            group=f"contrast_{i}", left=left, t9_only=len(qs) > 1)

chat = """
不好意思 今天怎么样 没关系 对不起 谢谢你 不客气 没问题 可以吗 你在哪 我到了
等一下 等我一下 我知道了 早点休息 路上小心 晚安啦 我也是 真的吗 太好了 你还好吗
吃饭了吗 下班了吗 你在干嘛 好久不见 最近怎么样 明天见 回头见 一会见 没事吧 别担心
好好吃饭 记得喝水 注意安全 早点回来 我马上到 我出门了 已经到家 快到了 马上回来 稍等一下
先这样吧 下次再说 我想想看 我不确定 你觉得呢 随便都行 看情况吧 真的很棒 辛苦了 麻烦你了
收到谢谢 好的好的 早上好 下午好 晚上好 祝你好运 生日快乐 新年快乐 周末愉快 天天开心
我想你了 有空吗 有时间吗 在忙吗 怎么回事 怎么办呢 没想到 不知道 没听清 再说一遍
不用了 不用担心 你先去吧 你先吃吧 我先走了 我先睡了 改天再约 一起走吧 一起吃饭 过来一下
帮我看看 发给我吧 电话联系 保持联系 记得带伞 我在楼下 快点回来 到了告诉我 我没看见 再等一会
今天好热 外面好冷 有点累了 我饿了 我也想去 好想回家 什么时候 几点出发 现在出发 明天再聊
""".split()
for text in chat:
    add("colloquial", "head", text)

# Bars mark acceptable phrase boundaries, not character-based key offsets.
phrases = """
今天|天气|怎么样 明天|早上|九点开会 今天|晚上|吃什么 下班|一起|去吃火锅
今天|下午|有时间吗 明天|晚上|一起吃饭 周末|一起|去看电影 晚上|回家|注意安全
明天|中午|吃点什么 今天|中午|一起吃饭 下周|一早|我们出发 明天|上午|有个会议
最近|工作|还顺利吗 今天|工作|有点忙 现在|可以|说话吗 晚上|记得|早点睡
我们|一起|出去走走 你们|准备|什么时候出发 大家|记得|准时参加 朋友|今天|要来我家
妈妈|今天|做了什么 爸爸|明天|几点回来 这边|天气|特别好 外面|好像|要下雨了
麻烦|帮我|拿一下快递 请问|附近|有超市吗 现在|出发|来得及吗 到家|以后|给我打电话
老师|今天|布置了作业 这次|考试|感觉怎么样 明年|春节|回家过年 今年|夏天|特别热
今晚|一起|打游戏吗 早上|起来|先喝水 最近|身体|怎么样 明天|记得|带身份证
我们|已经|到机场了 他们|正在|开会讨论 这里|附近|有地铁吗 这个|问题|怎么解决
手机|电量|快用完了 电脑|突然|打不开了 刚才|有人|给你打电话 最近|一直|在下雨
明天|可能|会下大雪 中午|休息|一个小时 现在|感觉|好多了 下次|有空|一起出来玩
周六|早上|去打篮球 周日|下午|去图书馆 会议|时间|改到明天 项目|进度|怎么样了
早餐|想吃|什么东西 午饭|已经|准备好了 晚饭|吃完|出去散步 最近|有点|睡不着觉
今天|心情|特别好 这家|餐厅|味道不错 电影|结束|以后去哪里 车票|已经|买好了
昨天|晚上|没睡好 明天|需要|早点起床 今天|路上|有点堵车 早上|出门|忘带钥匙
下班|以后|去健身房 晚上|需要|加班吗 我们|准备|出发了 公司|楼下|有家咖啡店
现在|开始|上课了 这次|旅行|非常愉快 以后|记得|常联系 希望|明天|是个好天气
今天|学习|了新知识 晚上|一起|去唱歌 同事|今天|请假了 你们|先去|不用等我
大家|周末|有什么安排 现在|已经|很晚了 出门|之前|检查一下 我们|还是|明天再说吧
图书馆|几点关门 电影院|附近有停车场吗 火车站|怎么走比较快 办公室|里面有人吗
星期天|我们去公园 星期五|晚上有空吗 对不起|我来晚了 没关系|下次再来
好朋友|从外地回来了 幼儿园|今天放假了 公交车|还有多久到 地铁站|就在前面
下一站|在哪里换车 明天|下午|早点回来 今天|晚上|不用等我 周末|打算|去哪里玩
这个|消息|是真的吗 快递|今天|能送到吗 晚上|回来|带点水果 最近|有什么|好看的电影
""".split()
longs = []
for phrase in phrases:
    parts = phrase.split("|")
    text = "".join(parts)
    cuts = [len("".join(parts[:i])) for i in range(1, len(parts)) if len("".join(parts[:i])) <= 4]
    add("long_prefix_interaction", "head" if len(text) <= 7 else "mid", text, cuts=cuts)
    longs.append(text)

for text in chat + longs[:20]:
    add("abbrev", "head", text, kind="initial")
for text in ["今天怎么样"] + longs[20:79]:
    add("abbrev", "head", text, kind="mixed_abbrev")

entities = """
具身智能 深度求索 端侧推理 智能体 多模态大模型 低空经济 首发经济 鸿蒙原生 黑神话悟空 固态电池
情绪价值 松弛感 智驾系统 算力集群 商业航天 预制菜 机器人马拉松 人形机器人 量子计算 脑机接口
通义千问 豆包大模型 混元大模型 文心一言 讯飞星火 智谱清言 元宝助手 可灵视频 小艺助手 夸克网盘
智能眼镜 端侧大模型 车路云一体化 辅助驾驶 无人驾驶出租车 飞行汽车 换电站 增程式电动汽车 全固态电池 超快充
机器狗 灵巧手 世界模型 推理模型 开源模型 强化学习 蒸馏模型 向量数据库 提示词工程 长上下文
深度思考 算力中心 国产芯片 光刻机 卫星互联网 可回收火箭 空间计算 数字孪生 低空物流 新质生产力
谷子经济 银发经济 冰雪经济 文旅消费 国补政策 以旧换新 即时零售 无人配送 非遗文创 短剧出海
小米汽车 理想汽车 问界汽车 小鹏汽车 比亚迪海豹
""".split()
for i, term in enumerate(entities):
    add("modern_entities", "tail_oov", term)
    query = ["最近大家都在讨论", "我想了解一下", "介绍一下", "帮我查查", "聊聊"][i % 5]
    add("modern_entities", "tail_oov", query+term, group=digest(term)[:16])

mixed = """
用Python写代码 查一下API文档 iPhone续航 GPU显存不够 DeepSeek模型 连上WiFi 电脑装Linux 打开Chrome 导出PDF文件 Excel表格
修改Word文档 做个PPT 这个Bug修了吗 重启Windows 更新Android系统 用Mac办公 连接USB设备 蓝牙耳机连不上iPad 安装VSCode 打开GitHub
上传到GitLab 学习Java编程 运行SQL查询 用Docker部署 检查HTTP请求 配置HTTPS证书 把JSON转成表格 下载CSV文件 发送邮件到Gmail 注册QQ账号
登录微信PC版 看一下CPU占用 换个SSD硬盘 装个App 手机没有SIM卡 设置VPN连接 清理Safari缓存 打开GPS定位 AI生成图片 看看NBA比赛
使用ChatGPT搜索 调用OpenAI接口 试试Gemini模型 使用Claude写作 训练LLM模型 部署Qwen 开源AI工具 查看Token余额 检查DNS配置 修改IP地址
打开YouTube视频 在Steam买游戏 使用Zoom开会 收到一条SMS 照片保存为PNG 格式改为JPEG 制作GIF动图 网页HTML源码 调整CSS样式 学习JavaScript
下载Node安装包 使用React开发 用Rust写程序 用Kotlin开发安卓 在Ubuntu上运行 更新iOS系统 查一下SDK版本 安装APK文件 打开NFC功能 设置FaceID
用TypeScript重写 添加Git分支 查看Redis日志 清空MySQL缓存 使用RAG检索 连接HDMI线 修改BIOS设置 购买MacBook电脑 AirPods没电了 今天的KPI
""".split()
for i, text in enumerate(mixed):
    add("mixed_zh_en", "mid" if i < 40 else "tail_oov", text)


def sample(domain, filename, n):
    # Balance short, medium and long clauses without cutting inside a word.
    strata = defaultdict(list)
    source_id = None
    for line in (ROOT / "raw" / filename).read_text().splitlines():
        if line.startswith("链接："):
            source_id = digest(line)[:16]
        for text in re.findall("[一-龥]{4,}", line):
            if len(text) <= 14 and text not in used and set(syllables(text)) <= VALID:
                strata[len(text)].append((digest(text), text, source_id or digest(line)[:16]))
                used.add(text)
    for length, pool in strata.items():
        sources = defaultdict(list)
        for item in sorted(pool):
            sources[item[2]].append(item)
        strata[length] = []
        while any(sources.values()):
            for queue in sources.values():
                if queue:
                    strata[length].append(queue.pop())
        strata[length].reverse()
    selected = []
    while len(selected) < n and any(strata.values()):
        for length in sorted(strata):
            if strata[length] and len(selected) < n:
                _, text, group = strata[length].pop()
                selected.append(add(domain, "mid", text, group=group, source=filename))
    return selected


written = sample("written", "public_articles_2026-12-14.txt", 450)
spoken = sample("colloquial", "zhihu_hotlist_2026-11-18.txt", 400)
eligible = [r for r in spoken if any(set(s[1:-1]) & set("aeiouv") for s in r["syllables"])]
for i, base in enumerate(eligible[:100]):
    add("t9_light_noise", "noise_track", base["reference"], group=base["group_id"],
        source=base["source"], t9_only=True, noise="adjacent" if i % 2 else "omission")

# Place whole source groups in five folds, balancing row counts per source.
groups = Counter(r["group_id"] for r in rows)
sources = defaultdict(set)
for row in rows:
    sources[row["source"]].add(row["group_id"])
dev = set()
for source_groups in sources.values():
    sizes = [0] * 5
    for group in sorted(source_groups, key=lambda g: (-groups[g], digest(g))):
        fold = sizes.index(min(sizes))
        sizes[fold] += groups[group]
        if fold == 0:
            dev.add(group)
ids = set()
contrasts_by_layout = defaultdict(list)
for row in rows:
    row["split"] = "dev" if row["group_id"] in dev else "test"
    assert row["id"] not in ids
    ids.add(row["id"])
    text, py = row["reference"], row["syllables"]
    assert len(py) == len(text) and all(re.fullmatch("[2-9]+", v["keys"]) if v["layout"] == "t9" else re.fullmatch("[a-z]+", v["keys"]) for v in row["inputs"])
    for ch, syl in zip(text, py):
        assert syl in VALID or (ch.isascii() and ch.lower() == syl), (text, syl)
    keys = {v["layout"]: v["keys"] for v in row["inputs"]}
    if row["domain"] == "abbrev":
        full_count = 2 if row["inputs"][0]["kind"] == "mixed_abbrev" else 0
        assert keys["qwerty"] == "".join(s if i < full_count else s[0] for i, s in enumerate(py))
    if not row["is_noise"]:
        assert keys.get("qwerty", "".join(py)).translate(T9) == keys["t9"]
    else:
        i = row["edit_offset"]
        clean = row["clean_t9"]
        assert clean == "".join(py).translate(T9)
        if row["noise"] == "adjacent":
            a, b = (divmod(int(s[i])-1, 3) for s in [clean, keys["t9"]])
            assert sum(abs(x-y) for x, y in zip(a, b)) == 1
        else:
            assert "".join(py)[i] in "aeiouv" and keys["t9"] == clean[:i] + clean[i+1:]
    if row["domain"] == "contextual":
        for layout, value in keys.items():
            contrasts_by_layout[row["group_id"], layout].append((value, text, row["context"]["left"]))
    for cut in row.get("preferred_prefixes", []):
        p = cut["text"]
        assert 6 <= len(text) <= 14 and text.startswith(p) and 2 <= len(p) <= 4
        q = "".join(py[:len(p)])
        for layout, value in keys.items():
            end = cut["consume_end_"+layout]
            assert value[:end] == (q if layout == "qwerty" else q.translate(T9)) and end < len(value)
for group in contrasts_by_layout.values():
    assert len(group) >= 2 and len({v[0] for v in group}) == 1
    assert len({v[1] for v in group}) == len({v[2] for v in group}) == len(group)
assert len({g for g, _ in contrasts_by_layout}) >= 80
assert len(eligible) >= 100 and len(written) >= 400 and len(spoken) == 400
assert 1600 <= len(rows) <= 2000
data = "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":"))+"\n" for r in rows)
OUT.with_suffix(".jsonl").write_bytes(data.encode())
stats = {k: Counter(r[k] for r in rows) for k in ("domain", "bucket", "split", "source")}
stats.update(schema_version=3, count=len(rows), pypinyin=pypinyin.__version__,
             sha256=digest(data), groups=len(groups), dev_groups=len(dev),
             layouts=Counter(v["layout"] for r in rows for v in r["inputs"]))
summary = json.dumps(stats, ensure_ascii=False, indent=2, sort_keys=True)
OUT.with_suffix(".meta.json").write_text(summary+"\n")
print(summary)

