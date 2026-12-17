package com.aharou
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.aharou.core.util.ACTIVITY_STATE_VERSION_KEY
import com.aharou.core.util.activityStateForVersion
import com.aharou.core.util.FileLogger
import com.aharou.core.util.PanelScriptImporter
import com.aharou.feature.agent.presentation.SharedIntakeHolder
import com.aharou.feature.agent.presentation.component.copyUriToWorkspace
import com.aharou.feature.agent.presentation.component.toPendingAttachment
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.core.ui.BetaWatermark
import com.aharou.feature.agent.presentation.component.ProjectListScreen
import com.aharou.feature.agent.presentation.component.SessionListScreen
import kotlinx.coroutines.flow.collect
import com.aharou.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aharou.feature.settings.data.repository.BackgroundSettingsRepository
import com.aharou.feature.settings.data.repository.ScreenOnSettingsRepository
import com.aharou.feature.settings.presentation.component.AppThemeHost
import com.aharou.feature.settings.presentation.component.rememberAppAppearance
import com.aharou.feature.settings.presentation.component.decodeBackgroundBitmap
import com.aharou.feature.settings.presentation.component.settingsPageBackground
import com.aharou.feature.pet.PetOverlayService
import com.aharou.feature.terminal.domain.TerminalKeepaliveService
import dagger.hilt.android.AndroidEntryPoint
import compose.icons.FeatherIcons
import compose.icons.feathericons.Home
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Sliders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.aharou.R
/** 桌面快捷方式的自定义 action，需与 res/xml/shortcuts.xml 及清单里的 intent-filter 保持一致。 */
internal const val ACTION_NEW_CHAT = "com.aharou.intent.NEW_CHAT"
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    /** 用于冷启动时在前台恢复常驻保活通知（App.onCreate 的启动可能被后台 FGS 限制挡掉）。 */
    @Inject
    lateinit var keepaliveSettings: KeepaliveSettingsRepository
    @Inject
    lateinit var backgroundSettings: BackgroundSettingsRepository
    /** 屏幕常亮开关：只在 App 前台约束屏幕，切后台由系统自动失效。 */
    @Inject
    lateinit var screenOnSettings: ScreenOnSettingsRepository

    /** 语言偏好：attachBaseContext 时同步读取以应用 locale，变化时 recreate。 */
    @Inject
    lateinit var languageSettings: com.aharou.feature.settings.data.repository.LanguageSettingsRepository

    /** 外部分享文件的中转站；消费方在聊天面板。 */
    @Inject
    internal lateinit var sharedIntakeHolder: SharedIntakeHolder

    /** 分享文件要经它写进当前工作区（本地映射到宿主工作区，远程落到远程）。 */
    @Inject
    lateinit var fileAccessProvider: FileAccessProvider

    /** 三端（UI/AI Bash/交互终端）git 缺凭据统一弹窗桥：在 AIEditorApp 启动后监听 helper 的文件 IPC 请求。 */
    @Inject
    lateinit var credentialRequestBridge: com.aharou.feature.credentials.data.CredentialRequestBridge

    /** 首次启动引导的进度持久化。 */
    @Inject
    lateinit var onboardingRepository: com.aharou.feature.onboarding.data.OnboardingRepository

    /** 划词 / 桌面快捷方式等外部入口的一次性 Intent，交给 AppNavigation 落到具体界面。 */
    private val pendingExternalIntent = MutableStateFlow<Intent?>(null)

    override fun attachBaseContext(newBase: android.content.Context) {
        val config = android.content.res.Configuration(newBase.resources.configuration)
        config.setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
        val context = newBase.createConfigurationContext(config)
        super.attachBaseContext(context)
    }

    @Suppress("DEPRECATION") // 全局更新 application resources locale，createConfigurationContext 无法替代
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop 复用本实例时 getIntent() 还指向旧的，必须显式接过来。
        setIntent(intent)
        handleShareIntent(intent)
        handleLaunchIntent(intent)
    }

    /**
     * 接收外部送来的文件（ACTION_SEND / SEND_MULTIPLE / VIEW 打开方式）：拷进工作区 attachments，
     * 投给 [sharedIntakeHolder] 由聊天面板并入输入框附件。失败只记日志，不影响正常启动。
     */
    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val direct = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            // 「打开方式」来的文件把 URI 放在 data 里。
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> return
        }
        // 分享方只把 URI 塞进 clipData 的情况很常见（QQ/微信等按官方推荐这么做，EXTRA_STREAM 为空），
        // 只认 EXTRA_STREAM 会表现为「分享进来什么都没发生」：不导入、也不报错。
        val fromClip = intent.clipData?.let { clip ->
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }.orEmpty()
        val uris = direct.ifEmpty { fromClip }
        FileLogger.i(
            "MainActivity",
            "分享 intent: action=${intent.action} type=${intent.type} " +
                "extraKeys=${intent.extras?.keySet()?.joinToString()} " +
                "clipItems=${intent.clipData?.itemCount ?: 0} uriCount=${uris.size} " +
                "dataPresent=${intent.data != null}"
        )
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            // 脚本类文件导入 ~/.aharou/scripts/（面板脚本目录），其余当普通附件；
            // 面板分享包（.json）连同 DIY 参数一起还原。
            val importedScripts = mutableListOf<String>()
            val others = mutableListOf<Uri>()
            uris.forEach { uri ->
                val name = PanelScriptImporter.queryDisplayName(this@MainActivity, uri)
                val pkg = if (PanelScriptImporter.maybePanelPackage(name)) {
                    PanelScriptImporter.parsePackage(this@MainActivity, uri)
                } else {
                    null
                }
                when {
                    pkg != null -> PanelScriptImporter.writePackageScript(this@MainActivity, pkg)
                        ?.let { importedScripts += it }

                    PanelScriptImporter.isPanelScript(name) -> PanelScriptImporter.import(this@MainActivity, uri)
                        ?.let { importedScripts += it }

                    else -> others += uri
                }
            }
            if (importedScripts.isNotEmpty()) {
                FileLogger.i("MainActivity", "已导入面板脚本：${importedScripts.size} 项")
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.share_script_imported, importedScripts.joinToString()),
                    Toast.LENGTH_LONG,
                ).show()
            }
            val uploaded = others.mapNotNull { uri ->
                runCatching { copyUriToWorkspace(this@MainActivity, uri, fileAccessProvider) }
                    .onFailure { FileLogger.w("MainActivity", "分享文件导入失败（${it.javaClass.simpleName}）") }
                    .getOrNull()
            }
            if (uploaded.isNotEmpty()) {
                // 文件已落地，但先不投给聊天面板：冷启动时面板可能还没组合完，投进去会落空。
                // 交给用户确认（预览 / 插入输入框 / 取消），点「插入输入框」时再投。
                sharedIntakeHolder.awaitConfirm(uploaded.map { it.toPendingAttachment() })
            }
        }
    }

    /**
     * 接收划词（ACTION_PROCESS_TEXT）与桌面快捷方式的自定义 action。
     *
     * 划词文本与「新建对话」交给 [AppNavigation]——那里才有 NavController 与 Activity 级
     * [AIAgentViewModel]，能把文本落进聊天输入框、把页面切到聊天页。
     */
    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        if (AppLaunchPolicy.accepts(intent)) pendingExternalIntent.value = intent
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 从冷启动闪屏主题恢复为应用主主题
        setTheme(R.style.Theme_AICode)
        // 绘制到系统状态栏/导航栏之下，让应用背景与系统栏融为一体（消除割裂的色块）。
        enableEdgeToEdge()
        super.onCreate(activityStateForVersion(savedInstanceState, BuildConfig.VERSION_CODE))

        // 冷启动若由分享拉起，直接导入附件（singleTop 复用时走 [onNewIntent]）。
        handleShareIntent(intent)
        // 冷启动若由划词 / 快捷方式拉起，同样在这里接住；recreate（如切语言）时 getIntent() 仍是
        // 同一个，靠 savedInstanceState 判断，避免每次重建都重复触发。
        if (savedInstanceState == null) handleLaunchIntent(intent)

        // 屏幕常亮：窗口标志只在 Activity 可见时约束屏幕，退到后台系统自动放开，无需手动释放。
        lifecycleScope.launch {
            screenOnSettings.enabledFlow.collect { enabled ->
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        // API 30+：全局切到 ADJUST_NOTHING，由 rememberImeBottomInset() 接管键盘内边距。
        // 必须在 Activity 级别统一设置，不能在每个 composable 里各自 save/restore——
        // NavHost 过渡动画期间新旧页面共存，旧页面 dispose 恢复 softInputMode 会触发窗口重布局导致白屏。
        if (Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        setContent {
            val appearance = rememberAppAppearance()
            val view = LocalView.current
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = true
                controller.isAppearanceLightNavigationBars = true
            }
            AppThemeHost(appearance) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // 全局自定义背景图：叠加在所有页面内容之上（水印效果），透明度可调。
                    // 不拦截触摸事件；弹窗（Dialog 独立窗口）不受层级影响。
                    val bgPath by backgroundSettings.imagePathFlow.collectAsStateWithLifecycle(initialValue = null)
                    val bgAlpha by backgroundSettings.alphaFlow.collectAsStateWithLifecycle(
                        initialValue = BackgroundSettingsRepository.DEFAULT_ALPHA
                    )
                    Box(modifier = Modifier.fillMaxSize()) {
                        AppNavigation(
                            onboardingRepository = onboardingRepository,
                            pendingExternalIntent = pendingExternalIntent
                        )
                        // 全局凭据弹窗：覆盖所有页面，命令行 git 缺凭据在任意页面都能弹。
                        com.aharou.feature.credentials.presentation.component.GlobalCredentialDialogHost(
                            bridge = credentialRequestBridge
                        )
                        // 全局主机指纹确认：任意路径撞到未确认的 SSH 指纹时温柔引导确认（而非默默失败）。
                        if (bgPath != null && bgAlpha > 0f) {
                            val screen = LocalView.current
                            val bitmap by produceState<ImageBitmap?>(initialValue = null, bgPath) {
                                value = kotlinx.coroutines.withContext(Dispatchers.IO) {
                                    decodeBackgroundBitmap(
                                        bgPath!!,
                                        screen.width.coerceAtLeast(1),
                                        screen.height.coerceAtLeast(1)
                                    )
                                }
                            }
                            bitmap?.let {
                                Image(
                                    bitmap = it,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .alpha(bgAlpha)
                                )
                            }
                        }
                        // beta 包全局水印，置于最上层，不拦截触摸。
                        BetaWatermark()
                        com.aharou.feature.settings.presentation.component.BuiltinAssetUpgradeDialog()
                    }
                }
            }
        }
        // 此时处于前台，启动前台服务一定被允许：若用户曾开启常驻保活，补上通知。
        lifecycleScope.launch {
            if (keepaliveSettings.isEnabled()) {
                TerminalKeepaliveService.enablePersistent(this@MainActivity)
            }
        }

        // 悬浮小染同理：装包替换进程或进程被杀后服务不会自动重建，而开关还亮着，
        // 用户看到的就是「得先去设置里关一次再打开才生效」。前台时补上，不必等下一次重启。
        if (PetOverlayService.isEnabled(this) && !PetOverlayService.isRunning()) {
            PetOverlayService.start(this)
        }
    }

    override fun onResume() {
        super.onResume()
        // 远程模式回到前台时，若 SSH 断了立即触发重连，不等 supervisor 轮询
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(ACTIVITY_STATE_VERSION_KEY, BuildConfig.VERSION_CODE)
    }

}
