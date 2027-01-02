package online.rayf.nonaime.input.candidates

/**
 * Curated offline semantic Emoji catalog shared by:
 * 1. Candidate-bar Emoji prediction (matching Chinese candidates, pinyin, and English words across T9/26-key/Shuangpin/EN).
 * 2. Offline Emoji search inside the Emoji picker panel.
 */
object OfflineEmojiCatalog {

    fun warmup() {
        entries
        zhExactIndex
        pyExactIndex
        enExactIndex
    }

    data class Entry(
        val emoji: String,
        val zhKeywords: Array<String>,
        val pyKeywords: Array<String>,
        val enKeywords: Array<String>
    )

    private fun e(
        emoji: String,
        zh: String,
        py: String,
        en: String
    ): Entry = Entry(
        emoji = emoji,
        zhKeywords = if (zh.isEmpty()) emptyArray() else zh.split(',').toTypedArray(),
        pyKeywords = if (py.isEmpty()) emptyArray() else py.split(',').toTypedArray(),
        enKeywords = if (en.isEmpty()) emptyArray() else en.split(',').toTypedArray()
    )

    val entries: List<Entry> = listOf(
        // Smileys & Emotions
        e("😊", "开心,高兴,微笑,愉快,满意,害羞", "kaixin,gaoxing,weixiao,yukuai", "happy,smile,glad,blush"),
        e("😄", "哈哈,大笑,乐,笑,爽,快乐", "haha,daxiao,xiao,kuaile", "grin,laugh,joy"),
        e("😂", "笑哭,哈哈哈,笑死,太好笑了,破防,爆笑,好笑", "xiaoku,hahaha,xiaosi,haoxiao", "lol,lmao,haha,tears"),
        e("🤣", "笑死我了,狂笑,满地打滚,哈哈哈哈", "xiaosiwole,kuangxiao", "rofl,hilarious"),
        e("😅", "汗,尴尬,擦汗,苦笑,笑死,勉强", "han,ganga,cahan,kuxiao", "sweat,awkward,phew"),
        e("😉", "眨眼,挤眼,懂的,暗示", "zhayan,jiyan", "wink"),
        e("😍", "花痴,喜欢,爱了,心动,好美,真香", "huachi,xihuan,aile,xindong", "love,crush,hearteyes"),
        e("🥰", "爱你,么么哒,甜,暖心,幸福,贴贴", "aini,memeda,tian,xingfu,tietie", "adore,lovely,sweet"),
        e("😘", "亲亲,飞吻,么么,晚安", "qinqin,feiwen,meme", "kiss,muah"),
        e("😋", "好吃,馋,美味,真香,干饭", "haochi,chan,meiwei,ganfan", "yum,yummy,delicious"),
        e("😜", "调皮,吐舌,搞怪,嘻嘻", "tiaopi,tushe,gaoguai,xixi", "cheeky,tongue,playful"),
        e("🤔", "思考,想想,疑惑,为什么,沉思,嗯", "sikao,xiangxiang,yihuo,chensi", "think,thinking,hmm,wonder"),
        e("🫡", "敬礼,收到,明白,遵命,致敬,好的", "jingli,shoudao,zhijing", "salute,roger,sir"),
        e("🤫", "嘘,保密,安静,小声,别说话", "xu,baomi,anjing", "shh,quiet,secret"),
        e("🤭", "偷笑,捂嘴,不好意思,害羞", "touxiao,wuzui", "giggle,oops"),
        e("😏", "坏笑,得意,哼,滑稽,懂了", "huaixiao,deyi,huaji", "smirk,sly"),
        e("😒", "无语,嫌弃,切,白眼,不屑", "wuyu,xianqi,buxie", "unamused,meh"),
        e("🙄", "翻白眼,白眼,无语,服了", "fanbaiyan,baiyan,fule", "eyeroll,whatever"),
        e("😬", "尴尬,嘶,露齿,紧张", "si,jinzhang", "grimace,yikes"),
        e("😮‍💨", "叹气,累了,呼,松一口气", "tanqi,leile", "sigh,relief,exhale"),
        e("😌", "放心,安心,舒心,佛系", "fangxin,anxin,foxi", "relieved,peaceful"),
        e("😴", "睡觉,困,晚安,睡了,犯困,打瞌睡", "shuijiao,kun,wanan,shuile", "sleep,sleepy,zzz,goodnight"),
        e("😪", "困了,累,疲惫,想睡", "kunle,pibei,xiangshui", "tired,drowsy"),
        e("🤤", "流口水,馋了,想吃", "liukoushui,chanle", "drool,hungry"),
        e("😷", "口罩,生病,感冒,发烧", "kouzhao,shengbing,ganmao", "mask,sick,flu"),
        e("🤒", "发烧,病了,不舒服", "fashao,bingle", "fever,ill"),
        e("🤧", "打喷嚏,感冒,鼻涕", "dapenti,biti", "sneeze,cold"),
        e("🥵", "好热,热死了,太热了,烫", "haore,resile,tairele", "hot,sweating"),
        e("🥶", "好冷,冷死了,冻死了,太冷了", "haoleng,lengsile,dongsile", "cold,freezing"),
        e("🤯", "炸裂,震撼,头炸了,离谱,震惊", "zhalie,zhenhan,lipu,zhenjing", "mindblown,shocked,wow"),
        e("🥳", "庆祝,派对,生日快乐,恭喜,撒花", "qingzhu,paidui,shengrikuaile,gongxi,sahua", "party,celebrate,congrats"),
        e("😎", "酷,帅,墨镜,大佬,牛,稳", "ku,shuai,mojing,dalao", "cool,sunglasses,boss"),
        e("🤓", "学霸,眼镜,极客,代码", "xueba,yanjing,jike", "nerd,geek"),
        e("🥺", "委屈,求求,拜托,可怜,呜呜", "weiqu,qiuqiu,baituo,kelian", "pleading,please,puppy"),
        e("🥹", "感动,泪目,谢谢,破防了", "gandong,leimu", "touched,teary,grateful"),
        e("😳", "脸红,害羞,惊讶,啊这", "lianhong,jingya,azhe", "flushed,shy,blush"),
        e("😱", "吓死,惊恐,天哪,卧槽,救命", "xiasi,jingkong,tianna,jiuming", "scream,omg,scared"),
        e("😢", "难过,伤心,哭,委屈,流泪", "nanguo,shangxin,ku,liulei", "sad,cry,tear"),
        e("😭", "大哭,呜呜呜,泪奔,哭死,崩溃,难受", "daku,wuwuwu,leiben,kusi,bengkui,nanshou", "sob,crying,waa"),
        e("😤", "生气,气死,哼,傲娇", "shengqi,qisi,heng", "huff,triumph,mad"),
        e("😡", "愤怒,气死了,火大,怒,烦死了", "fennu,qisile,huoda,fansile", "angry,rage,furious"),
        e("🤬", "骂人,气炸,脏话", "maren,qizha", "cursing,swear"),
        e("😈", "恶魔,坏笑,邪恶", "emo,xiee", "devil,evil"),
        e("💀", "骷髅,死了,完蛋,社死", "kulou,sile,wandan,shesi", "skull,dead"),
        e("💩", "便便,大便,屎,拉屎,狗屎", "bianbian,dabian,shi,lashi", "poop,shit"),
        e("🤡", "小丑,竟是我自己", "xiaochou", "clown"),
        e("👻", "鬼,幽灵,万圣节,吓人", "gui,youling,wanshengjie", "ghost,boo"),
        e("🤖", "机器人,人工智能,AI,自动化", "jiqiren,rengongzhineng", "robot,bot,ai"),
        e("🙈", "捂眼,没眼看,非礼勿视,害羞", "wuyan,meiyankan", "see_no_evil,shy"),
        e("❤️", "爱心,红心,心,爱你,喜欢,比心,爱", "aixin,hongxin,xin,bixin,ai", "heart,love,redheart"),
        e("💕", "双心,心动,恋爱,甜蜜", "shuangxin,lianai", "hearts,romance"),
        e("💔", "心碎,失恋,扎心,伤心", "xinsui,shilian,zhaxin", "heartbreak,broken"),
        e("💯", "满分,100分,完美,必须的,稳", "manfen,wanmei", "100,perfect,hundred"),
        e("💢", "青筋,生气,暴躁", "qingjin,baozao", "anger"),
        e("💥", "爆炸,炸了,爆", "baozha,zhale", "boom,explosion"),
        e("💤", "睡觉,打呼,困,晚安", "dahu", "zzz,sleep"),

        // Gestures & People
        e("👍", "点赞,赞,棒,好棒,厉害,优秀,牛逼,牛,顶,强,可以", "dianzan,zan,bang,lihai,youxiu,niubi", "thumbsup,like,good,great,nice,awesome"),
        e("👎", "踩,差评,不行,弱,菜", "cai,chaping,buxing", "thumbsdown,dislike,bad"),
        e("👌", "好的,没问题,行,OK,妥妥的,收到", "haode,meiwenti,xing,tuotuode", "ok,okay,fine,sure"),
        e("✌️", "耶,剪刀手,胜利,比耶", "ye,jiandaoshou,shengli,biye", "peace,victory,yeah"),
        e("👏", "鼓掌,拍手,掌声,厉害,精彩,恭喜", "guzhang,paishou,zhangsheng,jingcai", "clap,applause,bravo"),
        e("🙏", "拜托,感谢,谢谢,祈祷,求,保佑,辛苦了,多谢", "baituo,ganxie,xiexie,qidao,baoyou,xinkule,duoxie", "pray,thanks,thankyou,please"),
        e("🤝", "握手,合作,成交,达成,你好", "woshou,hezuo,chengjiao", "handshake,deal,agree"),
        e("💪", "加油,努力,肌肉,强壮,冲,冲鸭,奥利给", "jiayou,nuli,jirou,qiangzhuang,chong,aoligei", "muscle,strong,fighting,flex"),
        e("👋", "挥手,再见,拜拜,你好,嗨,哈喽", "huishou,zaijian,baibai,nihao,hai,halou", "wave,hi,hello,bye,goodbye"),
        e("🫶", "比心,爱你,感谢", "bixin", "heart_hands"),
        e("🎉", "庆祝,恭喜,撒花,太棒了,成功,生日快乐,新年快乐", "qingzhu,gongxi,sahua,chenggong,xinniankuaile", "tada,party,congrats,celebrate"),
        e("✨", "闪亮,星星,亮晶晶,精致,魔法,完美", "shanliang,xingxing,jingzhi,mofa", "sparkles,shiny,magic"),
        e("🔥", "火,热门,爆火,太强了,燃,牛逼,热", "huo,remen,baohuo,ran", "fire,hot,lit,flame"),
        e("👀", "看,围观,吃瓜,瞅瞅,盯,眼睛", "kan,weiguan,chigua,chouchou,yanjing", "eyes,look,watch,peek"),
        e("🤦", "捂脸,无语,服了,叹气,崩不住", "wulian", "facepalm"),
        e("🤷", "摊手,不知道,没办法,随便,无奈", "tanshou,buzhidao,meibanfa,suibian,wunai", "shrug,dunno"),
        e("🏃", "跑步,跑,快跑,溜了,撤了,运动", "paobu,pao,kuaipao,liule,yundong", "run,running,escape"),
        e("🧑‍💻", "程序员,写代码,加班,开发,码农,电脑", "chengxuyuan,xiedaima,jiaban,kaifa,manong", "coder,developer,programming"),

        // Animals & Nature
        e("🐶", "狗,狗狗,小狗,汪,修勾,犬", "gou,gougou,xiaogou,wang,xiugou", "dog,puppy,doge"),
        e("🐱", "猫,猫咪,小猫,喵,橘猫", "mao,maomi,xiaomao,miao", "cat,kitty,meow"),
        e("🐼", "熊猫,大熊猫,国宝", "xiongmao,daxiongmao,guobao", "panda"),
        e("🐰", "兔子,小兔,兔", "tuzi,xiaotu", "rabbit,bunny"),
        e("🐷", "猪,小猪,猪猪,蠢", "zhu,xiaozhu,zhuzhu", "pig,piggy"),
        e("🐵", "猴子,猴,猩猩", "houzi,hou", "monkey"),
        e("🐻", "熊,小熊,泰迪", "xiong,xiaoxiong", "bear"),
        e("🦊", "狐狸,狐", "huli", "fox"),
        e("🦁", "狮子,狮", "shizi", "lion"),
        e("🐯", "老虎,虎", "laohu", "tiger"),
        e("🐮", "牛,奶牛,牛马", "niu,nainiu,niuma", "cow,bull"),
        e("🐴", "马,小马", "ma,xiaoma", "horse"),
        e("🐔", "鸡,小鸡,公鸡,菜", "ji,xiaoji", "chicken"),
        e("🐧", "企鹅,小企鹅", "qie,xiaoqie", "penguin"),
        e("🦆", "鸭子,鸭,冲鸭", "yazi,ya", "duck"),
        e("🐸", "青蛙,蛙,呱", "qingwa,wa", "frog"),
        e("🐉", "龙,神龙,中国龙", "long,shenlong", "dragon"),
        e("🐟", "鱼,摸鱼,小鱼,咸鱼", "yu,moyu,xiaoyu,xianyu", "fish"),
        e("🦋", "蝴蝶,蝶", "hudie", "butterfly"),
        e("🌹", "玫瑰,玫瑰花,花,送花,浪漫", "meigui,meiguihua,hua,songhua,langman", "rose,flower"),
        e("🌸", "樱花,花朵,春天,粉色", "yinghua,huaduo,chuntian", "cherryblossom,sakura,flower"),
        e("🌻", "向日葵,葵花,阳光", "xiangrikui,yangguang", "sunflower"),
        e("🍀", "四叶草,幸运,好运,草", "siyecao,xingyun,haoyun", "clover,lucky"),
        e("🌵", "仙人掌,沙漠", "xianrenzhang", "cactus"),
        e("🌳", "树,大树,森林,环保", "shu,dashu,senlin", "tree,forest"),

        // Food & Drink
        e("☕", "咖啡,拿铁,美式,早八,提神,下午茶", "kafei,natie,meishi,zaoba,xiawucha", "coffee,cafe,latte"),
        e("🧋", "奶茶,波霸,珍珠奶茶,喝奶茶", "naicha,boba,zhenzhunaicha", "boba,milktea,bubbletea"),
        e("🍵", "茶,绿茶,喝茶,抹茶", "cha,lvcha,hecha,mocha", "tea,matcha"),
        e("🍺", "啤酒,干杯,喝酒,微醺,酒", "pijiu,ganbei,hejiu,jiu", "beer,cheers,drink"),
        e("🍻", "干杯,碰杯,聚餐,喝酒", "ganbei,pengbei,jucan", "cheers,beers"),
        e("🍷", "红酒,葡萄酒,干杯", "hongjiu,putaojiu", "wine"),
        e("🍚", "米饭,吃饭,干饭,饭", "mifan,chifan,ganfan,fan", "rice,meal,eat"),
        e("🍜", "面条,拉面,吃面,泡面,螺蛳粉,粉", "miantiao,lamian,chimian,paomian", "noodles,ramen"),
        e("🍲", "火锅,汤,炖菜,吃火锅", "huoguo,tang,chihuoguo", "hotpot,stew"),
        e("🥟", "饺子,水饺,锅贴,冬至", "jiaozi,shuijiao,dongzhi", "dumpling"),
        e("🍔", "汉堡,麦当劳,肯德基,快餐", "hanbao,maidanglao,kendeji", "burger,hamburger"),
        e("🍟", "薯条,炸鸡", "shutiao,zhaji", "fries"),
        e("🍕", "披萨,比萨", "pisa,bisa", "pizza"),
        e("🍗", "鸡腿,炸鸡,烤鸡,加鸡腿,吃肉", "jitui,zhaji,kaoji,jiajitui", "chickenleg,drumstick"),
        e("🥩", "牛排,烤肉,吃肉,肉", "niupai,kaorou,chirou", "steak,meat"),
        e("🍣", "寿司,日料,刺身", "shousi,riliao", "sushi"),
        e("🎂", "生日,蛋糕,生日快乐,庆祝", "shengri,dangao,shengrikuaile", "birthday,cake"),
        e("🍰", "甜品,小蛋糕,下午茶,甜点", "tianpin,tiandian", "shortcake,dessert"),
        e("🍦", "冰淇淋,雪糕,甜筒,冰激凌", "bingqilin,xuegao,tiantong", "icecream"),
        e("🍉", "西瓜,吃瓜,夏天", "xigua,chigua,xiatian", "watermelon"),
        e("🍎", "苹果,水果,平安", "pingguo,shuiguo,pingan", "apple,fruit"),
        e("🍓", "草莓,水果", "caomei", "strawberry"),
        e("🍑", "桃子,水蜜桃", "taozi,shuimitao", "peach"),
        e("🍇", "葡萄,提子", "putao,tizi", "grapes"),
        e("🍋", "柠檬,酸,酸了", "ningmeng,suan,suanle", "lemon,sour"),
        e("🌶️", "辣椒,辣,麻辣,川菜", "lajiao,la,mala", "chili,spicy"),
        e("🍫", "巧克力,甜", "qiaokeli", "chocolate"),

        // Weather, Travel & Places
        e("☀️", "太阳,晴天,早安,早上好,阳光,热", "taiyang,qingtian,zaoan,zaoshanghao,yangguang", "sun,sunny,morning"),
        e("🌙", "月亮,晚安,晚上好,夜,失眠", "yueliang,wanan,wanshanghao,shimian", "moon,night,goodnight"),
        e("⭐", "星星,收藏,好评,五星", "xingxing,shoucang,haoping", "star,favorite"),
        e("🌧️", "下雨,雨,雨天,暴雨", "xiayu,yu,yutian,baoyu", "rain,rainy"),
        e("❄️", "下雪,雪,雪花,冬天,冷", "xiaxue,xue,xuehua,dongtian", "snow,snowflake,winter"),
        e("🌈", "彩虹,雨后,好运", "caihong", "rainbow"),
        e("⚡", "闪电,雷,充电,快,效率", "shandian,lei,chongdian,kuai", "lightning,bolt,fast,flash"),
        e("🌊", "海浪,大海,冲浪,海边", "hailang,dahai,chonglang", "wave,ocean,sea"),
        e("🚗", "汽车,开车,打车,回家,堵车,车", "qiche,kaiche,dache,duche", "car,drive"),
        e("🚆", "高铁,火车,动车,出差,地铁", "gaotie,huoche,dongche,chuchai,ditie", "train,metro"),
        e("✈️", "飞机,航班,出差,旅游,旅行,起飞", "feiji,hangban,lvyou,lvxing,qifei", "plane,flight,travel"),
        e("🚀", "火箭,起飞,冲,发布,上线,加速", "huojian,qifei,fabu,shangxian,jiasu", "rocket,launch,ship"),
        e("🏠", "家,回家,在家,房子", "jia,huijia,zaijia,fangzi", "home,house"),
        e("🏢", "公司,上班,办公室,加班", "gongsi,shangban,bangongshi", "office,work,company"),
        e("🏥", "医院,看病,体检", "yiyuan,kanbing,tijian", "hospital"),
        e("🏫", "学校,上学,上课,校园", "xuexiao,shangxue,shangke", "school"),
        e("🌍", "地球,世界,全球,国际", "diqiu,shijie,quanqiu", "earth,world,globe"),
        e("⏰", "闹钟,时间,起床,提醒,准时", "naozhong,shijian,qichuang,tixing", "alarm,clock,time"),

        // Objects, Tech, Activities & Symbols
        e("📱", "手机,电话,联系,微信,消息", "shouji,dianhua,lianxi,weixin,xiaoxi", "phone,mobile,smartphone"),
        e("💻", "电脑,笔记本,工作,写代码,办公", "diannao,bijiben,gongzuo,bangong", "laptop,computer,mac"),
        e("⌨️", "键盘,打字,输入法", "jianpan,dazi,shurufa", "keyboard,typing"),
        e("🎧", "耳机,听歌,音乐,播客", "erji,tingge,yinyue", "headphones,music,audio"),
        e("🎵", "音乐,唱歌,听歌,歌", "yinyue,changge,ge", "music,song,note"),
        e("📷", "相机,拍照,摄影,照片", "xiangji,paizhao,sheying,zhaopian", "camera,photo"),
        e("🎬", "电影,看电影,视频,拍戏", "dianying,kandianying,shipin", "movie,film,cinema"),
        e("🎮", "游戏,打游戏,开黑,电竞,手柄", "youxi,dayouxi,kaihei,dianjing", "game,gaming,controller"),
        e("⚽", "足球,踢球,世界杯", "zuqiu,tiqiu", "soccer,football"),
        e("🏀", "篮球,打篮球,打球", "lanqiu,dalanqiu,daqiu", "basketball"),
        e("🏸", "羽毛球,打羽毛球", "yumaoqiu", "badminton"),
        e("🏆", "奖杯,冠军,第一,赢了,胜利", "jiangbei,guanjun,diyi,yingle", "trophy,winner,champion"),
        e("🎁", "礼物,送礼,惊喜,红包", "liwu,songli,jingxi", "gift,present"),
        e("🧧", "红包,发红包,新年,过年,恭喜发财", "hongbao,fahongbao,xinnian,guonian,gongxifacai", "redenvelope,hongbao"),
        e("💰", "钱,发财,赚钱,工资,奖金,买单", "qian,facai,zhuanqian,gongzi,jiangjin", "money,cash,rich,salary"),
        e("💸", "花钱,破产,吃土,剁手,贵", "huaqian,pochan,chitu,duoshou", "moneywings,broke,expensive"),
        e("📚", "学习,看书,读书,考试,复习,书", "xuexi,kanshu,dushu,kaoshi,fuxi,shu", "books,study,read"),
        e("📝", "笔记,记录,备忘,待办,作业,写", "biji,jilu,beiwang,daiban,zuoye", "memo,note,todo,write"),
        e("📅", "日历,日程,安排,计划,日期", "rili,richeng,anpai,jihua,riqi", "calendar,schedule,date"),
        e("💡", "想法,灵感,点子,主意,提示,明白", "xiangfa,linggan,dianzi,zhuyi,tishi", "bulb,idea,tip"),
        e("🔧", "修复,工具,调试,维修,设置", "xiufu,gongju,tiaoshi,weixiu,shezhi", "wrench,fix,tool,debug"),
        e("🔒", "锁,隐私,安全,加密,密码,保密", "suo,yinsi,anquan,jiami,mima", "lock,privacy,security,password"),
        e("🔑", "钥匙,密钥,关键,密码", "yaoshi,miyao,guanjian", "key"),
        e("📦", "快递,包裹,收货,发货,打包", "kuaidi,baoguo,shouhuo,fahuo,dabao", "package,delivery,box"),
        e("📌", "置顶,标记,重点,记住", "zhiding,biaoji,zhongdian", "pin,important"),
        e("📍", "位置,定位,地址,坐标", "weizhi,dingwei,dizhi,zuobiao", "location,pin,map"),
        e("🔍", "搜索,查找,查询,看看", "sousuo,chazhao,chaxun", "search,find,lookup"),
        e("📧", "邮件,邮箱,发邮件", "youjian,youxiang", "email,mail"),
        e("💊", "吃药,药,生病,恢复", "chiyao,yao", "pill,medicine"),
        e("✅", "完成,搞定,通过,对了,确认,已解决,打勾", "wancheng,gaoding,tongguo,duile,queren,yijiejue", "check,done,pass,yes,ok"),
        e("❌", "错误,失败,取消,不行,错,打叉", "cuowu,shibai,quxiao,cuo", "cross,no,fail,wrong,error"),
        e("⚠️", "警告,注意,小心,提醒,风险", "jinggao,zhuyi,xiaoxin,fengxian", "warning,alert,caution"),
        e("❓", "问题,疑问,问号,不懂,啥", "wenti,yiwen,wenhao,budong", "question,what,why"),
        e("❗", "重要,感叹,紧急,注意", "zhongyao,gantan,jinji", "exclamation,urgent"),
        e("➡️", "右,下一步,继续,箭头", "xiayibu,jixu,jiantou", "arrow,next,right"),
        e("🇨🇳", "中国,国庆,中文", "zhongguo,guoqing", "china,cn"),
        e("🇺🇸", "美国", "meiguo", "usa,us"),
        e("🇯🇵", "日本", "riben", "japan,jp"),
        e("🇬🇧", "英国", "yingguo", "uk,gb")
    )

