package id.dowku

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.Future

open class MainActivity : Activity() {
    protected open val isSharePopup = false

    private data class RetainedState(
        val inspection: Inspection,
        val pendingDownload: (() -> List<DownloadEntry>)?
    )

    private lateinit var ui: DowkuUi
    private val palette get() = ui.palette
    private lateinit var themeMode: ThemeMode
    private lateinit var store: DownloadStore
    private lateinit var inspection: Inspection
    private lateinit var screen: FrameLayout
    private lateinit var navigation: LinearLayout
    private lateinit var downloadAction: LinearLayout
    private lateinit var home: ScrollView
    private lateinit var history: ScrollView
    private lateinit var historyBody: LinearLayout
    private lateinit var output: LinearLayout
    private lateinit var input: EditText
    private lateinit var inspectButton: LinearLayout
    private var showHistory = false
    private var collectionScroll = 0
    private var historyLimit = 40
    private var historyStructure = emptyList<DownloadEntry>()
    private var historySelection: MutableSet<String>? = null
    private var pendingDownload: (() -> List<DownloadEntry>)? = null
    private val progressIndicators = mutableMapOf<String, Pair<TextView, ProgressBar>>()
    private val onTransfersChanged: () -> Unit = { if (showHistory) renderHistory() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        themeMode = ThemeMode.load(newBase)
        themeMode.nightMode?.let { nightMode ->
            applyOverrideConfiguration(Configuration().apply { uiMode = nightMode })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = DowkuUi(this)
        store = DownloadStore.open(this)
        collectionScroll = savedInstanceState?.getInt("collectionScroll") ?: 0
        historyLimit = savedInstanceState?.getInt("historyLimit", historyLimit) ?: historyLimit
        @Suppress("DEPRECATION")
        val retainedState = lastNonConfigurationInstance as? RetainedState
        val retainedInspection = retainedState?.inspection
        inspection = retainedInspection ?: Inspection(applicationContext)
        pendingDownload = retainedState?.pendingDownload
        if (isSharePopup) {
            showPopup()
        } else {
            showMainWindow(savedInstanceState)
        }
        inspection.observer = {
            renderInspection(scrollToResult = !isSharePopup && !showHistory)
            if (isSharePopup) home.scrollTo(0, 0)
        }
        renderInspection()
        savedInstanceState?.let {
            val visibleScroll = if (showHistory) history else home
            val scrollY = it.getInt("scrollY")
            visibleScroll.post { visibleScroll.scrollTo(0, scrollY) }
        }
        if (savedInstanceState == null || (isSharePopup && retainedInspection == null)) receive(intent)
    }

    override fun onResume() {
        super.onResume()
        if (themeMode != ThemeMode.load(this)) recreate()
    }

    private fun showMainWindow(savedInstanceState: Bundle?) {
        showHistory = savedInstanceState?.getBoolean("history") ?: false
        historySelection = savedInstanceState?.getStringArrayList("historySelection")?.toMutableSet()
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false

        val root = ui.column().apply {
            setBackgroundColor(palette.paper)
            isFocusableInTouchMode = true
        }
        root.addView(topBar())
        screen = FrameLayout(this)
        root.addView(screen, LinearLayout.LayoutParams(-1, 0, 1f))
        downloadAction = limitedColumn().apply {
            ui.pad(this, 24, 10, 24, 10)
        }
        root.addView(downloadAction, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        navigation = ui.column()
        root.addView(navigation)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            navigation.visibility = if (insets.isVisible(WindowInsets.Type.ime())) View.GONE else View.VISIBLE
            insets
        }
        setContentView(root)
        home = homeScreen(savedInstanceState?.getString("link") ?: inspection.url)
        history = scroll()
        historyBody = pageColumn()
        history.addView(historyBody, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        store.observe(onTransfersChanged)
        switchTo(showHistory)
    }

    private fun showPopup() {
        val metrics = windowManager.currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val availableWidth = metrics.bounds.width() - bars.left - bars.right
        val availableHeight = metrics.bounds.height() - bars.top - bars.bottom
        val width = minOf(ui.dp(452), (availableWidth - ui.dp(32)).coerceAtLeast(1))
        val maxHeight = (availableHeight * 0.86f).toInt().coerceAtLeast(1)
        val root = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                    else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = ui.fill(palette.paper, 23, palette.stroke)
            clipToOutline = true
        }
        root.addView(ui.row().apply {
            ui.pad(this, 16, 10, 9, 10)
            addView(brandLogo())
            addView(ui.text("Dowku", 24, display = true), LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = ui.dp(11)
            })
            addView(FrameLayout(this@MainActivity).apply {
                contentDescription = "Tutup"
                background = ui.tap(Color.TRANSPARENT, 12)
                addView(ui.icon(Glyph.CLOSE, palette.muted), FrameLayout.LayoutParams(ui.dp(21), ui.dp(21), Gravity.CENTER))
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
        })
        root.addView(ui.rule(), LinearLayout.LayoutParams(-1, ui.dp(1)))
        output = ui.column().apply { ui.pad(this, 16, 4, 16, 15) }
        home = scroll().apply {
            addView(output, FrameLayout.LayoutParams(-1, -2))
        }
        root.addView(home, LinearLayout.LayoutParams(-1, 0, 1f))
        downloadAction = ui.column().apply { ui.pad(this, 16, 0, 16, 16) }
        root.addView(downloadAction, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        window.setGravity(Gravity.CENTER)
        window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        setFinishOnTouchOutside(true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!isSharePopup) {
            outState.putString("link", input.text.toString())
            outState.putBoolean("history", showHistory)
            historySelection?.let { outState.putStringArrayList("historySelection", ArrayList(it)) }
        }
        outState.putInt("collectionScroll", collectionScroll)
        outState.putInt("historyLimit", historyLimit)
        outState.putInt("scrollY", if (showHistory) history.scrollY else home.scrollY)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Used to retain the current inspection across configuration changes")
    override fun onRetainNonConfigurationInstance(): Any = RetainedState(inspection, pendingDownload)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST) return
        val download = pendingDownload ?: return
        pendingDownload = null
        startQueue(download())
    }

    @Deprecated("Uses the storage access framework document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != COOKIE_FILE_REQUEST || resultCode != RESULT_OK) return
        if (data == null) return
        val uris = buildSet {
            data.data?.let(::add)
            data.clipData?.let { files ->
                for (index in 0 until files.itemCount) files.getItemAt(index).uri?.let(::add)
            }
        }.filter { it.scheme == "content" }
        if (uris.isEmpty()) return
        settingsWorker.execute {
            val error = runCatching { SiteCookies.importFiles(applicationContext, uris) }.exceptionOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (error == null) {
                    showSiteCookies()
                } else {
                    toast((error as? MediaException)?.message ?: getString(R.string.site_cookies_read_error))
                }
            }
        }
    }

    override fun onDestroy() {
        if (::inspection.isInitialized) {
            inspection.observer = null
            if (!isChangingConfigurations) inspection.close()
        }
        if (::store.isInitialized) store.stopObserving(onTransfersChanged)
        super.onDestroy()
    }

    private fun receive(incoming: Intent?) {
        if (!isSharePopup) {
            if (incoming?.getBooleanExtra(DownloadService.EXTRA_SHOW_DOWNLOADS, false) == true) switchTo(true)
            return
        }
        val link = incoming?.takeIf { it.action == Intent.ACTION_SEND }?.let {
            runCatching { sharedLink(it) }.getOrNull()
        }
        if (link == null) {
            inspection.fail("Tautan HTTP atau HTTPS tidak ditemukan.")
        } else {
            inspection.analyze(link)
        }
    }

    private fun sharedLink(incoming: Intent): String? {
        val text = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)
        linkFrom(text?.toString().orEmpty())?.let { return it }
        val clip = incoming.clipData ?: return null
        for (index in 0 until clip.itemCount) {
            val item = clip.getItemAt(index)
            val link = linkFrom(item.text?.toString().orEmpty()) ?: httpLink(item.uri?.toString().orEmpty())
            if (link != null) return link
        }
        return null
    }

