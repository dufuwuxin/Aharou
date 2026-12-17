package com.aharou.feature.pet

internal object PetNumbers {
    const val MILLIS_PER_SECOND = 1000f
    const val ANNOYED_TAP_COUNT = 3
    const val INITIAL_BOTTOM_OFFSET_DP = 56
    const val FLING_STOP_VX_DIVISOR = 4f
    const val TUCK_MIDPOINT = 0.5f
    const val TOY_IDLE_DELAY_MS = 2_000
    const val BUBBLE_MAX_LINES = 4
    const val BUBBLE_TEXT_SIZE_SP = 11.5f
    const val BUBBLE_CORNER_RADIUS_DP = 12
    const val BUBBLE_BACKGROUND_ALPHA = 238
    const val RGB_WHITE_CHANNEL = 255
    const val BUBBLE_PADDING_X_DP = 9
    const val BUBBLE_PADDING_Y_DP = 6
    const val SPINNER_SIZE_DP = 13
    const val SPINNER_RIGHT_MARGIN_DP = 3
    const val MENU_HEIGHT_RATIO = 0.5f
    const val MENU_RADIUS_SCALE = 0.8f
    const val MENU_MIN_RADIUS_DP = 48
    const val MENU_BUTTON_RADIUS_DP = 21
    const val SLEEP_BREATH_RATE = 1.1f
    const val SLEEP_BREATH_SCALE_X = 0.02f
    const val SLEEP_BREATH_SCALE_Y = 0.03f
    const val FLING_TILT_MULTIPLIER = 1.5f
    const val WALK_BOB_SCALE_X = 0.012f
    const val WALK_BOB_SCALE_Y = 0.02f
    const val IDLE_BREATH_SCALE = 0.012f
    const val IDLE_STAY_WEIGHT = 30f
    const val IDLE_GLANCE_WEIGHT = 26f
    const val IDLE_WALK_WEIGHT = 28f
    const val IDLE_NAP_NIGHT_WEIGHT = 40f
    const val IDLE_NAP_DAY_WEIGHT = 5f
    const val GLANCE_MIN_MS = 1_200L
    const val GLANCE_MAX_EXCLUSIVE_MS = 2_600L
    const val NIGHT_START_HOUR = 23
    const val NIGHT_END_EXCLUSIVE_HOUR = 6
    const val PAT_SQUASH_SCALE_X = 1.06f
    const val PAT_SQUASH_SCALE_Y = 0.93f
    const val PAT_SQUASH_MS = 90L
    const val PAT_RECOVER_MS = 180L
    const val ANNOYED_SHAKE_DEG = 7f
    const val ANNOYED_SHAKE_START_MS = 70L
    const val ANNOYED_SHAKE_FOLLOWUP_MS = 90L
    const val HUG_SQUASH_SCALE_X = 1.05f
    const val HUG_SQUASH_SCALE_Y = 0.95f
    const val HUG_SQUASH_MS = 120L
    const val HUG_RECOVER_MS = 220L
    const val LAND_SQUASH_SCALE_X = 1.07f
    const val LAND_SQUASH_SCALE_Y = 0.9f
    const val LAND_SQUASH_MS = 90L
    const val LAND_RECOVER_MS = 170L
    const val SMALL_HEIGHT_DP = 100
    const val MEDIUM_HEIGHT_DP = 140
    const val LARGE_HEIGHT_DP = 190
    const val FRAME_MS = 33L           // ≈30fps
    const val IDLE_FRAME_MS = 200L     // 菜单展开后的降帧
    const val DRAG_SLOP_DP = 6
    /**
     * 溜达速度（dp/秒）与步幅（dp/步）。步频由两者相除得出。
     *
     * 她只有一张侧视图、没有逐帧腿部动作，所以「像在走路」全靠叠加的起伏与微倾，
     * 只把她平移过去看起来就是滑行（见 `applyBodyMotion`）。
     */
    const val WALK_SPEED_DP = 62f
    const val WALK_STRIDE_DP = 26f
    const val WALK_BOB_DP = 2.4f
    const val WALK_TILT_DEG = 2f
    /** 拖动松手时离屏边这么近就吸过去（dp）。 */
    const val EDGE_SNAP_DP = 28
    /** 探头素材的缩放基准：素材管线里「1 个身高 = 512 像素」，按它缩小才跟其它姿势的头一样大。 */
    const val PEEK_CANON = 512f
    /** 收/出的滑动时长（秒），跟主流悬浮窗贴边动画一个量级。 */
    const val TUCK_SECONDS = 0.30f
    /** 被叫出来后至少隔这么久才允许再收起，免得你在戳她她还往边上缩。 */
    const val TUCK_COOLDOWN_MS = 20_000L
    /** 贴在边上待机时，有多大概率选择「收进去」。 */
    const val TUCK_CHANCE = 0.8f
    /** 贴边站住后多久做下一次决定：够短，让她很快收进去。 */
    const val EDGE_SETTLE_MS = 2_500L
    /** 甩出去：阈值（px/秒）与衰减系数（越大停得越快）、撞屏边的反弹系数。 */
    const val FLING_MIN_VX = 800f
    const val FLING_MAX_VX = 3000f
    const val FLING_DECAY = 3.2f
    const val FLING_BOUNCE = 0.45f
    /** 连点判定：这段时间内的单击算同一串。 */
    const val TAP_COMBO_MS = 2_000L
    const val IDLE_MIN_MS = 3_000L
    const val IDLE_MAX_MS = 9_000L
    const val BUBBLE_MS = 3_500L
    const val EDGE_PADDING_DP = 10
    const val BUBBLE_MIN_WIDTH_DP = 132
    /** 图片气泡的停留时长（比文字略长，图里本来就有内容要看）。 */
    const val IMAGE_BUBBLE_MS = 4_500L
    /** 随机搭话时冒图片气泡的概率（角色自带图片气泡时才有意义）。 */
    const val IMAGE_BUBBLE_CHANCE = 0.5f
    /**
     * 视频角色的显示比例：素材原片 1280x360（左右拼合），左半边才是真画面，所以是 640/360。
     */
    const val VIDEO_ASPECT = 640f / 360f
    /** 视频角色的一次性动作播多久后回常驻（素材每段都是 10 秒长循环，不能整段放完）。 */
    const val ONE_SHOT_MS = 4_000L
    /** 视频角色贴边收起时窗口滑出屏幕的比例（留 40% 在外面）。 */
    const val VIDEO_TUCK_RATIO = 0.6f
    /** 闲着时冒一段随机小动作的概率。 */
    const val VIDEO_RANDOM_CHANCE = 0.5f
    /** 没人搭理她这么久就自己打盹（毫秒）；深夜缩短，她更早睡。 */
    const val SLEEP_AFTER_MS = 90_000L
    /** 深夜（真正冷清的时段）打盹阈值。 */
    const val SLEEP_AFTER_MS_NIGHT = 20_000L
    /** 各闲事的冷却，避免刚走完又走、刚看完又看。 */
    const val GLANCE_COOLDOWN_MS = 8_000L
    const val WALK_COOLDOWN_MS = 3_000L
    const val NAP_COOLDOWN_MS = 120_000L
    /** 打盹时降帧：呼吸本来就慢，没必要跑 30fps 费电。 */
    const val SLEEP_FRAME_MS = 110L
    /** 头部热区（长按唤菜单）占角色高度的比例。 */
    const val HEAD_TOP_RATIO = 0.02f
    const val HEAD_HEIGHT_RATIO = 0.36f
    const val MENU_HEAD_CENTER_RATIO = 0.20f
    /** 隔这么多天没见，重逢时她会说句话。 */
    const val MISS_YOU_DAYS = 3
    const val MENU_PADDING_DP = 20
    const val MENU_BUFFER_DP = 4
    const val SMOOTHSTEP_CUBIC = 3f
    const val SMOOTHSTEP_QUADRATIC = 2f
}
