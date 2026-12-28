/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.core

/**
 * 100% offline Chinese consumer lexicon aligned 1-to-1 with `DatabaseSeeder` default categories
 * (12 expense categories + 7 income categories).
 */
object MerchantLexicon {
    private const val NUM_BRAND_LEFT = "(?<![0-9.,¥￥\$+/\\-])"
    private const val NUM_BRAND_RIGHT = "(?![0-9.,%元块角分圆年月日时時分秒:/]|\\s*(?:元|块|人民币|RMB|CNY))"
    private const val ALPHA_LEFT = "(?<![A-Za-z])"
    private const val ALPHA_RIGHT = "(?![A-Za-z])"

    private val transportRegex = Regex(
        "${ALPHA_LEFT}ETC${ALPHA_RIGHT}|高速|停车|地铁|公交|公共交通|通卡|乘车码|羊城通|深圳通|一卡通|出租|打车|滴滴|高德打车|曹操出行|T3出行|花小猪|享道|哈啰|青桔|美团单车|单车|骑行|加油|中石化|中石油|壳牌|道达尔|充电桩|特来电|星星充电|铁路|${NUM_BRAND_LEFT}12306${NUM_BRAND_RIGHT}|高铁|火车|航空|机票|机场|携程|去哪儿|飞猪|航旅|轮渡|客运",
        RegexOption.IGNORE_CASE,
    )
    private val diningRegex = Regex(
        "餐厅|餐饮|食堂|饭店|饭馆|快餐|小吃|咖啡|瑞幸|星巴克|库迪|幸运咖|Manner|M Stand|奶茶|霸王茶姬|蜜雪|喜茶|奈雪|茶百道|古茗|沪上阿姨|一点点|茶颜|书亦|益禾堂|CoCo|外卖|饿了么|美团(?!单车|买菜|优选|打车|骑行|酒店|门票)|美食|早餐|包子|馒头|巴比|豆浆|肯德基|KFC|麦当劳|汉堡王|必胜客|华莱士|塔斯汀|达美乐|萨莉亚|火锅|海底捞|呷哺|巴奴|烧烤|串串|麻辣烫|杨国福|张亮|面馆|拉面|米线|螺蛳粉|粿条|肠粉|饺子|混沌|馄饨|烘焙|面包|蛋糕|好利来|鲍师傅|泸溪河|茶楼|酒楼|排档|烧腊|卤味|绝味|周黑鸭|煌上煌|水果|百果园|鲜丰",
        RegexOption.IGNORE_CASE,
    )
    private val householdRegex = Regex(
        "超市|便利店|${NUM_BRAND_LEFT}7-?11${NUM_BRAND_RIGHT}|全家|FamilyMart|罗森|Lawson|美宜佳|天福|喜士多|百货|日用|买菜|盒马|山姆|开市客|Costco|永辉|大润发|沃尔玛|家乐福|华润万家|物美|胖东来|叮咚买菜|朴朴|小象超市|美团买菜|钱大妈|名创优品|MINISO|无印良品|MUJI|宜家|IKEA|屈臣氏|菜市场|生鲜|粮油|五金|干洗|洗衣",
        RegexOption.IGNORE_CASE,
    )
    private val medicalRegex = Regex(
        "医院|门诊|诊所|卫生院|卫生中心|药房|药店|大药房|益丰|老百姓|一心堂|大参林|海王星辰|国大药房|医疗|牙科|口腔|眼科|体检|美年|爱康|挂号|疫苗|保健",
        RegexOption.IGNORE_CASE,
    )
    private val housingRegex = Regex(
        "房租|租金|自如|链家|贝壳|我爱我家|物业|物管|国家电网|南方电网|电网|供电|电费|水务|自来水|水费|燃气|天然气|港华|华润燃气|新奥燃气|供暖|暖气|热力|装修|家居|家电维修|开锁",
        RegexOption.IGNORE_CASE,
    )
    private val telecomRegex = Regex(
        "中国移动|中国联通|中国电信|中国广电|移动通信|联通|电信|话费|流量|宽带|光纤|网费|充话费|手机充值|顺丰|中通|圆通|申通|韵达|极兔|京东快递|EMS|邮政(?!储蓄)|菜鸟|丰巢|快递|寄件|云盘|iCloud",
        RegexOption.IGNORE_CASE,
    )
    private val leisureRegex = Regex(
        "电影|影城|影院|万达影城|猫眼|淘票票|KTV|ktv|网吧|网咖|电竞|台球|桌游|密室|剧本杀|酒吧|清吧|Livehouse|演唱会|大麦|演出|景点|景区|门票|乐园|迪士尼|环球影城|动物园|博物馆|温泉|足浴|按摩|SPA|洗浴|汤泉|Steam|PlayStation|Nintendo|任天堂|腾讯视频|爱奇艺|优酷|芒果TV|哔哩哔哩|B站|网易云音乐|QQ音乐|喜马拉雅|会员|游戏|充值中心",
        RegexOption.IGNORE_CASE,
    )
    private val educationRegex = Regex(
        "书店|新华书店|西西弗|当当|图书|教材|文具|晨光|得力|培训|课程|网课|得到|知乎|极客时间|考试|报名费|学费|教务|大学|中学|小学|幼儿园|驾校|自习室|打印|复印|文印",
        RegexOption.IGNORE_CASE,
    )
    private val beautyRegex = Regex(
        "理发|美发|发廊|造型|剪发|美容|美甲|美睫|护肤|化妆品|丝芙兰|悦诗风吟|优衣库|UNIQLO|ZARA|H&M|${ALPHA_LEFT}UR${ALPHA_RIGHT}|迪卡侬|耐克|Nike|阿迪达斯|Adidas|安踏|李宁|波司登|服饰|服装|男装|女装|童装|鞋业|鞋店|眼镜|配镜|宝岛眼镜|JINS|首饰|珠宝|周大福|老凤祥",
        RegexOption.IGNORE_CASE,
    )
    private val fitnessRegex = Regex(
        "健身|乐刻|超级猩猩|Keep|威尔仕|一兆韦德|游泳|羽毛球|乒乓球|篮球|足球|网球|球馆|体育馆|瑜伽|普拉提|攀岩|滑雪|运动|马拉松",
        RegexOption.IGNORE_CASE,
    )
    private val socialRegex = Regex(
        "礼金|份子钱|随礼|鲜花|花店|礼品|礼物|红包|请客|送礼|慈善|公益|捐款",
        RegexOption.IGNORE_CASE,
    )
    private val shoppingRegex = Regex(
        "淘宝|天猫|京东|拼多多|抖音商城|抖音|唯品会|得物|小红书|考拉|苏宁|国美|苹果|Apple|华为|小米|OPPO|一加|vivo|数码|电器|购物|商城|旗舰店|专卖店|专营店|官方店|百货商场|万象城|万达广场|大悦城|银泰|奥特莱斯",
        RegexOption.IGNORE_CASE,
    )