    private fun brandLogo() = ImageView(this).apply {
        layoutParams = LinearLayout.LayoutParams(ui.dp(34), ui.dp(34))
        setImageResource(R.drawable.dowku_logo)
        if (palette.isDark) {
            background = ui.fill(getColor(R.color.dowku_logo_tile), 9)
            ui.pad(this, 4, 4, 4, 4)
        }
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun topBar(): LinearLayout = ui.column().apply {
        val content = limitedColumn()
        val brand = ui.row().apply {
            ui.pad(this, 24, 8, 15, 8)
            minimumHeight = ui.dp(64)
            addView(brandLogo())
            addView(ui.text("Dowku", 24, display = true), LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = ui.dp(11)
            })
            addView(FrameLayout(this@MainActivity).apply {
                contentDescription = getString(R.string.settings)
                tooltipText = contentDescription
                background = ui.tap(Color.TRANSPARENT, 12)
                addView(ui.icon(Glyph.MORE, palette.muted),
                    FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER))
                setOnClickListener { showSettingsMenu(this) }
            }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
        }
        content.addView(brand)
        addView(content, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(ui.rule(), LinearLayout.LayoutParams(-1, ui.dp(1)))
    }

    private fun showSettingsMenu(anchor: View) {
        PopupMenu(this, anchor, Gravity.END).apply {
            menu.add(R.string.site_cookies).setOnMenuItemClickListener {
                showSiteCookies()
                true
            }
            val appearance = menu.addSubMenu(R.string.theme)
            for (mode in ThemeMode.entries) {
                appearance.add(0, mode.ordinal, mode.ordinal, mode.label).apply {
                    isChecked = mode == themeMode
                    setOnMenuItemClickListener {
                        if (mode != themeMode) {
                            mode.save(this@MainActivity)
                            recreate()
                        }
                        true
                    }
                }
            }
            appearance.setGroupCheckable(0, true, true)
            show()
        }
    }

    @Suppress("DEPRECATION")
    private fun showSiteCookies() {
        val sites = runCatching { SiteCookies.sites(this) }.getOrElse {
            toast(getString(R.string.site_cookies_read_error))
            return
        }
        val list = sites.joinToString("\n") { site ->
            if (site.active) site.domain else getString(R.string.site_cookies_expired, site.domain)
        }.ifEmpty { getString(R.string.site_cookies_missing) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.site_cookies)
            .setMessage(getString(R.string.site_cookies_description) + "\n\n" + list)
            .setNegativeButton(R.string.site_cookies_close, null)
            .setPositiveButton(R.string.site_cookies_import) { _, _ ->
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                runCatching { startActivityForResult(picker, COOKIE_FILE_REQUEST) }
                    .onFailure { toast(getString(R.string.site_cookies_read_error)) }
            }
        if (sites.isNotEmpty()) {
            dialog.setNeutralButton(R.string.site_cookies_remove) { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle(R.string.site_cookies_choose_site)
                    .setItems(sites.map { it.domain }.toTypedArray()) { _, index ->
                        removeSiteCookies(sites[index].domain)
                    }
                    .setNegativeButton(R.string.site_cookies_close, null)
                    .show()
            }
        }
        dialog.show()
    }

    private fun removeSiteCookies(domain: String) {
        settingsWorker.execute {
            val result = runCatching { SiteCookies.remove(applicationContext, domain) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { showSiteCookies() }
                    .onFailure { toast(getString(R.string.site_cookies_remove_error)) }
            }
        }
    }

    private fun switchTo(historySelected: Boolean) {
        if (showHistory != historySelected || screen.childCount == 0) {
            showHistory = historySelected
            screen.removeAllViews()
            screen.addView(if (historySelected) history else home, FrameLayout.LayoutParams(-1, -1))
            renderNavigation()
        }
        if (historySelected) {
            hideKeyboard()
            renderHistory()
        } else if (historySelection != null) {
            setHistorySelectionMode(false)
        }
        updateDownloadAction()
    }

    private fun renderNavigation() {
        navigation.removeAllViews()
        navigation.setBackgroundColor(palette.surface)
        navigation.addView(ui.rule(), LinearLayout.LayoutParams(-1, ui.dp(1)))
        val holder = limitedColumn()
        val tabs = ui.row().apply { ui.pad(this, 16, 5, 16, 5) }
        listOf(false to "Beranda", true to "Unduhan").forEach { (dest, label) ->
            val active = showHistory == dest
            val color = if (active) palette.accent else palette.muted
            val item = ui.column().apply {
                contentDescription = label
                isSelected = active
                gravity = Gravity.CENTER
                minimumHeight = ui.dp(58)
                background = ui.tap(Color.TRANSPARENT, 15)
                addView(FrameLayout(this@MainActivity).apply {
                    background = ui.fill(if (active) palette.leaf else Color.TRANSPARENT, 17)
                    addView(ui.icon(if (dest) Glyph.HISTORY else Glyph.DOWNLOAD, color),
                        FrameLayout.LayoutParams(ui.dp(20), ui.dp(20), Gravity.CENTER))
                }, LinearLayout.LayoutParams(ui.dp(57), ui.dp(29)))
                ui.space(this, 3)
                addView(ui.text(label, 12, color, bold = active).apply {
                    gravity = Gravity.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                setOnClickListener { switchTo(dest) }
            }
            tabs.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
        }
        holder.addView(tabs)
        navigation.addView(holder, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
    }

    private fun homeScreen(initial: String): ScrollView = scroll().apply {
        val body = pageColumn()
        body.addView(ui.text("Unduh media", 45, display = true).apply { accessibilityHeading() })
        ui.space(body, 9)
        body.addView(ui.text("Simpan video, audio, dan gambar dari tautan.", 16, palette.muted))
        ui.space(body, 29)

        val form = ui.column().apply {
            background = ui.fill(palette.surface, 22, palette.stroke)
            ui.pad(this, 15, 17, 15, 15)
        }
        val inputLabel = ui.text("Tautan media", 14, bold = true).apply { labelFor = INPUT_ID }
        ui.pad(inputLabel, 3, 0, 0, 0)
        form.addView(inputLabel)
        ui.space(form, 9)
        val field = ui.row().apply {
            background = ui.fill(palette.paper, 13, palette.stroke)
            ui.pad(this, 12, 4, 5, 4)
        }
        field.addView(ui.icon(Glyph.LINK, palette.muted), LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)))
        input = EditText(this@MainActivity).apply {
            id = INPUT_ID
            hint = "https://"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = 15f
            setTextColor(palette.ink)
            setHintTextColor(palette.muted)
            background = null
            minimumHeight = ui.dp(49)
            ui.pad(this, 10, 0, 8, 0)
            setText(initial)
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    if (!inspection.loading) analyze()
                    true
                } else false
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    if (text?.toString() != inspection.url && (inspection.url.isNotEmpty() || inspection.error.isNotEmpty())) {
                        inspection.reset()
                    }
                }
                override fun afterTextChanged(editable: android.text.Editable?) = Unit
            })
        }
        field.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        field.addView(ui.button("Tempel", Glyph.PASTE, primary = false, onClick = ::paste))
        form.addView(field)
        ui.space(form, 12)
        inspectButton = ui.button("Periksa tautan", Glyph.ARROW, onClick = ::analyze)
        form.addView(inspectButton, LinearLayout.LayoutParams(-1, -2))
        body.addView(form, LinearLayout.LayoutParams(-1, -2))

        output = ui.column()
        body.addView(output, LinearLayout.LayoutParams(-1, -2))
        addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }

    private fun renderInspection(scrollToResult: Boolean = false) {
        if (!::output.isInitialized) return
        output.removeAllViews()
        updateDownloadAction()
        if (!isSharePopup) {
            inspectButton.alpha = if (inspection.loading) 0.65f else 1f
            inspectButton.isEnabled = !inspection.loading
        }
        if (inspection.itemIndex != null) {
            ui.space(output, 15)
            output.addView(ui.button("Kembali ke daftar", primary = false) {
                inspection.leaveItem()
                renderInspection()
                home.post { home.scrollTo(0, collectionScroll) }
            })
        }
        val result = inspection.source
        val collection = inspection.collection
        when {
            inspection.loading -> {
                ui.space(output, 17)
                val waiting = ui.row().apply {
                    ui.pad(this, 16, 13, 16, 13)
                    background = ui.fill(palette.leaf, 13)
                    val spinner = ProgressBar(this@MainActivity).apply {
                        indeterminateTintList = ColorStateList.valueOf(palette.accent)
                    }
                    addView(spinner, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)))
                    val caption = ui.text("Mencari format yang tersedia…", 14, palette.accent, bold = true)
                    caption.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    addView(caption, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(12) })
                }
                output.addView(waiting)
            }
            result != null -> {
                if (!isSharePopup) {
                    ui.space(output, 26)
                    output.addView(ui.text("Format tersedia", 24, display = true).apply { accessibilityHeading() })
                }
                ui.space(output, 12)
                val source = ui.column().apply {
                    background = ui.fill(palette.leaf, 15)
                    ui.pad(this, 15, 13, 15, 13)
                    addView(ui.text(result.title, 16, bold = true).apply {
                        maxLines = 3
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    ui.space(this, 5)
                    addView(ui.text(result.host, 13, palette.accent))
                }
                output.addView(source)
                ui.space(output, 12)
                output.addView(formatTabs(result))
                ui.space(output, 9)
                output.addView(formatChoices(result))
            }
            collection != null && inspection.itemIndex == null -> renderCollection(collection)
            else -> {
                if (inspection.error.isNotEmpty()) {
                    ui.space(output, 14)
                    output.addView(ui.text(inspection.error, 14, palette.danger).apply {
                        background = ui.fill(palette.blush, 13)
                        ui.pad(this, 14, 13, 14, 13)
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    })
                }
                if (isSharePopup && inspection.error.isNotEmpty() && inspection.url.isNotEmpty()) {
                    ui.space(output, 10)
                    output.addView(ui.button("Coba lagi", primary = false) {
                        val index = inspection.itemIndex
                        if (index == null) inspection.analyze(inspection.url) else inspection.openItem(index)
                    })
                } else if (!isSharePopup && inspection.itemIndex == null) showShareTip()
            }
        }
        if (scrollToResult && (result != null || collection != null)) home.post {
            val availableScroll = home.getChildAt(0).height - home.height
            if (collection != null || availableScroll >= ui.dp(110)) home.smoothScrollTo(0, output.top - ui.dp(10))
        }
    }

    private fun updateDownloadAction() {
        if (showHistory) {
            updateHistoryAction()
            return
        }
        val collection = inspection.collection.takeIf { inspection.itemIndex == null }
        val count = if (collection == null) 0 else collection.items.indices.count(inspection::isItemSelected)
        val label = if (collection != null) "Unduh $count media" else "Unduh pilihan"
        val enabled = inspection.selection != null || count > 0
        val visible = inspection.source != null || collection != null
        downloadAction.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        downloadAction.removeAllViews()
        downloadAction.addView(ui.button(label, Glyph.DOWNLOAD, onClick = ::downloadSelected).apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.55f
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun downloadSelected() {
        val collection = inspection.collection
        val result = inspection.source
        val choice = inspection.selection
        val items = when {
            result != null && choice != null -> {
                val itemTitle = inspection.itemIndex?.let { collection?.items?.getOrNull(it)?.title }
                val title = when {
                    itemTitle != null -> itemTitle
                    choice.kind == MediaKind.IMAGE && choice.label != "File asli" -> "${result.title} - ${choice.label}"
                    else -> result.title
                }
                listOf(title to choice)
            }
            collection != null && inspection.itemIndex == null -> collection.items.mapIndexedNotNull { index, item ->
                if (inspection.isItemSelected(index)) item.batchChoice(inspection.audioOnly)?.let { item.title to it } else null
            }
            else -> emptyList()
        }
        if (items.isNotEmpty()) {
            val transfers = store
            queue { transfers.enqueue(items) }
        }
    }

    private fun renderCollection(collection: MediaCollection) {
        ui.space(output, if (isSharePopup) 12 else 24)
        output.addView(ui.text("Daftar media", 24, display = true).apply { accessibilityHeading() })
        ui.space(output, 11)
        output.addView(ui.column().apply {
            background = ui.fill(palette.leaf, 15)
            ui.pad(this, 15, 13, 15, 13)
            addView(ui.text(collection.title, 16, bold = true).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            })
            ui.space(this, 5)
            addView(ui.text(details(collection.host, "${collection.items.size} media"), 13, palette.accent))
        })
        if (collection.hasAudioOptions) {
            ui.space(output, 12)
            output.addView(ui.row().apply {
                for ((audioOnly, label) in listOf(false to "Format terbaik", true to "Audio MP3")) {
                    val selected = inspection.audioOnly == audioOnly
                    addView(ui.text(label, 14, if (selected) palette.onAccent else palette.accent, bold = true).apply {
                        minimumHeight = ui.dp(48)
                        gravity = Gravity.CENTER
                        background = if (selected) ui.tap(palette.accent, 12, emphasized = true)
                            else ui.tap(palette.surface, 12, palette.stroke)
                        isSelected = selected
                        setOnClickListener {
                            inspection.audioOnly = audioOnly
                            renderInspection()
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (audioOnly) marginStart = ui.dp(7)
                    })
                }
            })
        }
        val actions = ui.row()
        val count = ui.text("", 13, palette.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val toggleAll = ui.text("", 14, palette.accent, bold = true).apply {
            minimumHeight = ui.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            ui.pad(this, 10, 0, 10, 0)
            background = ui.tap(Color.TRANSPARENT, 12)
        }
        val eligible = collection.items.indices.filter(inspection::isItemEligible)
        fun updateSelection() {
            val selected = eligible.count(inspection::isItemSelected)
            count.text = getString(R.string.selected_count, selected)
            toggleAll.setText(
                if (selected == eligible.size) R.string.collection_clear_selection else R.string.collection_select_all
            )
            updateDownloadAction()
        }
        toggleAll.setOnClickListener {
            if (eligible.all(inspection::isItemSelected)) inspection.selectedItems.removeAll(eligible.toSet())
            else inspection.selectedItems.addAll(eligible)
            renderInspection()
        }
        actions.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(toggleAll, LinearLayout.LayoutParams(-2, -2))
        output.addView(actions)

        val list = ui.column().apply { background = ui.fill(palette.surface, 15, palette.stroke) }
        collection.items.take(inspection.itemLimit).forEachIndexed { index, item ->
            if (index > 0) list.addView(ui.rule(), LinearLayout.LayoutParams(-1, ui.dp(1)).apply {
                marginStart = ui.dp(12)
                marginEnd = ui.dp(12)
            })
            list.addView(ui.row().apply {
                ui.pad(this, 6, 5, 8, 5)
                val checkbox = CheckBox(this@MainActivity).apply {
                    contentDescription = "Pilih ${item.title}"
                    buttonTintList = ColorStateList.valueOf(palette.accent)
                    isEnabled = inspection.isItemEligible(index)
                    isChecked = inspection.isItemSelected(index)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) inspection.selectedItems.add(index) else inspection.selectedItems.remove(index)
                        updateSelection()
                    }
                }
                addView(checkbox, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
                val itemTitle = ui.text(item.title, 15, bold = true).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    ui.pad(this, 0, 0, 8, 0)
                }
                addView(itemTitle, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.button("Format", primary = false) {
                    collectionScroll = home.scrollY
                    inspection.openItem(index)
                }.apply { contentDescription = "Format ${item.title}" })
            })
        }
        output.addView(list)
        if (inspection.itemLimit < collection.items.size) {
            ui.space(output, 9)
            output.addView(ui.button("Tampilkan lebih banyak", primary = false) {
                inspection.itemLimit += COLLECTION_PAGE_SIZE
                renderInspection()
            }, LinearLayout.LayoutParams(-1, -2))
        }
        updateSelection()
    }

    private fun showShareTip() {
        ui.space(output, 23)
        output.addView(ui.row().apply {
            gravity = Gravity.TOP
            ui.pad(this, 1, 0, 1, 0)
            addView(ui.tile(Glyph.SHARE, 43, 19))
            val copy = ui.column()
            copy.addView(ui.text("Bagikan ke Dowku", 15, bold = true))
            ui.space(copy, 4)
            copy.addView(ui.text("Dari browser atau aplikasi lain, pilih Bagikan lalu Dowku.", 14, palette.muted))
            addView(copy, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = ui.dp(12)
                topMargin = ui.dp(1)
            })
        })
    }

    private fun formatTabs(source: MediaSource): View = ui.row().apply {
        val kinds = MediaKind.entries.filter { kind -> source.choices.any { it.kind == kind } }
        for (kind in kinds) {
            val active = inspection.kind == kind
            val color = if (active) palette.onAccent else palette.accent
            val tab = ui.row().apply {
                minimumHeight = ui.dp(46)
                gravity = Gravity.CENTER
                background = if (active) ui.tap(palette.accent, 12, emphasized = true)
                    else ui.tap(palette.surface, 12, palette.stroke)
                isSelected = active
                contentDescription = kind.label
                addView(ui.icon(kind.glyph(), color), LinearLayout.LayoutParams(ui.dp(17), ui.dp(17)))
                addView(ui.text(kind.label, 13, color, bold = true).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(6) })
                setOnClickListener {
                    if (inspection.kind == kind) return@setOnClickListener
                    inspection.kind = kind
                    inspection.selection = source.choices.first { it.kind == kind }
                    inspection.showAllFormats = false
                    renderInspection()
                }
            }
            addView(tab, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (kind != kinds.first()) marginStart = ui.dp(6)
            })
        }
    }

    private fun formatChoices(source: MediaSource): View = ui.column().apply {
        val choices = source.choices.filter { it.kind == inspection.kind }
        val visibleChoices = if (inspection.showAllFormats) choices else choices.take(5)
        background = ui.fill(palette.surface, 15, palette.stroke)
        ui.pad(this, 1, 1, 1, 1)
        fun showSelection() {
            for ((index, choice) in visibleChoices.withIndex()) {
                val option = getChildAt(index * 2) as LinearLayout
                val checked = choice == inspection.selection
                option.isSelected = checked
                option.background = ui.tap(if (checked) palette.leaf else palette.surface, 13)
                option.getChildAt(1).visibility = if (checked) View.VISIBLE else View.INVISIBLE
            }
        }
        visibleChoices.forEachIndexed { index, choice ->
            if (index > 0) addView(ui.rule(), LinearLayout.LayoutParams(-1, ui.dp(1)).apply {
                marginStart = ui.dp(12)
                marginEnd = ui.dp(12)
            })
            val option = ui.row().apply {
                minimumHeight = ui.dp(55)
                ui.pad(this, 13, 8, 12, 8)
                val left = ui.column().apply {
                    addView(ui.text(choice.label, 15, bold = true))
                    ui.space(this, 4)
                    addView(ui.text(choice.detail, 13, palette.muted))
                }
                addView(left, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.icon(Glyph.CHECK, palette.accent), LinearLayout.LayoutParams(ui.dp(21), ui.dp(21)))
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = "android.widget.RadioButton"
                        info.isCheckable = true
                        info.isChecked = isSelected
                    }
                }
                setOnClickListener {
                    inspection.selection = choice
                    showSelection()
                }
            }
            addView(option)
        }
        if (choices.size > 5) {
            val action = if (inspection.showAllFormats) "Tampilkan lebih sedikit" else "Tampilkan semua ${choices.size} pilihan"
            addView(ui.text(action, 14, palette.accent, bold = true).apply {
                minimumHeight = ui.dp(49)
                gravity = Gravity.CENTER
                background = ui.tap(Color.TRANSPARENT, 12)
                setOnClickListener {
                    inspection.showAllFormats = !inspection.showAllFormats
                    renderInspection()
                }
            })
        }
        showSelection()
    }

    private fun renderHistory(rebuild: Boolean = false) {
        val entries = store.snapshot()
        val structure = entries.map { it.copy(progress = -1) }
        if (!rebuild && historyBody.childCount > 0 && structure == historyStructure) {
            entries.forEach { entry ->
                progressIndicators[entry.id]?.let { (label, bar) -> setProgress(entry, label, bar) }
            }
            return
        }
        historyStructure = structure
        val past = entries.filter { it.status.inHistory }
        if (past.isEmpty()) historySelection = null
        else historySelection?.retainAll(past.mapTo(hashSetOf()) { it.id })
        if (showHistory) updateHistoryAction()
        val previousOffset = history.scrollY
        historyBody.removeAllViews()
        progressIndicators.clear()
        historyBody.addView(ui.text("Unduhan", 43, display = true).apply { accessibilityHeading() })
        ui.space(historyBody, 8)
        historyBody.addView(ui.text("File baru dikelompokkan menurut jenisnya di Download/Dowku.", 16, palette.muted))
        ui.space(historyBody, 25)

        if (entries.isEmpty()) {
            historyBody.addView(ui.column().apply {
                background = ui.fill(palette.surface, 20, palette.stroke)
                gravity = Gravity.CENTER_HORIZONTAL
                ui.pad(this, 21, 27, 21, 23)
                addView(ui.tile(Glyph.HISTORY, 53, 25))
                ui.space(this, 13)
                addView(ui.text("Belum ada unduhan", 19, bold = true))
                ui.space(this, 7)
                addView(ui.text("Media yang kamu unduh akan muncul di sini.", 14, palette.muted).apply {
                    gravity = Gravity.CENTER
                })
                ui.space(this, 16)
                addView(ui.button("Unduh media", Glyph.ARROW, primary = false) { switchTo(false) })
            })
            return
        }

        val active = entries.filter { it.status.active }.asReversed()
        val paused = entries.filter { it.status == DownloadStatus.PAUSED }
        for ((heading, items) in listOf("Sedang diproses" to active, "Dijeda" to paused, "Riwayat" to past)) {
            if (items.isEmpty()) continue
            historyBody.addView(ui.text(heading, 20, display = true).apply { accessibilityHeading() })
            if (items.first().status.inHistory && historySelection == null) {
                ui.space(historyBody, 10)
                historyBody.addView(historyControls())
            }
            ui.space(historyBody, 10)
            for (entry in items.take(historyLimit)) {
                historyBody.addView(transferCard(entry))
                ui.space(historyBody, 9)
            }
            if (items.size > historyLimit) {
                historyBody.addView(ui.button("Tampilkan lebih banyak", primary = false) {
                    historyLimit += 40
                    renderHistory(rebuild = true)
                }, LinearLayout.LayoutParams(-1, -2))
            }
            ui.space(historyBody, 15)
        }
        if (previousOffset > 0) history.post { history.scrollTo(0, previousOffset) }
    }

    private fun historyControls() = ui.row().apply {
        addView(ui.button(getString(R.string.history_select), primary = false) {
            setHistorySelectionMode(true)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ui.button(getString(R.string.history_remove_all), primary = false) {
            val ids = store.snapshot().filter { it.status.inHistory }.mapTo(hashSetOf()) { it.id }
            if (ids.isNotEmpty()) confirmHistoryRemoval(ids, R.string.history_remove_all)
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(8) })
    }

    private fun setHistorySelectionMode(selecting: Boolean) {
        historySelection = if (selecting) mutableSetOf() else null
        renderHistory(rebuild = true)
    }

    private fun updateHistoryAction() {
        val selected = historySelection
        downloadAction.visibility = if (selected == null) View.GONE else View.VISIBLE
        if (selected == null) return
        downloadAction.removeAllViews()
        downloadAction.addView(ui.text(getString(R.string.selected_count, selected.size), 13, palette.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        ui.space(downloadAction, 7)
        downloadAction.addView(ui.row().apply {
            addView(ui.button(getString(R.string.history_selection_cancel), primary = false) {
                setHistorySelectionMode(false)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.button(getString(R.string.history_remove_selected)) {
                if (selected.isNotEmpty()) confirmHistoryRemoval(selected.toSet())
            }.apply {
                isEnabled = selected.isNotEmpty()
                alpha = if (isEnabled) 1f else 0.55f
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(8) })
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun confirmHistoryRemoval(ids: Set<String>, title: Int = R.string.history_remove_selected) {
        val hasFiles = store.snapshot().any { it.id in ids && it.hasDownloadUri }
        val deleteFileOption = if (hasFiles) CheckBox(this).apply {
            setText(R.string.history_remove_files_option)
            minimumHeight = ui.dp(48)
            buttonTintList = ColorStateList.valueOf(palette.accent)
        } else null
        val selection = historySelection
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(resources.getQuantityString(R.plurals.history_remove_message, ids.size, ids.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.history_remove) { _, _ ->
                val deleteFiles = deleteFileOption?.isChecked == true
                store.removeHistory(ids, deleteFiles) { result ->
                    if (isFinishing || isDestroyed) return@removeHistory
                    if (selection != null && historySelection === selection && selection.isEmpty()) {
                        setHistorySelectionMode(false)
                    }
                    when {
                        result == null -> toast(getString(R.string.history_remove_failed))
                        result.fileFailures > 0 -> toast(resources.getQuantityString(
                            R.plurals.history_remove_files_failed, result.fileFailures, result.fileFailures
                        ))
                        result.removed > 0 -> toast(getString(
                            if (deleteFiles) R.string.history_removed_with_files else R.string.history_removed
                        ))
                    }
                }
            }
        if (deleteFileOption != null) {
            dialog.setView(ui.column().apply {
                ui.pad(this, 20, 0, 20, 0)
                addView(deleteFileOption)
            })
        }
        dialog.show().getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(palette.danger)
    }

    private fun transferCard(entry: DownloadEntry): View = ui.column().apply {
        val selected = historySelection?.takeIf { entry.status.inHistory }
        fun updateCardStyle(checked: Boolean) {
            background = ui.fill(if (checked) palette.leaf else palette.surface, 17,
                if (checked) palette.accent else palette.stroke)
        }
        updateCardStyle(selected?.contains(entry.id) == true)
        ui.pad(this, 12, 10, 6, 12)
        val top = ui.row()
        top.addView(ui.tile(entry.choice.kind.glyph(), 41, 20))
        val meta = ui.column()
        val title = entry.filename.ifBlank { entry.title }
        meta.addView(ui.text(title, 15, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        ui.space(meta, 4)
        val status = ui.text("", 13, if (entry.status == DownloadStatus.FAILED) palette.danger else palette.muted)
        meta.addView(status)
        top.addView(meta, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(10) })
        if (selected != null) {
            val checkbox = CheckBox(this@MainActivity).apply {
                contentDescription = getString(R.string.history_select_item, title)
                buttonTintList = ColorStateList.valueOf(palette.accent)
                isChecked = entry.id in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(entry.id) else selected.remove(entry.id)
                    updateCardStyle(checked)
                    updateHistoryAction()
                }
            }
            top.addView(checkbox, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            top.background = ui.tap(Color.TRANSPARENT, 12)
            top.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            top.setOnClickListener { checkbox.toggle() }
        } else {
            val menu = FrameLayout(this@MainActivity).apply {
                background = ui.tap(Color.TRANSPARENT, 12)
                contentDescription = "Opsi unduhan $title"
                addView(ui.icon(Glyph.MORE, palette.muted), FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER))
                setOnClickListener { showTransferMenu(it, entry.id) }
            }
            top.addView(menu, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            if (entry.status == DownloadStatus.COMPLETE) {
                top.background = ui.tap(Color.TRANSPARENT, 12)
                top.setOnClickListener { open(entry) }
            }
        }
        addView(top)
        val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = ColorStateList.valueOf(palette.accent)
            indeterminateTintList = ColorStateList.valueOf(palette.accent)
            progressBackgroundTintList = ColorStateList.valueOf(palette.leaf)
            max = 100
        }
        addView(bar, LinearLayout.LayoutParams(-1, ui.dp(5)).apply {
            topMargin = ui.dp(9)
            marginEnd = ui.dp(10)
        })
        setProgress(entry, status, bar)
        if (entry.status.active) progressIndicators[entry.id] = status to bar
        if (entry.message.isNotBlank()) {
            ui.space(this, 6)
            val message = ui.text(entry.message, 13, palette.danger)
            ui.pad(message, 0, 0, 10, 1)
            addView(message)
        }
    }

    private fun setProgress(entry: DownloadEntry, label: TextView, bar: ProgressBar) {
        val showProgress = entry.status.active || entry.status == DownloadStatus.PAUSED
        val value = if (showProgress && entry.progress >= 0) "${entry.progress}%" else ""
        val type = if (entry.choice.mode == TransferMode.AUTO && entry.choice.extension.isEmpty()) "Media" else entry.choice.kind.label
        label.text = details(type, entry.status.label, value)
        bar.visibility = if (entry.status == DownloadStatus.DOWNLOADING || entry.status == DownloadStatus.SAVING) View.VISIBLE else View.GONE
        bar.isIndeterminate = entry.progress < 0
        if (entry.progress >= 0) bar.progress = entry.progress
    }

    private fun showTransferMenu(anchor: View, id: String) {
        val entry = store.get(id) ?: return
        PopupMenu(this, anchor).apply {
            if (entry.status.canPause) menu.add("Jeda").setOnMenuItemClickListener {
                runCatching { DownloadService.pause(this@MainActivity, id) }
                    .onFailure { toast("Unduhan tidak dapat dijeda.") }
                true
            }
            if (entry.status.canPause || entry.status == DownloadStatus.PAUSED) {
                menu.add("Batalkan").setOnMenuItemClickListener {
                    runCatching { DownloadService.cancel(this@MainActivity, id) }
                        .onFailure { toast("Unduhan tidak dapat dibatalkan.") }
                    true
                }
            }
            when (entry.status) {
                DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING -> Unit
                DownloadStatus.PAUSING, DownloadStatus.CANCELING, DownloadStatus.SAVING -> return
                DownloadStatus.COMPLETE -> {
                    menu.add("Buka file").setOnMenuItemClickListener { open(entry); true }
                    menu.add("Bagikan file").setOnMenuItemClickListener { share(entry); true }
                }
                DownloadStatus.PAUSED, DownloadStatus.CANCELED, DownloadStatus.FAILED -> menu
                    .add(if (entry.status == DownloadStatus.PAUSED) "Lanjutkan" else "Coba lagi")
                    .setOnMenuItemClickListener {
                        val transfers = store
                        queue {
                            transfers.update(id) {
                                if (it.status == entry.status) it.copy(status = DownloadStatus.QUEUED, progress = -1, message = "")
                                else it
                            }
                            listOfNotNull(transfers.get(id)?.takeIf { it.status == DownloadStatus.QUEUED })
                        }
                        true
                    }
            }
            if (!entry.status.active) menu.add(R.string.history_remove_entry).setOnMenuItemClickListener {
                if (entry.hasDownloadUri) confirmHistoryRemoval(setOf(id), R.string.history_remove_entry)
                else store.remove(id)
                true
            }
            show()
        }
    }

    private fun open(entry: DownloadEntry) {
        val uri = Uri.parse(entry.uri)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, entry.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(intent) }.onFailure { toast("File tidak dapat dibuka di perangkat ini.") }
    }

    private fun share(entry: DownloadEntry) {
        val uri = Uri.parse(entry.uri)
        val intent = Intent(Intent.ACTION_SEND).setType(entry.mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, "Bagikan file")) }
            .onFailure { toast("File tidak dapat dibagikan.") }
    }

    private fun queue(download: () -> List<DownloadEntry>) {
        if (pendingDownload != null) return
        // ShareActivity uses the same prompt history as MainActivity.
        val preferences = getSharedPreferences(MainActivity::class.java.simpleName, MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean("asked_notifications", false)
        ) {
            pendingDownload = download
            preferences.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_REQUEST)
        } else {
            startQueue(download())
        }
    }

    private fun startQueue(entries: List<DownloadEntry>) {
        if (entries.isEmpty()) return
        val started = runCatching { DownloadService.start(this) }.isSuccess
        if (!started) {
            store.failQueued("Android tidak dapat memulai unduhan.", entries.map { it.id }.toSet())
        }
        if (isSharePopup) {
            if (started) {
                toast(if (entries.size == 1) "Masuk antrean unduhan." else "${entries.size} media masuk antrean unduhan.")
                finish()
            } else {
                toast("Android tidak dapat memulai unduhan.")
            }
            return
        }
        switchTo(true)
        history.smoothScrollTo(0, 0)
    }

    private fun analyze() {
        val link = linkFrom(input.text.toString())
        if (link == null) {
            inspection.fail("Masukkan tautan HTTP atau HTTPS yang valid.")
            return
        }
        setLink(link)
        hideKeyboard()
        inspection.analyze(link)
    }

    private fun paste() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val value = clipboard.primaryClip?.let { if (it.itemCount > 0) it.getItemAt(0).text?.toString() else null }
        val link = linkFrom(value.orEmpty())
        if (link == null) toast("Papan klip tidak berisi tautan HTTP atau HTTPS.")
        else setLink(link)
    }

    private fun setLink(link: String) {
        input.setText(link)
        input.setSelection(0)
    }

    private fun hideKeyboard() {
        currentFocus?.let {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun scroll() = ScrollView(this).apply {
        clipToPadding = false
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    private fun pageColumn() = limitedColumn().apply { ui.pad(this, 24, 31, 24, 26) }

    private fun limitedColumn(): LinearLayout = object : LinearLayout(this) {
        init { orientation = VERTICAL }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(ui.dp(620))
            super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
        }
    }

    private fun View.accessibilityHeading() { isAccessibilityHeading = true }

    private class Inspection(private val context: android.content.Context) {
        private val worker = Executors.newSingleThreadExecutor()
        private val main = Handler(Looper.getMainLooper())
        private var task: Future<*>? = null
        private var revision = 0
        var observer: (() -> Unit)? = null
        var url = ""
            private set
        var loading = false
            private set
        var error = ""
            private set
        var source: MediaSource? = null
            private set
        var collection: MediaCollection? = null
            private set
        var itemIndex: Int? = null
            private set
        val selectedItems = mutableSetOf<Int>()
        var audioOnly = false
        var itemLimit = COLLECTION_PAGE_SIZE
        var kind: MediaKind? = null
        var selection: MediaChoice? = null
        var showAllFormats = false

        fun analyze(link: String) {
            clear()
            url = link
            launch({ MediaEngine.inspect(context, link) }) { result ->
                when (result) {
                    is MediaSource -> showSource(result)
                    is MediaCollection -> {
                        collection = result
                        selectedItems.addAll(result.items.indices)
                    }
                }
            }
        }

        fun openItem(index: Int) {
            val item = collection?.items?.getOrNull(index) ?: return
            clearSource()
            itemIndex = index
            launch({ MediaEngine.inspectItem(context, item) }, ::showSource)
        }

        fun leaveItem() {
            cancelTask()
            clearSource()
            itemIndex = null
        }

        fun isItemEligible(index: Int): Boolean =
            !audioOnly || collection?.items?.get(index)?.canConvertToMp3 == true

        fun isItemSelected(index: Int): Boolean = index in selectedItems && isItemEligible(index)

        private fun showSource(result: MediaSource) {
            source = result
            selection = result.choices.first()
            kind = selection?.kind
        }

        private fun <T> launch(work: () -> T, show: (T) -> Unit) {
            cancelTask()
            loading = true
            val request = revision
            observer?.invoke()
            task = worker.submit {
                val result = runCatching(work)
                main.post {
                    if (revision == request) {
                        loading = false
                        result.onSuccess(show).onFailure { error = messageFor(it, true) }
                        observer?.invoke()
                    }
                }
            }
        }

        fun fail(message: String) {
            clear()
            error = message
            observer?.invoke()
        }

        fun reset() {
            clear()
            observer?.invoke()
        }

        fun close() {
            clear()
            worker.shutdownNow()
        }

        private fun cancelTask() {
            revision++
            task?.cancel(true)
            task = null
            loading = false
        }

        private fun clearSource() {
            error = ""
            source = null
            kind = null
            selection = null
            showAllFormats = false
        }

        private fun clear() {
            cancelTask()
            clearSource()
            url = ""
            collection = null
            itemIndex = null
            selectedItems.clear()
            audioOnly = false
            itemLimit = COLLECTION_PAGE_SIZE
        }
    }

    companion object {
        private const val INPUT_ID = 0x112233
        private const val COLLECTION_PAGE_SIZE = 25
        private const val NOTIFICATION_PERMISSION_REQUEST = 1
        private const val COOKIE_FILE_REQUEST = 2
        private val settingsWorker = Executors.newSingleThreadExecutor()
    }
}
