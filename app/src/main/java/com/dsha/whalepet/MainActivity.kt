package com.dsha.whalepet

import android.Manifest
import android.content.Context
import android.app.ActivityManager
import android.app.WallpaperManager
import android.os.SystemClock
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.dsha.whalepet.plugin.PluginEntry
import com.google.android.material.color.MaterialColors

/**
 * 主界面：底部导航栏分三页（主页 / 台词管理 / 设置）。
 *  - 第一页（设置）：悬浮窗权限、DeepSeek API Key、启停桌宠
 *  - 第二页（台词管理）：条目列表，🖊 编辑 / ❌ 删除（二次确认）/ ➕ 添加
 *
 * Shizuku 集成注意：binder 异步到达，授权结果经 Shizuku 专用监听回调，
 * 因此统一交给 ShizukuHelper.init() 处理；不再自行 pingBinder 一次了事，
 * 也不依赖 Activity.onRequestPermissionsResult（Shizuku 不走该通道）。
 */
class MainActivity : AppCompatActivity() {

    /** 直达预览的发起时刻；LiveWallpaperChange 因权限被拒会瞬间 finish，用时间差识别 */
    private var wallpaperDirectAt = 0L

    private companion object {
        /** 通知权限请求码（Android 13+ 运行时权限） */
        const val REQ_NOTIF = 1002

        /** 直达壁纸预览的请求码；用于判断它是否秒退 */
        const val REQ_WALLPAPER_DIRECT = 4102

        /** 自动授权重试的最小间隔：避免每次回界面都执行系统命令 */
        const val AUTO_GRANT_RETRY_INTERVAL_MS = 5 * 60_000L
        /** 台词页索引（0=插件，1=主页，2=台词，3=设置） */
        const val LINE_PAGE_INDEX = 2
        /** 二级菜单滑入：单个按钮时长 / 相邻错峰 / 到位后自动贴边等待 */
        const val LINE_TAB_DURATION_MS = 320L
        const val LINE_TAB_STAGGER_MS = 90L
        const val LINE_TAB_DOCK_DELAY_MS = 1300L
        /** 删除确认：水波扩散/倒放时长、后台倒计时 */
        const val DELETE_REVEAL_MS = 400L
        const val DELETE_CONFIRM_TIMEOUT_MS = 10_000L
        /** 编辑时目标卡片对齐到滚动视口顶部的距离（约截图位置：屏幕上部） */
        const val EDIT_CARD_TOP_IN_SCROLL_DP = 44f
        /** 编辑时上滚动画时长（用户反馈 smoothScrollTo 太快） */
        const val EDIT_SCROLL_MS = 400L
        /** 编辑蒙版渐入/渐出时长：与滚动同速（用户要求一致） */
        const val EDIT_DIM_MS = 400L
    }

    private lateinit var btnToggle: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnBattery: Button
    private lateinit var etApiKey: EditText
    private lateinit var tvBalance: TextView
    private lateinit var ivWhale: ImageView
    private lateinit var switchRecents: MaterialSwitch

    /** 底栏分页 */
    private lateinit var drawerLayout: androidx.drawerlayout.widget.DrawerLayout
    private lateinit var fabMenu: com.google.android.material.floatingactionbutton.FloatingActionButton
    private var currentPage = 1
    private var menuIconOpen = false
    private lateinit var llPlugins: LinearLayout
    /** 自动授权尝试的节流时间戳（返回界面时最多每 5 分钟试一次） */
    private var lastAutoGrantAttemptAt = 0L
    /** 二级菜单入场是否挂起：等抽屉完全收起后再播放 */
    private var pendingLineTabsEnter = false
    /** 台词分类是否已贴边（向右移出半宽 + 半透明） */
    private var lineTabsDocked = false
    /** 0.8s 后自动贴边的计时任务 */
    private var lineDockRunnable: Runnable? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 台词管理：当前编辑中的台词池（与本地存储同步）。 */
    private lateinit var llLines: LinearLayout
    private val lines = mutableListOf<String>()
    /** 当前正在编辑的台词类别 */
    private var lineType = WhaleLines.Type.NORMAL
    /** 台词删除确认状态：当前确认中的条目、覆盖层动画参数与 10s 计时 */
    private var confirmingDeleteIndex = -1
    private var confirmingDeleteItem: View? = null
    private var deleteConfirmTimeout: Runnable? = null
    private var confirmingDeleteCx = 0f
    private var confirmingDeleteCy = 0f
    private var confirmingDeleteMaxR = 0f
    /** 编辑态：蒙版 + 卡片样式编辑框 + 滚动位置记录 */
    private var editDim: EditDimView? = null
    private var editingLineIndex = -1
    private var editingLineItem: View? = null
    private var editOriginalScrollY = 0
    private var editScrollAnimator: android.animation.ValueAnimator? = null
    private lateinit var linesScroll: android.widget.ScrollView
    /** 最近删除页面状态与列表 */
    private var inDeletedPage = false
    private lateinit var deletedPanel: View
    private lateinit var llDeleted: LinearLayout
    private lateinit var tabLineNormal: Button
    private lateinit var tabLineGain: Button
    private lateinit var tabLineLoss: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // 固定浅色页面：状态栏/导航栏图标用深色（深色模式下默认白图标会看不清）
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        // 适配 edge-to-edge：内容整体避开顶部状态栏与底部手势小白条
        val rootLayout = findViewById<View>(R.id.root_layout)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        btnToggle = findViewById(R.id.btn_toggle)
        btnOverlay = findViewById(R.id.btn_overlay)
        btnBattery = findViewById(R.id.btn_battery)
        etApiKey = findViewById(R.id.et_api_key)
        tvBalance = findViewById(R.id.tv_balance)
        ivWhale = findViewById(R.id.iv_whale)
        llLines = findViewById(R.id.ll_lines)

        // 回填已保存的 key
        etApiKey.setText(Prefs.getApiKey(this))

        // 是否在最近任务中隐藏（默认隐藏，保持原有行为）
        switchRecents = findViewById(R.id.switch_recents)
        switchRecents.isChecked = Prefs.getHideFromRecents(this)
        switchRecents.setOnCheckedChangeListener { _, checked ->
            Prefs.setHideFromRecents(this, checked)
            applyRecentsVisibility(checked)
            toast(if (checked) R.string.recents_hidden_toast else R.string.recents_shown_toast)
        }
        // 启动时同步一次任务状态
        applyRecentsVisibility(Prefs.getHideFromRecents(this))

