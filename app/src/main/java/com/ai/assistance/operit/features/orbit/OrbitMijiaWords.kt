package com.ai.assistance.operit.features.orbit

/**
 * Chinese names for the common parts of the MIoT standard. Xiaomi gives each model its own names,
 * and for quite a few the Chinese ones are missing.
 */
internal object OrbitMijiaWords {
    private val han = Regex("[\\u4e00-\\u9fff]")
    fun chinese(text: String?): Boolean = text != null && han.containsMatchIn(text)

    private fun table(text: String): Map<String, String> = text.trimIndent().lines().flatMap { it.split(", ") }
        .filter { it.isNotBlank() }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    /** By the key in the type: services, properties and actions. */
    private val keys = table("""
        light=灯, ambient-light=氛围灯, night-light=夜灯, indicator-light=指示灯, screen=屏幕, alarm=提示音, clock=闹钟
        switch=开关, outlet=插座, switch-sensor=按键, curtain=窗帘, window-opener=开窗器, airer=晾衣机
        air-conditioner=空调, fan-control=风速, fan=风扇, ceiling-fan=吊扇, air-purifier=空气净化器, air-fresh=新风机
        humidifier=加湿器, dehumidifier=除湿机, heater=取暖, water-heater=热水器, bath-heater=浴霸, ptc-bath-heater=浴霸
        environment=环境, temperature-humidity-sensor=温湿度, illumination-sensor=光照, occupancy-sensor=有人检测
        motion-sensor=人体感应, magnet-sensor=门窗感应, submersion-sensor=水浸, battery=电池, filter=滤芯
        power-consumption=用电, physical-controls-locked=童锁, delay=延时, countdown=倒计时, router=路由器, nas=智能存储
        speaker=音量, microphone=麦克风, play-control=播放, intelligent-speaker=小爱, no-disturb=勿扰, television=电视
        vacuum=扫地机, washer=洗衣机, fridge=冰箱, fridge-chamber=冰箱间室, oven=烤箱, cooker=电饭煲, hood=油烟机
        induction-cooker=电磁炉, pressure-cooker=压力锅, health-pot=养生壶, integrated-stove=集成灶, foot-bath=足浴盆
        lock=门锁, door=门, camera-control=摄像头, gateway=网关, doorbell=门铃, identify=查找设备, sterilizer=杀菌, clean=清洁
        on=开关, status=状态, fault=故障, mode=模式, brightness=亮度, color-temperature=色温, color=颜色, volume=音量, mute=静音
        motor-control=窗帘控制, motor-reverse=电机反向, target-position=目标位置, current-position=当前位置
        temperature=温度, relative-humidity=湿度, target-temperature=设定温度, target-humidity=设定湿度, illumination=光照度
        pm2.5-density=PM2.5, pm10-density=PM10, pm1=PM1.0, co2-density=二氧化碳, tvoc-density=TVOC, hcho-density=甲醛
        fan-level=风速, horizontal-swing=左右摆风, vertical-swing=上下摆风, horizontal-angle=左右摆风角度, vertical-angle=上下摆风角度
        battery-level=电量, charging-state=充电状态, left-time=剩余时间, working-time=工作时间, delay-time=延时时间
        delay-remain-time=延时剩余时间, countdown-time=倒计时, sleep-mode=睡眠模式, eco=节能, dryer=干燥, soft-wind=柔风, uv=杀菌
        filter-life-level=滤芯剩余寿命, filter-left-time=滤芯剩余时间, filter-used-time=滤芯已用时间, water-level=水位
        electric-power=功率, voltage=电压, electric-current=电流, contact-state=门窗状态, motion-state=人体感应状态
        occupancy-status=有人状态, submersion-state=水浸状态, playing-state=播放状态, play-loop-mode=循环方式
        download-speed=下载速度, upload-speed=上传速度, connected-device-number=接入设备数, spin-speed=转速, rinsh-times=漂洗次数
        cook-mode=烹饪模式, sweep-type=清扫方式, heat-level=加热档位, speed-level=速度档位, night-shot=夜视, image-rollover=画面翻转
        atmospheric-pressure=气压, heating=制热, blow=吹风, ventilation=换气, guard-mode=守护模式, wake-up-mode=唤醒模式
        toggle=切换开关, turn-on=打开, turn-off=关闭, play=播放, pause=暂停, stop=停止, previous=上一首, next=下一首
        start-sweep=开始清扫, stop-sweeping=停止清扫, pause-sweeping=暂停清扫, start-sweep-mop=开始扫拖, start-mop=开始拖地
        start-charge=回去充电, start-cook=开始烹饪, cancel-cooking=取消烹饪, stop-working=停止工作, start-wash=开始洗涤
        stop-washing=停止洗涤, reset-filter-life=重置滤芯, stop-alarm=停止闹钟, motor-calibrate=电机校准
    """)

    /** By the English text of an option. */
    private val options = table("""
        on=开, off=关, open=打开, close=关闭, stop=停止, pause=暂停, paused=已暂停, opening=正在打开, closing=正在关闭, auto=自动
        automatic=自动, idle=空闲, busy=工作中, playing=播放中, no faults=正常, no fault=正常, no error=正常, normal=正常
        abnormal=异常, error=出错, unknown=未知, none=无, default=默认, custom=自定义, standard=标准, basic=标准, smart=智能
        low=低, medium=中, middle=中, high=高, strong=强, weak=弱, silent=静音, sleep=睡眠, favorite=最爱, comfort=舒适
        cool=制冷, heat=制热, dry=除湿, fan=送风, heating=加热中, keep warm=保温, day=白天, night=夜间, night light=夜灯
        charging=充电中, not charging=没在充电, not chargeable=不能充电, go charging=回去充电, completed=已完成, finished=已完成
        ready=准备好了, in progress=进行中, delay=延时, full speed=全速, sweeping=清扫中, mopping=拖地中, mop=拖地, clean=清洁
        global=全屋, area=区域, edge=沿边, point=定点, single cycle=单曲循环, forward=正向, reverse=反向, empty=空, full=满
        wired and wireless=有线和无线, wireless=无线, no neutral=单火, neutral wire=零火, color=彩光, indoor=室内, outdoor=室外
        online=在线, offline=离线, success=成功, available=可用, unavailable=不可用, once=一次, twice=两次, celsius=摄氏度
        fahrenheit=华氏度, has one=有人, no one=没人, enable=启用, disable=停用, reading=阅读, movie=观影, tv=电视
    """)
    private val level = Regex("level\\s*(\\d+)")
    private val span = Regex("(\\d+)\\s*(second|minute|min|hour|day)s?")
    private val spans = mapOf("second" to "秒", "minute" to "分钟", "min" to "分钟", "hour" to "小时", "day" to "天")

    fun key(key: String): String? = keys[key]

    fun option(english: String): String? {
        val text = english.trim().lowercase()
        return options[text]
            ?: level.matchEntire(text)?.let { "${it.groupValues[1]} 档" }
            ?: span.matchEntire(text)?.let { it.groupValues[1] + " " + spans.getValue(it.groupValues[2]) }
    }
}