    private val zhExactIndex: Map<String, List<String>> by lazy {
        val map = LinkedHashMap<String, MutableList<String>>(512)
        for (entry in entries) {
            for (k in entry.zhKeywords) {
                map.getOrPut(k) { ArrayList(2) }.add(entry.emoji)
            }
        }
        map
    }

    private val pyExactIndex: Map<String, List<String>> by lazy {
        val map = LinkedHashMap<String, MutableList<String>>(512)
        for (entry in entries) {
            for (k in entry.pyKeywords) {
                map.getOrPut(k) { ArrayList(2) }.add(entry.emoji)
            }
        }
        map
    }

    private val enExactIndex: Map<String, List<String>> by lazy {
        val map = LinkedHashMap<String, MutableList<String>>(512)
        for (entry in entries) {
            for (k in entry.enKeywords) {
                map.getOrPut(k) { ArrayList(2) }.add(entry.emoji)
            }
        }
        map
    }

    /**
     * Match emojis for active composing candidates (works seamlessly across T9, 26-key, Shuangpin, and English).
     * Checks top-3 candidate display strings and raw ASCII query.
     */
    fun matchForCandidates(
        candidateDisplays: List<String>,
        rawQuery: String,
        limit: Int = 2,
        isValidEmoji: (String) -> Boolean = { true }
    ): List<String> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<String>(limit)
        fun collect(list: List<String>?) {
            if (list == null) return
            for (em in list) {
                if (em !in out && isValidEmoji(em)) {
                    out.add(em)
                    if (out.size >= limit) return
                }
            }
        }