        btnOverlay.setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                toast(R.string.overlay_granted)
            } else {
                openOverlaySettings()
            }
        }

        // 电池优化白名单：优先用 Shizuku 自动加入，否则走系统授权框
        btnBattery.setOnClickListener {
            if (ShizukuHelper.isIgnoringBatteryOptimizations(this)) {
                toast(R.string.battery_whitelisted)
            } else if (ShizukuHelper.isAvailable()) {
                toast(R.string.battery_granting)
                ShizukuHelper.addToBatteryWhitelist(this) { ok, detail ->
                    if (ok) {
                        toast(R.string.battery_whitelisted)
                        refreshBatteryState()
                    } else {
                        Toast.makeText(
                            this,
                            getString(R.string.battery_whitelist_failed, detail),
                            Toast.LENGTH_LONG
                        ).show()
                        openBatterySettings()
                    }
                }
            } else {
                openBatterySettings()
            }
        }

        // 通知设置：跳系统通知页，用户可彻底关闭常驻通知（服务不受影响）
        findViewById<Button>(R.id.btn_notif_settings).setOnClickListener {
            openNotificationSettings()
        }

        // 动态壁纸入口（实验）：直接拉起系统 live wallpaper 预览页，由用户确认应用
        findViewById<Button>(R.id.btn_wallpaper).setOnClickListener {
            // 先给一个即时反馈：部分 ROM 的壁纸选择器启动很慢或静默失败，
            // 没有 toast 时用户会以为"点了没反应"
            logWallpaperDebug("click")
            Toast.makeText(this, R.string.wallpaper_opening, Toast.LENGTH_SHORT).show()
            openWallpaperPicker()
        }

        // 启停合并为一个按钮：未运行则启动（含权限检查），运行中则停止
        btnToggle.setOnClickListener {
            if (WhalePetService.status.running) {
                stopService(Intent(this, WhalePetService::class.java))
                // 服务销毁是异步的，稍后刷新按钮文案
                btnToggle.postDelayed({ refreshToggleState() }, 400)
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    // 先尝试 Shizuku 自动授权，失败再跳手动设置
                    if (ShizukuHelper.isAvailable()) {
                        toast(R.string.granting_overlay)
                        ShizukuHelper.autoGrant(this) { ok, detail ->
                            if (ok) {
                                refreshOverlayState()
                                tryStartService()
                            } else {
                                showGrantFailure(detail)
                                openOverlaySettings()
                            }
                        }
                    } else {
                        toast(R.string.grant_overlay)
                        openOverlaySettings()
                    }
                } else {
                    tryStartService()
                }
            }
        }

        // 立即查一次余额（复用服务里的查询逻辑）
        findViewById<Button>(R.id.btn_check_balance).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            if (key.isBlank()) {
                toast(R.string.no_api_key)
                return@setOnClickListener
            }
            Prefs.saveApiKey(this, key)
            setBalanceText(getString(R.string.balance_hint))
            BalanceFetcher.fetchAsync(key) { text ->
                runOnUiThread { setBalanceText(text) }
            }
        }

        // ── 台词管理（第二页）────────────────────────────────
        tabLineNormal = findViewById(R.id.tab_line_normal)
        tabLineGain = findViewById(R.id.tab_line_gain)
        tabLineLoss = findViewById(R.id.tab_line_loss)
        tabLineNormal.setOnClickListener {
            switchLineType(WhaleLines.Type.NORMAL)
            onLineTabClicked()
        }
        tabLineGain.setOnClickListener {
            switchLineType(WhaleLines.Type.GAIN)
            onLineTabClicked()
        }
        tabLineLoss.setOnClickListener {
            switchLineType(WhaleLines.Type.LOSS)
            onLineTabClicked()
        }
        // ── 编辑态（卡片内的编辑层 + 全屏灰色蒙版挖洞 + 输入法）────────
        editDim = findViewById(R.id.edit_dim)
        linesScroll = findViewById(R.id.lines_scroll)
        deletedPanel = findViewById(R.id.deleted_panel)
        llDeleted = findViewById(R.id.ll_deleted)
        findViewById<View>(R.id.btn_recent_deleted).setOnClickListener { enterDeletedPage() }
        findViewById<View>(R.id.btn_deleted_back).setOnClickListener { exitDeletedPage() }
        linesScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (editingLineItem != null) updateEditGeometry()
        }
        rootLayout.viewTreeObserver.addOnGlobalLayoutListener {
            if (editingLineItem != null) updateEditGeometry()
        }

        // 外层容器多出的 2dp padding 也可点：转发到按钮
        findViewById<View>(R.id.tab_wrap_normal).setOnClickListener { tabLineNormal.performClick() }
        findViewById<View>(R.id.tab_wrap_gain).setOnClickListener { tabLineGain.performClick() }
        findViewById<View>(R.id.tab_wrap_loss).setOnClickListener { tabLineLoss.performClick() }

        switchLineType(WhaleLines.Type.NORMAL)
        findViewById<View>(R.id.btn_add_line).setOnClickListener { showLineDialog(null) }

        // ── 底栏分页：主页 / 台词管理 / 设置 ──────────────────
        // 右下角菜单 + 右侧抽屉（替代原底部 tab）
        drawerLayout = findViewById(R.id.drawer_layout)
        fabMenu = findViewById(R.id.fab_menu)
        // 抽屉宽度 = 屏幕一半（DrawerLayout 不支持百分比宽度，用代码设定）
        findViewById<View>(R.id.menu_panel).layoutParams =
            findViewById<View>(R.id.menu_panel).layoutParams.apply {
                width = resources.displayMetrics.widthPixels / 2
            }
        fabMenu.setOnClickListener {
            if (drawerLayout.isDrawerOpen(android.view.Gravity.END)) {
                drawerLayout.closeDrawer(android.view.Gravity.END)
            } else {
                drawerLayout.openDrawer(android.view.Gravity.END)
            }
        }
        drawerLayout.addDrawerListener(object : androidx.drawerlayout.widget.DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: android.view.View, slideOffset: Float) {
                // 抽屉滑出时按钮同步切换：三横线蓝底 → 叉号浅底
                val open = slideOffset > 0.5f
                if (open != menuIconOpen) {
                    menuIconOpen = open
                    animateMenuIcon(open)
                }
                if (open) {
                    // 打开抽屉时 FAB 是 ×，必须完整显示（不能停留在贴边半出屏状态）
                    fabMenu.animate().cancel()
                    fabMenu.translationX = 0f
                    fabMenu.alpha = 1f
                }
                fabMenu.backgroundTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(
                        this@MainActivity, if (open) R.color.f2f4f5 else R.color.brand_primary
                    )
                )
                fabMenu.imageTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(
                        this@MainActivity, if (open) R.color.brand_primary else R.color.f2f4f5
                    )
                )
                // 打开时去掉阴影：与抽屉同色、无分层，视觉上"融进"菜单栏
                fabMenu.elevation = if (open) 0f else resources.displayMetrics.density * 6f

                // 抽屉正在收起（还没完全收起）时就开始二级菜单滑入：
                // slideOffset 1→0 表示收起，降到 0.85 即已开始收，不等完全关闭。
                if (pendingLineTabsEnter && slideOffset < 0.85f) {
                    pendingLineTabsEnter = false
                    playLineTabsEnter()
                }
            }

            override fun onDrawerClosed(drawerView: android.view.View) {
                // 兜底：万一 slide 回调没赶上，抽屉完全关闭时也要播
                if (pendingLineTabsEnter) {
                    pendingLineTabsEnter = false
                    playLineTabsEnter()
                } else if (currentPage == LINE_PAGE_INDEX && lineTabsDocked) {
                    // 抽屉关闭回到台词页：恢复之前的贴边状态（FAB 曾为 × 恢复过完整）
                    lineTabsDocked = false
                    dockLineTabs()
                }
            }
        })
        findViewById<View>(R.id.menu_plugins).setOnClickListener { selectPage(0) }
        findViewById<View>(R.id.menu_home).setOnClickListener { selectPage(1) }
        findViewById<View>(R.id.menu_lines).setOnClickListener { selectPage(2) }
        findViewById<View>(R.id.menu_settings).setOnClickListener { selectPage(3) }
        showPage(1)

        // 关于鲸鱼娘桌宠（技术说明 + GitHub 链接）
        findViewById<Button>(R.id.btn_about).setOnClickListener { showAbout() }

        // 插件页（独立 tab）：只调用插件宿主的公开 API，不改插件目录
        llPlugins = findViewById(R.id.ll_plugins)
        findViewById<Button>(R.id.btn_plugin_install).setOnClickListener {
            PluginPage.showInstallDialog(this, llPlugins)
        }
        findViewById<Button>(R.id.btn_plugin_sample).setOnClickListener {
            PluginPage.installSample(this, llPlugins)
        }
        findViewById<Button>(R.id.btn_plugin_import).setOnClickListener {
            PluginPage.importFromFile(this, llPlugins)
        }
        PluginPage.render(this, llPlugins)

        // Shizuku：注册 binder 就绪/授权结果监听。binder 就绪后自动请求授权，
        // 已授权则直接自动授予悬浮窗 + 通知权限（免手动跳设置页）。
        ShizukuHelper.init(this) { ok, detail -> onShizukuResult(ok, detail) }
    }

    // ── 底栏分页 ────────────────────────────────────────────

    /** 切换页面：0=插件，1=主页，2=台词管理，3=设置。 */
    private fun showPage(index: Int) {
        findViewById<View>(R.id.page_plugins).visibility = if (index == 0) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_home).visibility = if (index == 1) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_lines).visibility = if (index == 2) View.VISIBLE else View.GONE
        findViewById<View>(R.id.page_settings).visibility = if (index == 3) View.VISIBLE else View.GONE
        currentPage = index
        updateMenuSelection(index)
        if (index == LINE_PAGE_INDEX && inDeletedPage) exitDeletedPage()
        if (index != LINE_PAGE_INDEX) {
            if (inDeletedPage) exitDeletedPage()
            resetDeleteConfirmState()
            cancelLineDockTimer()
            lineTabsDocked = false
            fabMenu.animate().cancel()
            fabMenu.translationX = 0f
            fabMenu.alpha = 1f
        }
    }

    /**
     * 菜单图标过渡：三横线（0°）↔ 叉号（90°）。
     *
     * 用单个 ValueAnimator 连续旋转，角度越过 45° 时替换图标：
     * - 打开：0° → 90°（✓ 叉号旋转 90° 仍是叉号）
     * - 关闭：90° → 0°（结束时正好是横着的三横线，不再"竖着然后突然复位"）
     * 插值器用减速曲线，比两段 animator 串起来更顺滑。
     */
    private fun animateMenuIcon(open: Boolean) {
        val start = if (open) 0f else 90f
        val end = if (open) 90f else 0f
        val swapped = booleanArrayOf(false)
        fabMenu.rotation = start
        android.animation.ValueAnimator.ofFloat(start, end).apply {
            duration = 220
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                fabMenu.rotation = v
                val passedMid = if (open) v >= 45f else v <= 45f
                if (!swapped[0] && passedMid) {
                    swapped[0] = true
                    fabMenu.setImageResource(
                        if (open) R.drawable.ic_menu_close else R.drawable.ic_menu_lines
                    )
                }
            }
            start()
        }
    }

    /** 点击菜单项：切页并收起抽屉。 */
    private fun selectPage(index: Int) {
        showPage(index)
        val toLines = index == LINE_PAGE_INDEX
        if (toLines) {
            // 立即把二级菜单移到屏外：避免抽屉关闭期间按钮先出现在最终位置（闪现）。
            val tabs = lineTabButtons()
            val offscreen = lineTabsOffscreen()
            tabs.forEach { btn ->
                btn.animate().cancel()
                btn.translationX = offscreen
            }
        }
        // 用 onDrawerClosed 触发动画：等抽屉完全收起再开始，不依赖固定延迟。
        pendingLineTabsEnter = toLines
        if (drawerLayout.isDrawerOpen(android.view.Gravity.END) ||
            drawerLayout.isDrawerVisible(android.view.Gravity.END)
        ) {
            drawerLayout.closeDrawer(android.view.Gravity.END)
        } else if (toLines) {
            pendingLineTabsEnter = false
            playLineTabsEnter()
        }
    }

    /** 台词分类三枚按钮，按动画顺序：最底部（消费）→ 中间（充值）→ 最顶部（普通）。 */
    private fun lineTabButtons(): List<Button> = listOf(tabLineLoss, tabLineGain, tabLineNormal)

    /** 完全移出屏幕右缘所需的位移。 */
    private fun lineTabsOffscreen(): Float =
        resources.displayMetrics.widthPixels.toFloat() + 48f * resources.displayMetrics.density

    /**
     * 二级菜单入场动画：从屏幕右侧边缘滑入到 FAB 上方。
     * 顺序 = 最底部（消费）→ 中间（充值）→ 最顶部（普通），错峰 90ms。
     * 所有按钮到位后开始 0.8s 倒计时：期间无操作 → 自动贴边；有操作 → 立即贴边。
     */
    private fun playLineTabsEnter() {
        if (currentPage != LINE_PAGE_INDEX) return
        cancelLineDockTimer()
        lineTabsDocked = false
        // FAB 恢复完整显示（可能之前处于贴边半透明状态）
        fabMenu.animate().cancel()
        fabMenu.translationX = 0f
        fabMenu.alpha = 1f

        val tabs = lineTabButtons()
        val offscreen = lineTabsOffscreen()
        tabs.forEach { btn ->
            btn.animate().cancel()
            btn.translationX = offscreen
            btn.alpha = 1f
        }
        tabs.forEachIndexed { i, btn ->
            btn.animate()
                .translationX(0f)
                .alpha(1f)
                .setStartDelay(i * LINE_TAB_STAGGER_MS)
                .setDuration(LINE_TAB_DURATION_MS)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }

        // 所有按钮到位后（最后一个：错峰×2 + 时长）再等 0.8s
        val allDoneAt = LINE_TAB_STAGGER_MS * (tabs.size - 1) + LINE_TAB_DURATION_MS
        val runnable = Runnable {
            if (currentPage == LINE_PAGE_INDEX) dockLineTabs()
        }
        lineDockRunnable = runnable
        mainHandler.postDelayed(runnable, allDoneAt + LINE_TAB_DOCK_DELAY_MS)
    }

    /**
     * 点击二级菜单按钮后：
     * - 已贴边：先播放"展开"动画（从贴边位置滑回完整），再 0.8s 后贴边；
     * - 未贴边：保持完整，重新计时 0.8s 后贴边。
     * 注意：不再从屏幕外重播入场动画（那是"重复播放"）。
     */
    private fun onLineTabClicked() {
        if (currentPage != LINE_PAGE_INDEX) return
        if (!lineTabsDocked) {
            scheduleLineDockIfNeeded()
            return
        }
        cancelLineDockTimer()
        lineTabsDocked = false
        lineTabButtons().forEach { btn ->
            btn.animate().cancel()
            btn.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(200L)
                .start()
        }
        fabMenu.animate().cancel()
        fabMenu.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(200L)
            .start()
        scheduleLineDockIfNeeded()
    }

    /** 若当前尚未贴边，则从此刻起 0.8s 后贴边（点击分类切换后调用）。 */
    private fun scheduleLineDockIfNeeded() {
        if (lineTabsDocked || currentPage != LINE_PAGE_INDEX) return
        cancelLineDockTimer()
        val runnable = Runnable { if (currentPage == LINE_PAGE_INDEX) dockLineTabs() }
        lineDockRunnable = runnable
        mainHandler.postDelayed(runnable, LINE_TAB_DOCK_DELAY_MS)
    }

    /** 取消"自动贴边"的 0.8s 计时。 */
    private fun cancelLineDockTimer() {
        lineDockRunnable?.let { mainHandler.removeCallbacks(it) }
        lineDockRunnable = null
    }

    /**
     * 贴边：FAB 与三枚分类按钮各自向右移出自身宽度的 50%，并半透明。
     * 贴边后仍可点击（露出左半边）。
     */
    /**
     * 贴边：FAB 与三枚分类按钮各自向右移出自身宽度的 50%，并半透明。
     * 贴边后仍可点击（露出左半边）。
     *
     * 平移量按屏幕坐标算（中心对齐屏幕右缘），不再依赖 margin 计算；
     * 按钮外层有 2dp padding 容器，容器与页面都放开 clipChildren，否则会被裁掉。
     */
    private fun dockLineTabs() {
        cancelLineDockTimer()
        if (lineTabsDocked) return
        lineTabsDocked = true
        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels.toFloat()

        fun dockShift(view: View, fallbackWidthDp: Float): Float {
            if (view.width > 0) {
                val loc = IntArray(2)
                view.getLocationOnScreen(loc)
                // getLocationOnScreen 含当前 translationX，减去后得到零平移时的布局位置
                val baseX = loc[0] - view.translationX
                return screenW - (baseX + view.width / 2f)
            }
            return fallbackWidthDp * density / 2f + 16f * density
        }

        lineTabButtons().forEach { btn ->
            btn.animate().cancel()
            btn.animate()
                .translationX(dockShift(btn, 52f))
                .alpha(0.5f)
                .setDuration(200L)
                .start()
        }
        fabMenu.animate().cancel()
        fabMenu.animate()
            .translationX(dockShift(fabMenu, 40f))
            .alpha(0.5f)
            .setDuration(200L)
            .start()
    }

    private fun updateMenuSelection(index: Int) {
        val items = intArrayOf(
            R.id.menu_plugins, R.id.menu_home, R.id.menu_lines, R.id.menu_settings
        )
        val indicators = intArrayOf(
            R.id.ind_plugins, R.id.ind_home, R.id.ind_lines, R.id.ind_settings
        )
        val bgSelected = androidx.core.content.ContextCompat.getColor(this, R.color.menu_selected)
        items.forEachIndexed { i, id ->
            val active = i == index
            findViewById<View>(id).setBackgroundColor(
                if (active) bgSelected else android.graphics.Color.TRANSPARENT
            )
            findViewById<View>(indicators[i]).visibility =
                if (active) View.VISIBLE else View.INVISIBLE
        }
    }


    // ── 台词管理实现 ─────────────────────────────────────────

    /** 切换台词类别（普通 / 充值 / 消费），并重新加载该类别列表。 */
    private fun switchLineType(type: WhaleLines.Type) {
        lineType = type
        styleLineTab(tabLineNormal, type == WhaleLines.Type.NORMAL)
        styleLineTab(tabLineGain, type == WhaleLines.Type.GAIN)
        styleLineTab(tabLineLoss, type == WhaleLines.Type.LOSS)
        lines.clear()
        lines.addAll(WhaleLines.load(this, type))
        renderLines()
    }

    /**
     * 台词分类（FAB 上方悬浮按钮组）的选中态。
     *
     * 未选中：与页面同底色（无底色感）+ 蓝字 + 1dp 蓝色细描边；
     * 选中：蓝底 + 白字。不加阴影与位移（悬浮通过 FAB 上方的位置表达）。
     */
    private fun styleLineTab(btn: Button, active: Boolean) {
        val density = resources.displayMetrics.density
        val blue = androidx.core.content.ContextCompat.getColor(this, R.color.brand_primary)
        val page = androidx.core.content.ContextCompat.getColor(this, R.color.surface_page)
        val white = androidx.core.content.ContextCompat.getColor(this, R.color.f2f4f5)

        btn.backgroundTintList = android.content.res.ColorStateList.valueOf(if (active) blue else page)
        btn.setTextColor(if (active) white else blue)
        (btn as? com.google.android.material.button.MaterialButton)?.let { mb ->
            mb.strokeWidth = if (active) 0 else (1 * density).toInt()
            mb.strokeColor = android.content.res.ColorStateList.valueOf(blue)
        }
        btn.elevation = 0f
    }

    // ── 编辑态：滚动 + 灰色蒙版（挖洞）+ 输入法 + 卡片样式编辑框 ──

    /**
     * 点击编辑按钮：同时开始
     * 1) 页面上滚，让目标卡片位于屏幕上部；
     * 2) 全屏灰色蒙版，仅目标卡片镂空高亮；
     * 3) 弹输入法；
     * 4) 在目标卡片位置显示卡片样式的编辑框（取消/保存）。
     */
    private fun startLineEdit(index: Int, item: View) {
        if (index !in lines.indices) return
        resetDeleteConfirmState()
        val input = item.findViewById<EditText>(R.id.edit_line_input)
        editingLineIndex = index
        editingLineItem = item
        editOriginalScrollY = linesScroll.scrollY

        input.setText(lines[index])
        input.setSelection(input.text.length)
        // 编辑层先隐藏：滚动完成后再显示（用户要求：滚动结束后编辑层+键盘才出现）
        item.findViewById<View>(R.id.edit_layer).visibility = View.GONE

        // 灰色蒙版渐入：与滚动同速（EDIT_DIM_MS）
        editDim?.let { dim ->
            dim.animate().cancel()
            dim.alpha = 0f
            dim.visibility = View.VISIBLE
            dim.animate().alpha(1f).setDuration(EDIT_DIM_MS).start()
        }
        updateEditGeometry()

        // 向上滚动到目标卡片对齐屏幕上部（用屏幕坐标计算，避免累计偏移误差）
        val itemLoc = IntArray(2)
        val svLoc = IntArray(2)
        item.getLocationOnScreen(itemLoc)
        linesScroll.getLocationOnScreen(svLoc)
        val desiredPx = EDIT_CARD_TOP_IN_SCROLL_DP * resources.displayMetrics.density
        val delta = (itemLoc[1] - svLoc[1]) - desiredPx
        val targetScroll = (linesScroll.scrollY + delta).toInt().coerceAtLeast(0)
        // 滚动结束后：显示编辑层 + 弹出键盘
        val revealEditor = {
            if (editingLineIndex == index) {
                item.findViewById<View>(R.id.edit_layer).visibility = View.VISIBLE
                input.postDelayed({
                    if (editingLineIndex != index) return@postDelayed
                    input.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }, 80L)
            }
        }
        if (targetScroll > linesScroll.scrollY) {
            animateLinesScroll(targetScroll, EDIT_SCROLL_MS, revealEditor)
        } else {
            revealEditor()
        }
    }

    /** 编辑态用 ValueAnimator 控制滚动（smoothScrollTo 距离短时太快）；onEnd 在滚动结束时回调。 */
    private fun animateLinesScroll(targetY: Int, durationMs: Long, onEnd: (() -> Unit)? = null) {
        editScrollAnimator?.cancel()
        val start = linesScroll.scrollY
        if (start == targetY) {
            onEnd?.invoke()
            return
        }
        editScrollAnimator = android.animation.ValueAnimator.ofInt(start, targetY).apply {
            duration = durationMs
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { linesScroll.scrollTo(0, it.animatedValue as Int) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    /** 更新蒙版洞与编辑框位置（滚动/键盘导致布局变化时调用）。 */
    private fun updateEditGeometry() {
        val item = editingLineItem ?: return
        val dim = editDim ?: return
        if (!item.isAttachedToWindow) return
        val itemLoc = IntArray(2)
        val dimLoc = IntArray(2)
        item.getLocationOnScreen(itemLoc)
        dim.getLocationOnScreen(dimLoc)

        val radius = 8f * resources.displayMetrics.density
        val left = (itemLoc[0] - dimLoc[0]).toFloat()
        val top = (itemLoc[1] - dimLoc[1]).toFloat()
        dim.setHole(left, top, left + item.width, top + item.height, radius)
    }

    /** 结束编辑：先隐去编辑层与键盘，之后回滚 + 蒙版渐出（同速 500ms）。 */
    private fun finishLineEdit(save: Boolean) {
        if (editingLineIndex < 0) return
        val index = editingLineIndex
        val item = editingLineItem
        val input = item?.findViewById<EditText>(R.id.edit_line_input)
        val text = input?.text?.toString()?.trim() ?: ""

        // 1) 先隐去编辑层与键盘（editingLineItem 先保留：回滚/渐隐期间让蒙版洞继续跟随卡片）
        editingLineIndex = -1
        item?.findViewById<View>(R.id.edit_layer)?.visibility = View.GONE
        input?.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(input?.windowToken, 0)

        if (save) {
            if (text.isEmpty()) {
                toast(R.string.line_empty_warn)
            } else if (index in lines.indices) {
                lines[index] = text
                // 注意：保存时不重建列表（不要 renderLines），否则当前 item 被移除，
                // 蒙版洞就不再跟随回滚；只更新内存/本地数据与该卡片文字。
                WhaleLines.save(this, lineType, lines)
                item?.findViewById<TextView>(R.id.line_text)?.text = text
            }
        }
        // 2) 之后：回滚 + 蒙版渐出（同速，同时进行）
        val original = editOriginalScrollY
        linesScroll.postDelayed({
            animateLinesScroll(original, EDIT_SCROLL_MS)
            editDim?.let { dim ->
                dim.animate().cancel()
                if (dim.visibility == View.VISIBLE && dim.alpha > 0f) {
                    dim.animate().alpha(0f).setDuration(EDIT_DIM_MS).withEndAction {
                        // 若期间已开始新的编辑，不清理新状态
                        if (editingLineItem === item || editingLineItem == null) {
                            dim.visibility = View.GONE
                            dim.clearHole()
                            if (editingLineItem === item) editingLineItem = null
                        }
                    }.start()
                } else {
                    dim.visibility = View.GONE
                    dim.clearHole()
                    if (editingLineItem === item) editingLineItem = null
                }
            }
        }, 60L)
    }

    override fun onBackPressed() {
        if (editingLineIndex >= 0) {
            finishLineEdit(save = false)
            return
        }
        if (inDeletedPage) {
            exitDeletedPage()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 以条目形式渲染台词列表（每项右下角：🖊 编辑 / ❌ 删除）。 */
    private fun renderLines() {
        resetDeleteConfirmState()
        llLines.removeAllViews()
        val inflater = LayoutInflater.from(this)
        lines.forEachIndexed { index, text ->
            val item = inflater.inflate(R.layout.item_line, llLines, false)
            val lineText = item.findViewById<TextView>(R.id.line_text)
            lineText.text = text
            // 双击台词文字也可进入编辑（单击/滚动不受影响：OnTouch 返回 false）
            val doubleTapDetector = android.view.GestureDetector(
                this,
                object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onDown(e: android.view.MotionEvent): Boolean = true
                    override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                        if (editingLineIndex < 0 && editingLineItem == null) {
                            startLineEdit(index, item)
                        }
                        return true
                    }
                }
            )
            // 必须返回 true 消费按下事件：否则 ScrollView 会接管触摸，GestureDetector 收不到双击；
            // 手指移动超过阈值时 ScrollView 仍会拦截并滚动，不受影响。
            lineText.setOnTouchListener { _, ev ->
                doubleTapDetector.onTouchEvent(ev)
                true
            }
            item.findViewById<View>(R.id.btn_edit_line).setOnClickListener { startLineEdit(index, item) }
            item.findViewById<View>(R.id.btn_del_line).setOnClickListener { startDeleteConfirm(index, item) }
            item.findViewById<View>(R.id.btn_edit_cancel).setOnClickListener { finishLineEdit(save = false) }
            item.findViewById<View>(R.id.btn_edit_save).setOnClickListener { finishLineEdit(save = true) }

            // 滑动卡片：左滑=删除（阈值 56dp，有确认兜底）、右滑=编辑（阈值 72dp，更严）；
            // 编辑/删除确认进行时不响应滑动。
            (item.findViewById<View>(R.id.card_swipe_root) as? SwipeCardLayout)?.let { swipe ->
                swipe.leftThresholdDp = 56f
                swipe.rightThresholdDp = 72f
                // 编辑/删除确认（含退出渐隐）期间不允许滑动/跟手
                swipe.canSwipe = {
                    editingLineIndex < 0 && editingLineItem == null && confirmingDeleteItem == null
                }
                swipe.listener = object : SwipeCardLayout.OnSwipeListener {
                    override fun onSwipeLeft() {
                        if (editingLineIndex < 0 && editingLineItem == null &&
                            confirmingDeleteItem == null
                        ) {
                            startDeleteConfirm(index, item)
                        }
                    }

                    override fun onSwipeRight() {
                        if (editingLineIndex < 0 && editingLineItem == null &&
                            confirmingDeleteItem == null
                        ) {
                            startLineEdit(index, item)
                        }
                    }
                }
            }
            llLines.addView(item)
        }
    }

    // ── 台词删除确认（红色水波 + 10s 倒计时）───────────────

    private fun cancelDeleteConfirmTimeout() {
        deleteConfirmTimeout?.let { mainHandler.removeCallbacks(it) }
        deleteConfirmTimeout = null
    }

    /** 清空确认状态（立即隐藏覆盖层，不播动画）：用于列表重建 / 切页。 */
    private fun resetDeleteConfirmState() {
        cancelDeleteConfirmTimeout()
        confirmingDeleteItem?.findViewById<View>(R.id.confirm_layer)?.visibility = View.GONE
        confirmingDeleteIndex = -1
        confirmingDeleteItem = null
    }

    /**
     * 点击删除按钮：以删除按钮为原点，在卡片内扩散红色水波；
     * 填满后淡入「是否删除本台词？」与 确认/取消；后台 10s 计时，归零自动取消。
     */
    private fun startDeleteConfirm(index: Int, item: View) {
        if (confirmingDeleteItem === item) return
        if (confirmingDeleteItem != null) cancelDeleteConfirm(animate = true)

        confirmingDeleteIndex = index
        confirmingDeleteItem = item

        val layer = item.findViewById<View>(R.id.confirm_layer)
        val textView = item.findViewById<View>(R.id.confirm_text)
        val actions = item.findViewById<View>(R.id.confirm_actions)
        val delBtn = item.findViewById<View>(R.id.btn_del_line)

        // 删除按钮中心（相对卡片坐标）作为水波原点
        val btnLoc = IntArray(2)
        val itemLoc = IntArray(2)
        delBtn.getLocationOnScreen(btnLoc)
        item.getLocationOnScreen(itemLoc)
        val cx = btnLoc[0] - itemLoc[0] + delBtn.width / 2f
        val cy = btnLoc[1] - itemLoc[1] + delBtn.height / 2f
        val maxR = kotlin.math.hypot(
            kotlin.math.max(cx, item.width - cx).toDouble(),
            kotlin.math.max(cy, item.height - cy).toDouble()
        ).toFloat()
        confirmingDeleteCx = cx
        confirmingDeleteCy = cy
        confirmingDeleteMaxR = maxR

        item.findViewById<View>(R.id.btn_confirm_delete).setOnClickListener { performDelete(index) }
        item.findViewById<View>(R.id.btn_cancel_delete).setOnClickListener {
            cancelDeleteConfirm(animate = true)
        }

        // 扩散阶段只显示红色，填满后再淡入文字与按钮
        textView.alpha = 0f
        actions.alpha = 0f
        // 先 INVISIBLE（参与布局但不绘制），post 中 VISIBLE + 立即 reveal 同帧开始，
        // 避免出现"整张红卡先闪一帧"再开始扩散。
        layer.visibility = View.INVISIBLE
        layer.post {
            if (confirmingDeleteItem !== item || !layer.isAttachedToWindow) return@post
            layer.visibility = View.VISIBLE
            val anim = android.view.ViewAnimationUtils.createCircularReveal(
                layer, cx.toInt(), cy.toInt(), 0f, maxR
            )
            anim.duration = DELETE_REVEAL_MS
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (confirmingDeleteItem !== item) return
                    textView.animate().alpha(1f).setDuration(160L).start()
                    actions.animate().alpha(1f).setDuration(160L).start()
                }
            })
            anim.start()
        }

        cancelDeleteConfirmTimeout()
        val timeout = Runnable {
            if (confirmingDeleteIndex == index) cancelDeleteConfirm(animate = true)
        }
        deleteConfirmTimeout = timeout
        mainHandler.postDelayed(timeout, DELETE_CONFIRM_TIMEOUT_MS)
    }

    /** 取消删除确认：红色水波从填满倒放收缩回删除按钮，然后隐藏覆盖层。 */
    private fun cancelDeleteConfirm(animate: Boolean) {
        cancelDeleteConfirmTimeout()
        val item = confirmingDeleteItem ?: return
        val layer = item.findViewById<View>(R.id.confirm_layer)
        val textView = item.findViewById<View>(R.id.confirm_text)
        val actions = item.findViewById<View>(R.id.confirm_actions)
        val cx = confirmingDeleteCx
        val cy = confirmingDeleteCy
        val maxR = confirmingDeleteMaxR
        confirmingDeleteIndex = -1
        confirmingDeleteItem = null

        if (!animate || layer == null || !layer.isLaidOut ||
            layer.visibility != View.VISIBLE
        ) {
            layer?.visibility = View.GONE
            return
        }
        // 文字/按钮先消失，再让红色从外向内收缩
        textView.alpha = 0f
        actions.alpha = 0f
        val anim = android.view.ViewAnimationUtils.createCircularReveal(
            layer, cx.toInt(), cy.toInt(), maxR, 0f
        )
        anim.duration = DELETE_REVEAL_MS
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                layer.visibility = View.GONE
            }
        })
        anim.start()
    }

    /** 点「确认」：真正删除该台词（写入并重绘列表）。 */
    private fun performDelete(index: Int) {
        cancelDeleteConfirmTimeout()
        confirmingDeleteIndex = -1
        confirmingDeleteItem = null
        if (index in lines.indices) {
            // 删除前记入「最近删除」（保留 30 天，可恢复回原分类）
            DeletedLines.add(this, lines[index], lineType)
            lines.removeAt(index)
            persistLines()
        }
    }

    // ── 最近删除页面 ─────────────────────────────────────

    /** 进入最近删除页：隐藏分类页内容/二级菜单，显示删除记录，并停止 FAB 贴边。 */
    private fun enterDeletedPage() {
        if (inDeletedPage) return
        resetDeleteConfirmState()
        inDeletedPage = true
        cancelLineDockTimer()
        lineTabsDocked = false
        pendingLineTabsEnter = false
        fabMenu.animate().cancel()
        fabMenu.translationX = 0f
        fabMenu.alpha = 1f
        findViewById<View>(R.id.lines_title).visibility = View.GONE
        findViewById<View>(R.id.lines_list_panel).visibility = View.GONE
        findViewById<View>(R.id.lines_tab_menu).visibility = View.GONE
        findViewById<View>(R.id.btn_recent_deleted).visibility = View.GONE
        deletedPanel.visibility = View.VISIBLE
        renderDeletedList()
    }

    /** 退出最近删除页：恢复分类页 UI；之后按 1.3s 规则贴边。 */
    private fun exitDeletedPage() {
        if (!inDeletedPage) return
        inDeletedPage = false
        deletedPanel.visibility = View.GONE
        findViewById<View>(R.id.lines_title).visibility = View.VISIBLE
        findViewById<View>(R.id.lines_list_panel).visibility = View.VISIBLE
        findViewById<View>(R.id.lines_tab_menu).visibility = View.VISIBLE
        findViewById<View>(R.id.btn_recent_deleted).visibility = View.VISIBLE
        scheduleLineDockIfNeeded()
    }

    /** 渲染最近删除列表（最新在前）。 */
    private fun renderDeletedList() {
        llDeleted.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val items = DeletedLines.load(this)
        items.forEach { item ->
            val card = inflater.inflate(R.layout.item_deleted, llDeleted, false)
            card.findViewById<TextView>(R.id.deleted_text).text = item.text
            card.findViewById<TextView>(R.id.deleted_remaining).text =
                getString(R.string.remaining_days, DeletedLines.remainingDays(item))
            card.findViewById<View>(R.id.btn_recover_deleted).setOnClickListener {
                recoverDeleted(item)
            }
            llDeleted.addView(card)
        }
    }

    /** 恢复：从最近删除移除，放回原分类（并刷新当前分类缓存/列表）。 */
    private fun recoverDeleted(item: DeletedLine) {
        DeletedLines.remove(this, item)
        val target = WhaleLines.load(this, item.type).toMutableList()
        if (!target.contains(item.text)) target.add(item.text)
        WhaleLines.save(this, item.type, target)
        if (item.type == lineType) {
            lines.clear()
            lines.addAll(WhaleLines.load(this, lineType))
            renderLines()
        }
        renderDeletedList()
    }

    /** 添加（index=null）或编辑（index=条目标号）台词。 */
    private fun showLineDialog(index: Int?) {
        val isEdit = index != null
        val edit = EditText(this).apply {
            setText(if (isEdit) lines[index!!] else "")
            hint = getString(if (isEdit) R.string.edit_line_hint else R.string.add_line_hint)
            setSelection(text.length)
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(edit)
        }
        AlertDialog.Builder(this)
            .setTitle(if (isEdit) R.string.edit_line_hint else R.string.add_line_hint)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val text = edit.text.toString().trim()
                if (text.isEmpty()) {
                    toast(R.string.line_empty_warn)
                } else {
                    if (isEdit) lines[index!!] = text else lines.add(text)
                    persistLines()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 保存到本机并刷新列表（桌宠服务每次说话都重新读取，无需重启即生效）。 */
    private fun persistLines() {
        WhaleLines.save(this, lineType, lines)
        renderLines()
    }

    // ── Shizuku / 权限 ──────────────────────────────────────

    /** Shizuku 自动授权结果：成功刷新界面；失败显示真实原因（便于排查）。 */
    private fun onShizukuResult(ok: Boolean, detail: String) {
        runOnUiThread {
            if (ok) {
                toast(R.string.auto_granted)
                refreshOverlayState()
            } else if (ShizukuHelper.isShizukuRunning() && ShizukuHelper.isGranted()) {
                // 已授权给本应用但自动授予仍未生效 → 命令层面失败，把 exit/err 显示出来
                showGrantFailure(detail)
            }
        }
    }

    private fun showGrantFailure(detail: String) {
        Toast.makeText(this, getString(R.string.auto_grant_failed, detail), Toast.LENGTH_LONG).show()
    }

    /** 保存 key 并启动桌宠服务。 */
    private fun tryStartService() {
        val key = etApiKey.text.toString().trim()
        if (key.isNotBlank()) Prefs.saveApiKey(this, key)
        requestNotificationPermissionIfNeeded()
        startServiceCompat()
        // 服务启动是异步的，稍后刷新按钮文案为「停止桌宠」
        btnToggle.postDelayed({ refreshToggleState() }, 400)
    }

    /** Android 13+ 通知权限：无 Shizuku 的用户也要能授权（否则常驻通知不显示）。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIF
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // 从 Shizuku 授权 / 系统设置页返回后重试一次；加节流，
        // 避免每次回到界面都去执行一次系统授权命令（过于激进且无意义）
        val now = System.currentTimeMillis()
        if (ShizukuHelper.isAvailable() && !Settings.canDrawOverlays(this) &&
            now - lastAutoGrantAttemptAt >= AUTO_GRANT_RETRY_INTERVAL_MS
        ) {
            lastAutoGrantAttemptAt = now
            ShizukuHelper.autoGrant(this) { ok, detail -> onShizukuResult(ok, detail) }
        }
        refreshOverlayState()
        refreshBatteryState()
        refreshToggleState()
        applyRecentsVisibility(Prefs.getHideFromRecents(this))
    }

    /**
     * 设置当前任务是否出现在最近任务列表。
     *
     * 为什么用 AppTask 而不是清单的 excludeFromRecents：清单是静态的，
     * 用户需要在设置页随时切换；ActivityManager.AppTask.setExcludeFromRecents
     * 可以在运行时改当前任务（minSdk 26，API 21+ 可用）。
     */
    private fun applyRecentsVisibility(hide: Boolean) {
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.appTasks.forEach { it.setExcludeFromRecents(hide) }
        } catch (t: Throwable) {
            // 个别 ROM 可能不支持，忽略即可，不影响其它功能
        }
    }

    override fun onDestroy() {
        ShizukuHelper.release()
        super.onDestroy()
    }

    /** 悬浮窗权限按钮：已授予则从主界面隐藏。 */
    private fun refreshOverlayState() {
        if (Settings.canDrawOverlays(this)) {
            btnOverlay.visibility = View.GONE
        } else {
            btnOverlay.visibility = View.VISIBLE
            btnOverlay.setText(R.string.grant_overlay)
            btnOverlay.isEnabled = true
        }
    }

    /** 电池白名单按钮：已加入则从主界面隐藏。 */
    private fun refreshBatteryState() {
        if (ShizukuHelper.isIgnoringBatteryOptimizations(this)) {
            btnBattery.visibility = View.GONE
        } else {
            btnBattery.visibility = View.VISIBLE
            btnBattery.setText(R.string.battery_whitelist)
            btnBattery.isEnabled = true
        }
    }

    /** 启停按钮文案随服务运行状态切换。 */
    private fun refreshToggleState() {
        btnToggle.setText(if (WhalePetService.status.running) R.string.stop_service else R.string.start_service)
        // 桌宠运行时主页图片让位（启动瞬间已隐藏）；停止后恢复显示
        ivWhale.visibility = if (WhalePetService.status.running) View.INVISIBLE else View.VISIBLE
    }

    /** 无 Shizuku 或自动加入失败时，跳系统电池优化授权框/列表。 */
    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
    }

    /** 跳系统通知设置页：用户可关闭常驻通知（前台服务仍会继续运行）。 */
    /**
     * 打开系统动态壁纸选择器。
     *
     * 优先与人工桌面一致：`startActivityForResult(CHANGE_LIVE_WALLPAPER + 组件)` 直达预览。
     * 实测根因：MIUI 的「动态壁纸服务」特殊授权缺失时，LiveWallpaperChange 会瞬间 finish
     *（AppOps `android:write_wallpaper` 并非决定因素，授权后 mode 已是 0 仍被拦）。
     * 因此这里只负责发起直达；秒退由 onActivityResult 弹「去授权 / 去列表」引导。
     */
    private fun openWallpaperPicker() {
        // 直达预览依赖 MIUI 的「动态壁纸服务」特殊授权；缺失时系统会秒退，
        // 由 onActivityResult 弹出「去授权 / 去列表」引导（用户授权后即可直达）。
        launchWallpaperDirect()
    }

    /** 直达预览（LiveWallpaperChange）；秒退由 onActivityResult 兜底到列表 */
    private fun launchWallpaperDirect() {
        val target = ComponentName(this, com.dsha.whalepet.wallpaper.WhaleWallpaperService::class.java)
        val direct = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
            WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, target
        )
        logWallpaperDebug("direct resolve=${runCatching { direct.resolveActivity(packageManager) }.getOrNull()}")
        // —— 诊断：复现 LiveWallpaperChange.init() 的几个前置条件 ——
        runCatching {
            val extra = direct.getParcelableExtra<ComponentName>(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT)
            logWallpaperDebug("direct hasExtra=${direct.hasExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT)} extra=$extra")
        }.onFailure { logWallpaperDebug("direct extra read failed: ${it.message}") }
        runCatching {
            val ops = getSystemService(android.app.AppOpsManager::class.java)
            val mode = ops.unsafeCheckOpNoThrow(
                "android:write_wallpaper", android.os.Process.myUid(), packageName
            )
            logWallpaperDebug("write_wallpaper mode=$mode")
        }.onFailure { logWallpaperDebug("write_wallpaper mode check failed: ${it.message}") }
        // 用与系统 livepicker 相同的 flag（GET_META_DATA=0x80）重新验证，避免上次 MATCH_ALL
        // 不带 meta-data 造成的假阳性
        runCatching {
            val svcIntent = Intent("android.service.wallpaper.WallpaperService").setPackage(packageName)
            val list = packageManager.queryIntentServices(svcIntent, android.content.pm.PackageManager.GET_META_DATA)
            val ri = list?.firstOrNull()
            logWallpaperDebug("query(GET_META_DATA)=${list?.size} name=${ri?.serviceInfo?.name} meta=${ri?.serviceInfo?.metaData}")
            if (ri != null) {
                val parser = ri.serviceInfo.loadXmlMetaData(packageManager, "android.service.wallpaper")
                logWallpaperDebug("loadXmlMetaData=${parser != null}")
                parser?.close()
                val ctor = Class.forName("android.app.WallpaperInfo")
                    .getConstructor(android.content.Context::class.java, android.content.pm.ResolveInfo::class.java)
                try {
                    val info = ctor.newInstance(this, ri)
                    logWallpaperDebug("WallpaperInfo ok: $info")
                } catch (t: Throwable) {
                    var c: Throwable? = t
                    val sb = StringBuilder()
                    while (c != null && sb.length < 300) {
                        sb.append(c.javaClass.name).append(": ").append(c.message).append(" <- ")
                        c = c.cause
                    }
                    logWallpaperDebug("WallpaperInfo failed: $sb")
                }
            }
        }.onFailure { logWallpaperDebug("diagnose failed: ${it.message}") }
        wallpaperDirectAt = SystemClock.elapsedRealtime()
        try {
            startActivityForResult(direct, REQ_WALLPAPER_DIRECT)
            logWallpaperDebug("direct started for result")
        } catch (t: Throwable) {
            logWallpaperDebug("direct failed: ${t.javaClass.name}: ${t.message}")
            openWallpaperList()
        }
    }

    /**
     * 直达被 MIUI 拦截时的授权引导。
     *
     * 系统 `LiveWallpaperChange` 会检查「动态壁纸服务/修改壁纸」相关权限，缺失时秒退；
     * 应用无法自行授予，只能把用户带到 MIUI 权限页（或给列表入口兜底）。
     */
    private fun showWallpaperPermissionDialog() {
        logWallpaperDebug("show permission dialog")
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.wallpaper_perm_title)
            .setMessage(R.string.wallpaper_perm_message)
            .setPositiveButton(R.string.wallpaper_perm_grant) { d, _ ->
                d.dismiss()
                openMiuiPermissionEditor()
            }
            .setNeutralButton(R.string.wallpaper_perm_list) { d, _ ->
                d.dismiss()
                openWallpaperList()
            }
            .setNegativeButton(R.string.wallpaper_perm_cancel) { d, _ -> d.dismiss() }
            .show()
    }

    /** 打开 MIUI 的「应用权限管理」页；没有 MIUI 编辑器时退回系统应用详情页 */
    private fun openMiuiPermissionEditor() {
        val candidates = listOf(
            Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                putExtra("extra_pkgname", packageName)
                setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity"
                )
            },
            Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")
            )
        )
        for ((index, intent) in candidates.withIndex()) {
            val resolved = runCatching { intent.resolveActivity(packageManager) }.getOrNull()
            logWallpaperDebug("perm editor #${index + 1} resolved=$resolved")
            if (resolved == null) continue
            try {
                startActivity(intent)
                logWallpaperDebug("perm editor #${index + 1} started")
                return
            } catch (t: Throwable) {
                logWallpaperDebug("perm editor #${index + 1} failed: ${t.message}")
            }
        }
        logWallpaperDebug("perm editor: none available")
        Toast.makeText(this, R.string.wallpaper_picker_failed, Toast.LENGTH_LONG).show()
    }

    /** 动态壁纸列表（LiveWallpaperActivity）：直达被系统拒绝时的兜底 */
    private fun openWallpaperList() {
        val chooser = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        logWallpaperDebug("list resolve=${runCatching { chooser.resolveActivity(packageManager) }.getOrNull()}")
        try {
            startActivity(chooser)
            logWallpaperDebug("list started")
        } catch (t: Throwable) {
            logWallpaperDebug("list failed: ${t.javaClass.name}: ${t.message}")
            val fallback = Intent(Intent.ACTION_SET_WALLPAPER)
            try {
                startActivity(fallback)
                logWallpaperDebug("set-wallpaper started")
            } catch (t2: Throwable) {
                logWallpaperDebug("all failed: ${t2.message}")
                Toast.makeText(this, R.string.wallpaper_picker_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_WALLPAPER_DIRECT) {
            val elapsed = SystemClock.elapsedRealtime() - wallpaperDirectAt
            logWallpaperDebug("direct result=$resultCode elapsed=${elapsed}ms")
            // 无缝秒退（<1.5s）判定为被系统权限拦截：给用户两个明确选择
            if (resultCode == RESULT_CANCELED && elapsed < 1500) {
                logWallpaperDebug("direct cancelled quickly -> show permission dialog")
                showWallpaperPermissionDialog()
            }
        }
    }

    /** 壁纸入口诊断：写应用外部目录，adb shell 可直接读（MIUI 会过滤 logcat 的第三方日志） */
    private fun logWallpaperDebug(message: String) {
        runCatching {
            val dir = getExternalFilesDir(null) ?: filesDir
            java.io.File(dir, "wallpaper_debug.txt").appendText("${System.currentTimeMillis()} $message\n")
        }
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Throwable) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Throwable) {
            }
        }
    }

    /** 关于对话框：版本、来源、隐私、许可与仓库入口（分段排版；版本号自动读取，避免手写遗漏）。 */
    private fun showAbout() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        val view = layoutInflater.inflate(R.layout.dialog_about, null)
        view.findViewById<TextView>(R.id.tv_about_version).text =
            getString(R.string.about_version_format, version)
        view.findViewById<TextView>(R.id.tv_about_desc).text = getString(R.string.about_desc)
        view.findViewById<TextView>(R.id.tv_about_privacy_title).text =
            getString(R.string.about_privacy_title)
        view.findViewById<TextView>(R.id.tv_about_privacy_body).text =
            getString(R.string.about_privacy_body)
        view.findViewById<TextView>(R.id.tv_about_license_title).text =
            getString(R.string.about_license_title)
        view.findViewById<TextView>(R.id.tv_about_license_body).text =
            getString(R.string.about_license_body)
        view.findViewById<TextView>(R.id.tv_about_repo_title).text =
            getString(R.string.about_repo_title)
        val repo = view.findViewById<TextView>(R.id.tv_about_repo_body)
        repo.text = getString(R.string.about_repo_body)
        repo.setOnClickListener { openGithub() }   // 地址本身可点，省去再找按钮

        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setView(view)
            .setPositiveButton(R.string.about_open_github) { _, _ -> openGithub() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openGithub() {
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/Dp-Holo/DSH-whale-pet-android")
                )
            )
        } catch (_: Throwable) {
        }
    }

    private fun startServiceCompat() {
        val intent = Intent(this, WhalePetService::class.java)
        // 把主页鲸鱼娘图片的屏幕中心位置传过去：悬浮窗先从"图上"出现，再淡出图片
        if (ivWhale.width > 0) {
            val loc = IntArray(2)
            ivWhale.getLocationOnScreen(loc)
            intent.putExtra(WhalePetService.EXTRA_START_CENTER_X, loc[0] + ivWhale.width / 2)
            intent.putExtra(WhalePetService.EXTRA_START_CENTER_Y, loc[1] + ivWhale.height / 2)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        // 0.05 秒后隐藏图片，让悬浮窗的鲸鱼娘"接替"她的位置
        ivWhale.postDelayed({ ivWhale.visibility = View.INVISIBLE }, 50)
        toast(R.string.start_service)
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    /** 更新主界面余额文字。 */
    private fun setBalanceText(text: String) {
        tvBalance.text = text
    }

    /** 轻量键值存储（API key 只存本机） */
    object Prefs {
        private const val NAME = "whale_pet_prefs"
        private const val KEY_API = "deepseek_api_key"

        fun getApiKey(ctx: Context): String =
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                .getString(KEY_API, "") ?: ""

        fun saveApiKey(ctx: Context, key: String) {
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_API, key).apply()
        }

        private const val KEY_HIDE_RECENTS = "hide_from_recents"

        /** 是否在最近任务中隐藏：默认 true（与旧版 manifest 行为一致）。 */
        fun getHideFromRecents(ctx: Context): Boolean =
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_HIDE_RECENTS, true)

        fun setHideFromRecents(ctx: Context, hide: Boolean) {
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HIDE_RECENTS, hide).apply()
        }
    }
}