    private val salaryRegex = Regex("工资(?!卡)|薪资|薪酬|代发|发薪|月薪|底薪")
    private val bonusRegex = Regex("奖金|年终奖|绩效|补贴|津贴|补助|分红|报销")
    private val investRegex = Regex("理财|利息|结息|收益|基金|股票|分红|余额宝收益|零钱通收益|国债|定期")
    private val parttimeRegex = Regex("兼职|副业|稿费|劳务|咨询费|佣金|提成")
    private val redpacketRegex = Regex("红包|拜年|压岁钱|礼金")
    private val secondhandRegex = Regex("闲鱼|转转|二手|回收|爱回收|闲置")
    private val transferIncomeRegex = Regex("转账收款|转账|收款|转入|汇入|二维码收款")

    fun inferCategory(text: String, direction: Direction = Direction.EXPENSE): String {
        val norm = normalize(text)
        if (norm.isBlank()) return "其他"
        if (direction == Direction.INCOME) {
            return when {
                salaryRegex.containsMatchIn(norm) -> "工资薪酬"
                bonusRegex.containsMatchIn(norm) -> "奖金补贴"
                investRegex.containsMatchIn(norm) -> "理财收益"
                parttimeRegex.containsMatchIn(norm) -> "兼职副业"
                redpacketRegex.containsMatchIn(norm) -> "人情红包"
                secondhandRegex.containsMatchIn(norm) -> "闲置出售"
                transferIncomeRegex.containsMatchIn(norm) -> "转账收款"
                else -> "其他"
            }
        }
        return when {
            transportRegex.containsMatchIn(norm) -> "交通出行"
            medicalRegex.containsMatchIn(norm) -> "医疗健康"
            housingRegex.containsMatchIn(norm) -> "居住物业"
            telecomRegex.containsMatchIn(norm) -> "通讯网络"
            diningRegex.containsMatchIn(norm) -> "餐饮美食"
            householdRegex.containsMatchIn(norm) -> "日用购物"
            educationRegex.containsMatchIn(norm) -> "学习教育"
            fitnessRegex.containsMatchIn(norm) -> "运动健身"
            beautyRegex.containsMatchIn(norm) -> "服饰美容"
            leisureRegex.containsMatchIn(norm) -> "休闲娱乐"
            socialRegex.containsMatchIn(norm) -> "人情往来"
            shoppingRegex.containsMatchIn(norm) -> "购物消费"
            else -> "其他"
        }
    }
}