        // 1. Exact match on top-3 Chinese / English candidate displays
        val topCheck = minOf(candidateDisplays.size, 3)
        for (i in 0 until topCheck) {
            val disp = candidateDisplays[i].trim()
            if (disp.isEmpty()) continue
            collect(zhExactIndex[disp])
            if (out.size >= limit) return out
            val lower = disp.lowercase()
            if (lower.all { it in 'a'..'z' || it == '_' || it in '0'..'9' }) {
                collect(enExactIndex[lower])
                if (out.size >= limit) return out
            }
        }

        // 2. Exact match on raw ASCII pinyin/English input (for 26-key / English mode)
        val q = rawQuery.trim().lowercase().replace("'", "")
        if (q.length >= 2 && q.all { it in 'a'..'z' || it in '0'..'9' }) {
            collect(pyExactIndex[q])
            if (out.size >= limit) return out
            collect(enExactIndex[q])
            if (out.size >= limit) return out
        }

        // 3. Exact 2-char suffix match on top-1 Chinese phrase (e.g. "太开心" -> "开心", "吃火锅" -> "火锅")
        val top0 = candidateDisplays.firstOrNull()?.trim().orEmpty()
        if (top0.length in 3..6 && out.size < limit) {
            collect(zhExactIndex[top0.takeLast(2)])
        }
        return out
    }

    /**
     * Offline Emoji search for the Emoji picker search bar.
     * Supports Chinese text, pinyin prefix/contains, English prefix/contains, and decoded T9 candidate strings.
     */
    fun search(
        query: String,
        decodedCandidates: List<String> = emptyList(),
        limit: Int = 36,
        isValidEmoji: (String) -> Boolean = { true }
    ): List<String> {
        if (limit <= 0) return emptyList()
        val q = query.trim().lowercase().replace("'", "")
        if (q.isEmpty() && decodedCandidates.isEmpty()) return emptyList()

        val exact = ArrayList<String>()
        val prefix = ArrayList<String>()
        val partial = ArrayList<String>()
        val seen = HashSet<String>()

        fun addTo(bucket: MutableList<String>, emoji: String) {
            if (seen.add(emoji) && isValidEmoji(emoji)) {
                bucket.add(emoji)
            }
        }

        val topDecoded = decodedCandidates.take(6).map { it.trim() }.filter { it.isNotEmpty() }

        for (entry in entries) {
            var matchedTier = 0 // 3 = exact, 2 = prefix, 1 = contains
            if (q.isNotEmpty()) {
                for (k in entry.zhKeywords) {
                    if (k == q) {
                        matchedTier = maxOf(matchedTier, 3)
                    } else if (k.startsWith(q)) {
                        matchedTier = maxOf(matchedTier, 2)
                    } else if (k.contains(q)) {
                        matchedTier = maxOf(matchedTier, 1)
                    }
                }
                for (k in entry.pyKeywords) {
                    if (k == q) {
                        matchedTier = maxOf(matchedTier, 3)
                    } else if (k.startsWith(q)) {
                        matchedTier = maxOf(matchedTier, 2)
                    } else if (q.length >= 2 && k.contains(q)) {
                        matchedTier = maxOf(matchedTier, 1)
                    }
                }
                for (k in entry.enKeywords) {
                    if (k == q) {
                        matchedTier = maxOf(matchedTier, 3)
                    } else if (k.startsWith(q)) {
                        matchedTier = maxOf(matchedTier, 2)
                    } else if (q.length >= 2 && k.contains(q)) {
                        matchedTier = maxOf(matchedTier, 1)
                    }
                }
            }
            if (matchedTier < 3 && topDecoded.isNotEmpty()) {
                for (cand in topDecoded) {
                    for (k in entry.zhKeywords) {
                        if (k == cand) {
                            matchedTier = maxOf(matchedTier, 3)
                        } else if (cand.length >= 2 && (k.startsWith(cand) || cand.contains(k))) {
                            matchedTier = maxOf(matchedTier, 2)
                        } else if (cand.length == 1 && k.contains(cand)) {
                            matchedTier = maxOf(matchedTier, 1)
                        }
                    }
                }
            }
            when (matchedTier) {
                3 -> addTo(exact, entry.emoji)
                2 -> addTo(prefix, entry.emoji)
                1 -> addTo(partial, entry.emoji)
            }
        }

        val out = ArrayList<String>(minOf(limit, exact.size + prefix.size + partial.size))
        for (bucket in arrayOf(exact, prefix, partial)) {
            for (em in bucket) {
                out.add(em)
                if (out.size >= limit) return out
            }
        }
        return out
    }
}
