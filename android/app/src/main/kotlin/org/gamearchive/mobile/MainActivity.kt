package org.gamearchive.mobile

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val db by lazy { Catalog.get(this) }
    private val storage by lazy { Storage(this) }
    private val secrets by lazy { Secrets(this) }

    private lateinit var list: ListView
    private lateinit var summary: TextView
    private lateinit var statusCard: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusMeta: TextView
    private lateinit var statusBar: ProgressBar
    private lateinit var startButton: Button
    private lateinit var pauseButton: Button
    private lateinit var retryBanner: Button
    private lateinit var tabRow: LinearLayout
    private lateinit var typeTabRow: LinearLayout
    private lateinit var search: EditText
    private lateinit var platform: Spinner
    private lateinit var kind: Spinner
    private lateinit var watchButton: Button
    private lateinit var resultCount: TextView

    private var all = emptyList<Repo>()
    private var visible = emptyList<Repo>()
    private var busy = false
    @Volatile private var syncing = false
    private var exportId: String? = null
    private var lastQuery = ""
    private var nextPage = 1

    // Collection tabs (0..6)
    private val groups = listOf(
        "Todos",
        "Monitor",
        "Baixando / Fila",
        "Não baixados",
        "Baixados",
        "Com erros",
        "Para revisar"
    )
    private var group = 0
    private var selectedGrade: Grade? = null
    private var selectedHost: String? = null
    private var routeFilter: Route? = null
    private var kindChipFilter: Kind? = null
    private var checks = emptyMap<String, Check>()
    private var discoveries = emptyList<String>()
    private val watch by lazy { Discovery.prefs(this) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (::summary.isInitialized) refresh()
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundBg(fill: Int, radiusDp: Int = 10, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun gradientBg(start: Int, end: Int, radiusDp: Int = 14) =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(start, end)).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun label(text: String, size: Float = 14f, color: Int = Color.rgb(28, 43, 61), bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun colorButton(text: String, fill: Int, stroke: Int, textColor: Int, action: () -> Unit) =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(36)
            minimumHeight = dp(36)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setTextColor(textColor)
            background = roundBg(fill, 9, stroke, 1)
            setOnClickListener { action() }
        }

    private fun pillTag(text: String, bg: Int, fg: Int, size: Float = 10.5f) =
        label(text, size, fg, true).apply {
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = roundBg(bg, 6)
        }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun rowButtons(gapDp: Int = 6, vararg buttons: View): View {
        val box = row()
        buttons.forEachIndexed { idx, b ->
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (idx > 0) lp.leftMargin = dp(gapDp)
            box.addView(b, lp)
        }
        return box
    }

    // Vibrant semantic palettes for Console, Kind, and Route
    private fun platformColor(p: Platform): Pair<Int, Int> = when (p) {
        Platform.SWITCH, Platform.SWITCH2, Platform.SWITCH_BOTH ->
            Color.rgb(254, 226, 226) to Color.rgb(185, 28, 28) // Red
        Platform.X360, Platform.XBOX, Platform.XONE, Platform.XSERIES ->
            Color.rgb(220, 252, 231) to Color.rgb(21, 128, 61) // Green
        Platform.PS5, Platform.PS4, Platform.PS3, Platform.PS2, Platform.PS1, Platform.PSP, Platform.VITA ->
            Color.rgb(219, 234, 254) to Color.rgb(29, 78, 216) // Blue
        Platform.WIIU, Platform.WII, Platform.GAMECUBE ->
            Color.rgb(237, 233, 254) to Color.rgb(109, 40, 217) // Purple
        Platform.N64, Platform.SNES, Platform.NES, Platform.GBA, Platform.GBC, Platform.GB, Platform.DS, Platform.N3DS ->
            Color.rgb(254, 243, 199) to Color.rgb(180, 83, 9) // Amber
        Platform.DREAMCAST, Platform.GENESIS, Platform.SATURN ->
            Color.rgb(207, 250, 254) to Color.rgb(14, 116, 144) // Cyan
        Platform.MAC ->
            Color.rgb(226, 232, 240) to Color.rgb(30, 41, 59) // Slate
        else ->
            Color.rgb(241, 245, 249) to Color.rgb(71, 85, 105)
    }

    private fun kindColor(k: Kind): Pair<Int, Int> = when (k) {
        Kind.RECOMPILER -> Color.rgb(204, 251, 241) to Color.rgb(15, 118, 110) // Teal
        Kind.PORT -> Color.rgb(243, 232, 255) to Color.rgb(126, 34, 206) // Violet
        Kind.EMULATOR -> Color.rgb(224, 242, 254) to Color.rgb(3, 105, 161) // Sky Blue
        Kind.RUNTIME -> Color.rgb(255, 237, 213) to Color.rgb(194, 65, 12) // Orange
        Kind.REWRITER -> Color.rgb(252, 231, 243) to Color.rgb(190, 24, 93) // Pink
        Kind.TOOL -> Color.rgb(226, 232, 240) to Color.rgb(51, 65, 85) // Slate
        else -> Color.rgb(241, 245, 249) to Color.rgb(100, 116, 139)
    }

    private fun routeColor(routeName: String): Pair<Int, Int> = when (routeName) {
        Route.SWITCH_ANDROID.name -> Color.rgb(220, 38, 38) to Color.WHITE
        Route.GTA_MAC.name -> Color.rgb(124, 58, 237) to Color.WHITE
        Route.MAC_ANDROID.name -> Color.rgb(13, 148, 136) to Color.WHITE
        Route.APPLE_CANDIDATE.name -> Color.rgb(71, 85, 105) to Color.WHITE
        else -> Color.rgb(241, 245, 249) to Color.rgb(71, 85, 105)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportId = savedInstanceState?.getString("exportId")
        if (intent.getBooleanExtra("discoveries", false)) group = 1

        val root = column().apply {
            setBackgroundColor(Color.rgb(238, 242, 249))
        }

        // Vibrant Navy -> Indigo Header Banner
        val hero = column().apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(15, 23, 42), Color.rgb(30, 58, 138))
            )
        }
        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val titleCol = column()
        titleCol.addView(label("GameArchive", 22f, Color.WHITE, true))
        titleCol.addView(label("Ports, emuladores e recompilações", 11f, Color.rgb(191, 219, 254)))
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        summary = label("Carregando…", 11f, Color.WHITE, true).apply {
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = roundBg(Color.argb(60, 255, 255, 255), 14, Color.argb(90, 255, 255, 255), 1)
        }
        header.addView(summary)
        hero.addView(header)

        // Color-coded toolbar inside hero
        watchButton = colorButton("Monitor", Color.rgb(241, 245, 249), Color.rgb(203, 213, 225), Color.rgb(30, 41, 59)) {
            monitorDialog()
        }
        val toolbar = rowButtons(
            6,
            colorButton("Menu", Color.rgb(238, 242, 255), Color.rgb(199, 210, 254), Color.rgb(55, 48, 163)) { selectMenu() },
            colorButton("Filtros", Color.rgb(240, 253, 250), Color.rgb(153, 246, 228), Color.rgb(17, 94, 89)) { filterDialog() },
            colorButton("Pasta", Color.rgb(255, 251, 235), Color.rgb(253, 230, 138), Color.rgb(146, 64, 14)) { folderDialog() },
            watchButton
        ).apply { setPadding(0, dp(10), 0, 0) }
        hero.addView(toolbar)
        root.addView(hero)

        // Scrollable body container below header
        val body = column().apply { setPadding(dp(12), dp(10), dp(12), dp(6)) }

        // Live Download Status Card
        statusCard = column().apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundBg(Color.WHITE, 12, Color.rgb(203, 213, 225), 1)
        }
        val statusTop = row().apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = View(this).apply { background = roundBg(Color.rgb(100, 116, 139), 6) }
        statusTop.addView(statusDot, LinearLayout.LayoutParams(dp(11), dp(11)).apply { rightMargin = dp(8) })
        statusTitle = label("PARADO", 13.5f, Color.rgb(30, 41, 59), true)
        statusTop.addView(statusTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusMeta = label("", 11f, Color.rgb(71, 85, 105), true)
        statusTop.addView(statusMeta)
        statusCard.addView(statusTop)

        statusDetail = label("Nenhum download em andamento.", 12f, Color.rgb(51, 65, 85)).apply {
            setPadding(0, dp(3), 0, dp(5))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        statusCard.addView(statusDetail)

        statusBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 163, 74))
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 163, 74))
        }
        statusCard.addView(
            statusBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(9)).apply { bottomMargin = dp(7) }
        )

        // Separate Start & Pause buttons
        startButton = Button(this).apply {
            text = "▶ Iniciar download"
            isAllCaps = false
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            minHeight = dp(42)
            minimumHeight = dp(42)
            background = gradientBg(Color.rgb(22, 163, 74), Color.rgb(5, 150, 105), 10)
            setOnClickListener { startQueue() }
        }
        pauseButton = Button(this).apply {
            text = "⏸ Pausar"
            isAllCaps = false
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(100, 116, 139))
            minHeight = dp(42)
            minimumHeight = dp(42)
            background = roundBg(Color.rgb(226, 232, 240), 10)
            isEnabled = false
            setOnClickListener { pauseQueue() }
        }
        statusCard.addView(rowButtons(8, startButton, pauseButton))
        body.addView(statusCard)

        // Row 1: Status / Queue organization tabs
        tabRow = row().apply { setPadding(0, dp(8), 0, dp(3)) }
        body.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabRow)
        })

        // Row 2: Recompilation type & route quick filter chips
        typeTabRow = row().apply { setPadding(0, dp(2), 0, dp(5)) }
        body.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(typeTabRow)
        })

        // Retry errors banner
        retryBanner = Button(this).apply {
            isAllCaps = false
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(153, 27, 27))
            minHeight = dp(38)
            minimumHeight = dp(38)
            background = roundBg(Color.rgb(254, 226, 226), 9, Color.rgb(248, 113, 113), 1)
            visibility = View.GONE
            setOnClickListener { retryErrors() }
        }
        body.addView(
            retryBanner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        )

        // Search box
        search = EditText(this).apply {
            hint = "Pesquisar nome, descrição, console ou URL…"
            setSingleLine()
            textSize = 13f
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundBg(Color.WHITE, 9, Color.rgb(203, 213, 225), 1)
        }
        body.addView(
            search,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(39)).apply { bottomMargin = dp(3) }
        )

        // Console & kind spinners
        val filters = row()
        platform = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Todos os consoles") + Platform.entries.map { it.label }
            )
        }
        kind = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Todos os tipos") + Kind.entries.map { it.label }
            )
        }
        filters.addView(platform, LinearLayout.LayoutParams(0, dp(38), 1.2f))
        filters.addView(kind, LinearLayout.LayoutParams(0, dp(38), 1f))
        body.addView(filters)

        resultCount = label("", 11.5f, Color.rgb(51, 65, 85), true).apply {
            setPadding(dp(2), dp(1), dp(2), dp(4))
        }
        body.addView(resultCount)

        list = ListView(this).apply {
            divider = null
            dividerHeight = dp(7)
            setOnItemClickListener { _, _, position, _ -> visible.getOrNull(position)?.let { detail(it.id) } }
        }
        body.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: Editable?) {}
        })
        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) {}
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { render() }
        }
        platform.onItemSelectedListener = listener
        kind.onItemSelectedListener = listener

        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, IntentFilter(DownloadService.CHANGED), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, IntentFilter(DownloadService.CHANGED))
        }

        background("Importando catálogo local…", {
            db.seed(this)
            if (!DownloadService.running) db.recover()
            val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("partial_v2", false)) {
                val prior = db.checks()
                for (r in db.all()) {
                    val check = prior[r.id] ?: continue
                    if (check.grade == Grade.SOURCE && SourceCheck.advertisedPartial(r.description)) {
                        db.recordCheck(r.id, check.copy(grade = Grade.PARTIAL))
                    }
                }
                prefs.edit().putBoolean("partial_v2", true).apply()
            }
            if (!DownloadService.running && !prefs.getBoolean("rules_v2", false)) {
                for (r in db.all().filter { !it.reviewed && !it.state.startsWith("queued") }) {
                    val v = Classifier.classify(r.title, r.description, r.hint)
                    applyVerdict(r, v, false)
                }
                prefs.edit().putBoolean("rules_v2", true).apply()
            }
            db.refreshReferences(this)
            Unit
        }) { refresh() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exportId", exportId)
        super.onSaveInstanceState(outState)
    }

    private fun <T> background(message: String, work: () -> T, done: (T) -> Unit = {}) {
        if (busy) { toast("Aguarde a operação atual"); return }
        busy = true
        statusDetail.text = message
        worker.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                result.onSuccess { done(it); refresh() }
                result.onFailure {
                    statusDetail.text = "Falha: " + (it.message ?: "Erro desconhecido")
                    alert("Falha", it.message ?: "Erro desconhecido")
                }
            }
        }
    }

    private fun updateTabs(
        totalCount: Int,
        monitorCount: Int,
        activeOrQueuedCount: Int,
        pendingCount: Int,
        downloadedCount: Int,
        errorCount: Int,
        reviewCount: Int
    ) {
        val counts = listOf(totalCount, monitorCount, activeOrQueuedCount, pendingCount, downloadedCount, errorCount, reviewCount)
        tabRow.removeAllViews()
        groups.forEachIndexed { idx, name ->
            val selected = group == idx
            val count = counts[idx]
            val bg = when {
                selected && idx == 2 -> Color.rgb(29, 78, 216)
                selected && idx == 4 -> Color.rgb(21, 128, 61)
                selected && idx == 5 -> Color.rgb(185, 28, 28)
                selected -> Color.rgb(15, 23, 42)
                idx == 5 && count > 0 -> Color.rgb(254, 226, 226)
                idx == 2 && count > 0 -> Color.rgb(219, 234, 254)
                idx == 4 && count > 0 -> Color.rgb(220, 252, 231)
                else -> Color.WHITE
            }
            val tc = when {
                selected -> Color.WHITE
                idx == 5 && count > 0 -> Color.rgb(153, 27, 27)
                idx == 2 && count > 0 -> Color.rgb(29, 78, 216)
                idx == 4 && count > 0 -> Color.rgb(21, 128, 61)
                else -> Color.rgb(51, 65, 85)
            }
            val pill = label("$name ($count)", 11.5f, tc, true).apply {
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = roundBg(bg, 16, if (selected) bg else Color.rgb(203, 213, 225), 1)
                setOnClickListener {
                    group = idx
                    refresh()
                }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (idx > 0) lp.leftMargin = dp(6)
            tabRow.addView(pill, lp)
        }
    }

    private fun updateTypeChips() {
        typeTabRow.removeAllViews()
        fun addChip(text: String, selected: Boolean, bgSel: Int, bgUnsel: Int, fgUnsel: Int, onClick: () -> Unit) {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (typeTabRow.childCount > 0) lp.leftMargin = dp(5)
            val chip = label(text, 11f, if (selected) Color.WHITE else fgUnsel, true).apply {
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = roundBg(
                    if (selected) bgSel else bgUnsel,
                    14,
                    if (selected) bgSel else fgUnsel and 0x44FFFFFF,
                    1
                )
                setOnClickListener { onClick() }
            }
            typeTabRow.addView(chip, lp)
        }

        val noneSelected = routeFilter == null && kindChipFilter == null
        addChip("Todos os tipos", noneSelected, Color.rgb(51, 65, 85), Color.WHITE, Color.rgb(51, 65, 85)) {
            routeFilter = null; kindChipFilter = null; refresh()
        }

        for (rt in listOf(Route.SWITCH_ANDROID, Route.GTA_MAC, Route.MAC_ANDROID)) {
            val count = all.count { it.route == rt.name }
            if (count == 0 && routeFilter != rt) continue
            val (solid, _) = routeColor(rt.name)
            val soft = Color.argb(30, Color.red(solid), Color.green(solid), Color.blue(solid))
            addChip("${rt.label} ($count)", routeFilter == rt, solid, soft, solid) {
                routeFilter = if (routeFilter == rt) null else rt
                kindChipFilter = null
                refresh()
            }
        }

        for (kd in listOf(Kind.RECOMPILER, Kind.PORT, Kind.EMULATOR, Kind.RUNTIME, Kind.REWRITER)) {
            val count = all.count { it.kind == kd }
            if (count == 0 && kindChipFilter != kd) continue
            val (soft, dark) = kindColor(kd)
            addChip("${kd.label} ($count)", kindChipFilter == kd, dark, soft, dark) {
                kindChipFilter = if (kindChipFilter == kd) null else kd
                routeFilter = null
                refresh()
            }
        }
    }

    private fun refresh() {
        checks = db.checks()
        discoveries = db.recentDiscoveries()
        all = db.all()

        val enabled = watch.getBoolean("enabled", false)
        watchButton.text = if (enabled) "Monitor •" else "Monitor"
        watchButton.background = roundBg(
            if (enabled) Color.rgb(220, 252, 231) else Color.rgb(241, 245, 249),
            9,
            if (enabled) Color.rgb(74, 222, 128) else Color.rgb(203, 213, 225),
            1
        )
        watchButton.setTextColor(if (enabled) Color.rgb(21, 128, 61) else Color.rgb(30, 41, 59))

        val readyCount = all.count { it.path.isNotBlank() }
        val activeCount = all.count { it.state == "cloning" || it.state == "fetching" }
        val queuedCount = all.count { it.state.startsWith("queued") }
        val errorCount = all.count { it.state == "error" || it.error.isNotBlank() }
        val pendingCount = all.count { it.path.isBlank() && !it.state.startsWith("queued") && it.state !in setOf("cloning", "fetching") }
        val reviewCount = all.count {
            val grade = checks[it.id]?.grade ?: Grade.UNCHECKED
            it.platform == Platform.UNKNOWN || it.kind == Kind.REVIEW || grade in setOf(Grade.UNCERTAIN, Grade.PARTIAL)
        }

        val spaceMiB = storage.root.usableSpace / (1024 * 1024)
        val spaceText = if (spaceMiB >= 1024) String.format("%.1f GiB", spaceMiB / 1024.0) else "$spaceMiB MiB"
        summary.text = "✓ $readyCount · Livre $spaceText"

        val folder = SharedFolder.current(this)
        val folderHint = if (folder != null) "Pasta: GameArchive ✓" else "Escolha uma pasta"

        if (!DownloadService.running && DownloadService.pausing) {
            DownloadService.pausing = false
        }
        when {
            DownloadService.running && DownloadService.pausing -> {
                statusCard.background = roundBg(Color.rgb(255, 247, 237), 12, Color.rgb(251, 146, 60), 1)
                statusDot.background = roundBg(Color.rgb(234, 88, 12), 6)
                statusTitle.text = "PAUSANDO DOWNLOAD…"
                statusTitle.setTextColor(Color.rgb(154, 52, 18))
                statusMeta.text = "Encerrando…"
                statusDetail.text = DownloadService.progress.ifBlank { "Interrompendo operação atual…" }
                statusBar.visibility = View.VISIBLE
                statusBar.isIndeterminate = true
                statusBar.indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(234, 88, 12))
            }
            DownloadService.running -> {
                statusCard.background = roundBg(Color.rgb(236, 253, 245), 12, Color.rgb(52, 211, 153), 1)
                statusDot.background = roundBg(Color.rgb(22, 163, 74), 6)
                statusTitle.text = "BAIXANDO AGORA"
                statusTitle.setTextColor(Color.rgb(21, 128, 61))
                val session = if (DownloadService.sessionTotal > 0) {
                    "${DownloadService.sessionDone}/${DownloadService.sessionTotal}"
                } else "Ativo"
                statusMeta.text = "Sessão $session · Fila $queuedCount"
                statusDetail.text = DownloadService.progress.ifBlank { "Conectando ao servidor Git…" }
                statusBar.visibility = View.VISIBLE
                statusBar.progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 163, 74))
                statusBar.indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(22, 163, 74))
                if (DownloadService.currentPercent >= 0) {
                    statusBar.isIndeterminate = false
                    statusBar.progress = DownloadService.currentPercent
                } else {
                    statusBar.isIndeterminate = true
                }
            }
            queuedCount > 0 -> {
                statusCard.background = roundBg(Color.rgb(239, 246, 255), 12, Color.rgb(96, 165, 250), 1)
                statusDot.background = roundBg(Color.rgb(37, 99, 235), 6)
                statusTitle.text = "PAUSADO · $queuedCount NA FILA"
                statusTitle.setTextColor(Color.rgb(30, 64, 175))
                statusMeta.text = folderHint
                statusDetail.text = if (DownloadService.lastSaved.isNotBlank()) {
                    "Último salvo: ${DownloadService.lastSaved}"
                } else "Toque em ▶ Iniciar download para começar."
                statusBar.visibility = View.GONE
            }
            errorCount > 0 -> {
                statusCard.background = roundBg(Color.rgb(254, 242, 242), 12, Color.rgb(248, 113, 113), 1)
                statusDot.background = roundBg(Color.rgb(220, 38, 38), 6)
                statusTitle.text = "PARADO · $errorCount COM ERRO"
                statusTitle.setTextColor(Color.rgb(153, 27, 27))
                statusMeta.text = folderHint
                val firstErr = DownloadService.lastError.ifBlank {
                    all.firstOrNull { it.state == "error" || it.error.isNotBlank() }?.let { "${it.title}: ${it.error}" }.orEmpty()
                }
                statusDetail.text = firstErr.ifBlank { "Abra a aba 'Com erros' para detalhes." }
                statusBar.visibility = View.GONE
            }
            else -> {
                statusCard.background = roundBg(Color.WHITE, 12, Color.rgb(203, 213, 225), 1)
                statusDot.background = roundBg(Color.rgb(100, 116, 139), 6)
                statusTitle.text = "PARADO · SEM DOWNLOADS ATIVOS"
                statusTitle.setTextColor(Color.rgb(51, 65, 85))
                statusMeta.text = folderHint
                statusDetail.text = when {
                    busy -> statusDetail.text
                    DownloadService.lastSaved.isNotBlank() -> "Último salvo: ${DownloadService.lastSaved}"
                    enabled -> "Monitor: " + Discovery.selected(this).label + " · " + watch.getString("status", "")
                    else -> "Os downloads são salvos separados por Tipo / Rota / Console."
                }
                statusBar.visibility = View.GONE
            }
        }

        // Separate Start / Pause buttons
        val isActuallyPausing = DownloadService.running && DownloadService.pausing
        val canStart = !DownloadService.running && !isActuallyPausing && !busy
        val canPause = DownloadService.running && !isActuallyPausing
        startButton.isEnabled = canStart
        startButton.text = if (queuedCount > 0) "▶ Iniciar ($queuedCount)" else "▶ Iniciar download"
        startButton.background = if (canStart) {
            gradientBg(Color.rgb(22, 163, 74), Color.rgb(5, 150, 105), 10)
        } else {
            roundBg(Color.rgb(148, 163, 184), 10)
        }
        startButton.setTextColor(Color.WHITE)

        pauseButton.isEnabled = canPause
        pauseButton.text = if (isActuallyPausing) "⏸ Pausando…" else "⏸ Pausar"
        pauseButton.background = if (canPause) {
            gradientBg(Color.rgb(220, 38, 38), Color.rgb(185, 28, 28), 10)
        } else {
            roundBg(Color.rgb(226, 232, 240), 10)
        }
        pauseButton.setTextColor(if (canPause) Color.WHITE else Color.rgb(100, 116, 139))

        val showRetry = errorCount > 0 && !DownloadService.running && (group == 2 || group == 5)
        retryBanner.visibility = if (showRetry) View.VISIBLE else View.GONE
        retryBanner.text = "↻ Tentar novamente $errorCount erro(s)"

        updateTabs(all.size, discoveries.size, activeCount + queuedCount, pendingCount, readyCount, errorCount, reviewCount)
        updateTypeChips()
        render()
    }

    private fun render() {
        if (!::list.isInitialized || !::search.isInitialized || !::platform.isInitialized || !::kind.isInitialized) return
        val q = search.text.toString().trim()
        val p = Platform.entries.getOrNull(platform.selectedItemPosition - 1)
        val k = Kind.entries.getOrNull(kind.selectedItemPosition - 1)
        val indexed = all.associateBy { it.id }
        val base = if (group == 1) discoveries.mapNotNull { indexed[it] } else all

        visible = base.filter {
            val grade = checks[it.id]?.grade ?: Grade.UNCHECKED
            val inGroup = when (group) {
                2 -> it.state.startsWith("queued") || it.state in setOf("cloning", "fetching")
                3 -> it.path.isBlank() && !it.state.startsWith("queued") && it.state !in setOf("cloning", "fetching")
                4 -> it.path.isNotBlank()
                5 -> it.error.isNotBlank() || it.state == "error"
                6 -> it.platform == Platform.UNKNOWN || it.kind == Kind.REVIEW || grade in setOf(Grade.UNCERTAIN, Grade.PARTIAL)
                else -> true
            }
            inGroup &&
                (routeFilter == null || routeFilter?.name == it.route) &&
                (kindChipFilter == null || kindChipFilter == it.kind) &&
                (selectedGrade == null || selectedGrade == grade) &&
                (selectedHost == null || Uri.parse(it.url).host == selectedHost) &&
                (p == null || p.includes(it.platform)) &&
                (k == null || it.kind == k) &&
                (q.isBlank() || (it.title + " " + it.description + " " + it.url + " " + it.hint + " " + Route.labelOf(it.route).orEmpty()).contains(q, true))
        }.let { filtered ->
            if (group == 2) {
                filtered.sortedBy {
                    when (it.state) {
                        "cloning", "fetching" -> 0
                        "queued_clone", "queued_fetch" -> 1
                        else -> 2
                    }
                }
            } else {
                filtered
            }
        }

        resultCount.text = listOfNotNull(
            "${visible.size} resultado(s)",
            groups[group],
            routeFilter?.label,
            kindChipFilter?.label,
            selectedGrade?.label,
            selectedHost
        ).joinToString(" · ")

        if (list.adapter != null) {
            (list.adapter as BaseAdapter).notifyDataSetChanged()
            return
        }
        list.adapter = object : BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(position: Int) = visible[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val r = visible[position]
                val card = row().apply {
                    background = roundBg(Color.WHITE, 12, Color.rgb(218, 226, 238), 1)
                }

                // Left accent bar colored by active state or recompilation kind
                val (_, kindDark) = kindColor(r.kind)
                val accentColor = when {
                    r.state == "cloning" || r.state == "fetching" -> Color.rgb(22, 163, 74)
                    r.state.startsWith("queued") -> Color.rgb(37, 99, 235)
                    r.state == "error" -> Color.rgb(220, 38, 38)
                    r.path.isNotBlank() -> Color.rgb(21, 128, 61)
                    r.route.isNotBlank() -> routeColor(r.route).first
                    else -> kindDark
                }
                val bar = View(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        setColor(accentColor)
                        cornerRadii = floatArrayOf(
                            dp(12).toFloat(), dp(12).toFloat(), 0f, 0f, 0f, 0f, dp(12).toFloat(), dp(12).toFloat()
                        )
                    }
                }
                card.addView(bar, LinearLayout.LayoutParams(dp(5), ViewGroup.LayoutParams.MATCH_PARENT))

                val content = column().apply { setPadding(dp(10), dp(9), dp(10), dp(9)) }
                val top = row().apply { gravity = Gravity.CENTER_VERTICAL }
                top.addView(
                    label(r.title, 14.5f, Color.rgb(15, 23, 42), true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
                )

                val (badgeText, badgeBg, badgeFg) = stateBadge(r)
                top.addView(pillTag(badgeText, badgeBg, badgeFg, 9.5f))
                content.addView(top)

                // Colored Console + Kind + Route pills
                val pills = row().apply { setPadding(0, dp(5), 0, dp(3)) }
                val (platBg, platFg) = platformColor(r.platform)
                pills.addView(pillTag(r.platform.label, platBg, platFg, 10f))
                val (kBg, kFg) = kindColor(r.kind)
                pills.addView(
                    pillTag(r.kind.label, kBg, kFg, 10f),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        leftMargin = dp(5)
                    }
                )
                Route.labelOf(r.route)?.let { rLabel ->
                    val (rBg, rFg) = routeColor(r.route)
                    pills.addView(
                        pillTag(rLabel, rBg, rFg, 9.5f),
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            leftMargin = dp(5)
                        }
                    )
                }
                content.addView(HorizontalScrollView(this@MainActivity).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(pills)
                })

                // Folder destination preview + check grade
                val destPreview = "Pasta: " + storage.destinationLabel(r)
                val checkGrade = checks[r.id]?.grade?.label
                val infoLine = if (checkGrade != null) "$destPreview · $checkGrade" else destPreview
                content.addView(
                    label(infoLine, 10.5f, if (r.path.isNotBlank()) Color.rgb(21, 128, 61) else Color.rgb(100, 116, 139)).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    }
                )

                if (r.error.isNotBlank()) {
                    val err = label("⚠ " + r.error, 11.5f, Color.rgb(153, 27, 27)).apply {
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        background = roundBg(Color.rgb(254, 242, 242), 6, Color.rgb(252, 165, 165), 1)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    content.addView(
                        err,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(5)
                        }
                    )
                }
                card.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                return card
            }
        }
    }

    private fun stateBadge(r: Repo): Triple<String, Int, Int> = when (r.state) {
        "cloning" -> Triple("BAIXANDO", Color.rgb(22, 163, 74), Color.WHITE)
        "fetching" -> Triple("ATUALIZANDO", Color.rgb(22, 163, 74), Color.WHITE)
        "queued_clone" -> Triple("NA FILA", Color.rgb(37, 99, 235), Color.WHITE)
        "queued_fetch" -> Triple("FILA ATUALIZ.", Color.rgb(37, 99, 235), Color.WHITE)
        "error" -> Triple("ERRO", Color.rgb(220, 38, 38), Color.WHITE)
        "ready" -> Triple("BAIXADO", Color.rgb(21, 128, 61), Color.WHITE)
        else -> if (r.path.isNotBlank()) {
            Triple("BAIXADO", Color.rgb(21, 128, 61), Color.WHITE)
        } else {
            Triple("NÃO BAIXADO", Color.rgb(226, 232, 240), Color.rgb(71, 85, 105))
        }
    }

    private fun alert(title: String, message: String) {
        if (!isFinishing && !isDestroyed) {
            AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton("OK", null).show()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun idle(): Boolean {
        if (busy || DownloadService.running) {
            toast("Pause a fila e aguarde a operação atual")
            return false
        }
        return true
    }

    private fun detail(id: String) {
        val r = db.get(id) ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        val hasLocal = storage.hasWorkingCopy(r)
        val primaryLabel = when {
            r.state == "error" && r.path.isBlank() -> "↻ Tentar baixar novamente"
            r.state == "error" -> "↻ Tentar atualizar novamente"
            r.path.isBlank() -> "Adicionar à fila de download"
            hasLocal -> "Enfileirar atualização Git"
            else -> "↻ Atualizar arquivo .tar.xz"
        }
        actions += primaryLabel to {
            if (idle()) {
                if (r.path.isBlank() && checks[r.id]?.grade == Grade.BINARY) {
                    alert("Sem código-fonte", "Foram encontrados apenas binários. Verifique o conteúdo novamente após uma atualização.")
                } else {
                    db.save(r.copy(state = if (r.path.isBlank()) "queued_clone" else "queued_fetch", error = ""))
                    refresh()
                    toast("Adicionado à fila. Toque em ▶ Iniciar download.")
                }
            }
        }
        if (r.state.startsWith("queued")) {
            actions += "Retirar da fila" to {
                if (idle()) {
                    db.save(r.copy(state = if (r.path.isBlank()) "catalog" else "ready", error = ""))
                    refresh()
                }
            }
        }
        actions += "Verificar código-fonte" to { inspect(r) }
        actions += "Editar classificação" to { editClassification(r) }
        if (storage.hasWorkingCopy(r)) actions += "Exportar clone em ZIP" to { export(r) }
        actions += "Abrir repositório" to { open(r.url) }

        val body = column().apply { setPadding(dp(20), dp(10), dp(20), dp(10)) }
        val (badgeText, badgeBg, badgeFg) = stateBadge(r)
        val badgeRow = row().apply { setPadding(0, 0, 0, dp(8)) }
        badgeRow.addView(pillTag(badgeText, badgeBg, badgeFg, 11f))
        val (kBg, kFg) = kindColor(r.kind)
        badgeRow.addView(
            pillTag(r.kind.label, kBg, kFg, 11f),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
            }
        )
        Route.labelOf(r.route)?.let { rLabel ->
            val (rBg, rFg) = routeColor(r.route)
            badgeRow.addView(
                pillTag(rLabel, rBg, rFg, 10.5f),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(6)
                }
            )
        }
        body.addView(HorizontalScrollView(this).apply { addView(badgeRow) })
        body.addView(
            label("Pasta de destino: GameArchive / ${storage.destinationLabel(r)}", 12f, Color.rgb(30, 64, 175), true).apply {
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundBg(Color.rgb(239, 246, 255), 6)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )
        if (r.error.isNotBlank()) {
            body.addView(
                label("Último erro: ${r.error}", 12f, Color.rgb(153, 27, 27), true).apply {
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = roundBg(Color.rgb(254, 242, 242), 6)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            )
        }
        body.addView(
            label(
                r.platform.label + " · " + r.kind.label + "\n" + r.description +
                    "\n\n" + r.evidence.substringBefore("\n") + "\n" +
                    (checks[id]?.detail ?: "Conteúdo ainda não verificado") + "\n" + r.url +
                    (if (r.head.isNotBlank()) "\nHEAD salvo: ${r.head.take(12)}" else "") +
                    if (storage.hasWorkingCopy(r)) "\nCópia interna: ${r.path}"
                    else if (r.path.isNotBlank()) "\nCompactado em .tar.xz (cópia interna liberada)"
                    else ""
            )
        )
        val dialog = AlertDialog.Builder(this).setTitle(r.title)
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Fechar", null).create()
        for ((title, action) in actions) body.addView(button(title) { dialog.dismiss(); action() })
        dialog.show()
    }

    private fun applyVerdict(r: Repo, v: Verdict, reviewed: Boolean) {
        var updated = r.copy(platform = v.platform, kind = v.kind, evidence = v.evidence, reviewed = reviewed)
        if (storage.hasWorkingCopy(r)) {
            val old = storage.resolve(r.path)
            val destPath = storage.destination(updated)
            val dest = storage.resolve(destPath)
            if (old.exists() && old != dest) {
                dest.parentFile?.mkdirs()
                if (!dest.exists() && old.renameTo(dest)) updated = updated.copy(path = destPath)
                else updated = updated.copy(error = "Clone mantido no caminho anterior")
            }
        }
        db.save(updated)
    }

    private fun editClassification(r: Repo) {
        if (!idle()) return
        val box = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        val p = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Platform.entries.map { it.label })
            setSelection(r.platform.ordinal)
        }
        val k = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Kind.entries.map { it.label })
            setSelection(r.kind.ordinal)
        }
        box.addView(label("Plataforma principal")); box.addView(p)
        box.addView(label("Tipo de recompilação / projeto")); box.addView(k)
        AlertDialog.Builder(this).setTitle("Classificação manual").setView(box)
            .setPositiveButton("Salvar") { _, _ ->
                applyVerdict(
                    r,
                    Verdict(Platform.entries[p.selectedItemPosition], Kind.entries[k.selectedItemPosition], "Classificação manual"),
                    true
                )
                refresh()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun retryErrors() {
        if (!idle()) return
        val failed = all.filter { it.state == "error" || (it.path.isBlank() && it.error.isNotBlank()) }
        if (failed.isEmpty()) { toast("Nenhum erro para tentar novamente"); return }
        for (r in failed) {
            db.save(r.copy(state = if (r.path.isBlank()) "queued_clone" else "queued_fetch", error = ""))
        }
        group = 2
        refresh()
        startQueue()
    }

    private fun queueFilter() {
        if (!idle()) return
        val candidates = visible.filter { it.path.isBlank() && it.state in setOf("catalog", "error") && checks[it.id]?.grade !in setOf(Grade.BINARY, Grade.PARTIAL) }
        if (candidates.isEmpty()) { toast("Nenhum clone pendente no filtro"); return }
        AlertDialog.Builder(this).setTitle("Enfileirar ${candidates.size} clones?")
            .setMessage("Os arquivos serão salvos separados por Tipo de Recompilação / Rota / Console. Ignora binários identificados e projetos em desenvolvimento. Reserva de 512 MiB.")
            .setPositiveButton("Enfileirar") { _, _ ->
                for (r in candidates) db.save(r.copy(state = "queued_clone", error = ""))
                group = 2
                refresh()
                toast("${candidates.size} projeto(s) adicionados à fila")
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun startQueue() {
        if (DownloadService.running) {
            toast("Os downloads já estão em andamento")
            return
        }
        if (DownloadService.running && DownloadService.pausing) {
            toast("Aguardando a pausa concluir…")
            return
        }
        DownloadService.pausing = false
        if (busy) {
            toast("Aguarde a operação atual")
            return
        }
        val queuedCount = all.count { it.state.startsWith("queued") }
        val errorCount = all.count { it.state == "error" }
        if (queuedCount == 0) {
            if (errorCount > 0) {
                AlertDialog.Builder(this)
                    .setTitle("Fila vazia")
                    .setMessage("Não há itens na fila, mas existem $errorCount repositório(s) com erro. Deseja tentar baixá-los novamente?")
                    .setPositiveButton("Tentar erros novamente") { _, _ -> retryErrors() }
                    .setNegativeButton("Cancelar", null)
                    .show()
            } else {
                toast("Adicione um projeto à fila primeiro ou use Menu → Enfileirar seleção")
            }
            return
        }
        if (SharedFolder.current(this) == null) {
            AlertDialog.Builder(this)
                .setTitle("Pasta de destino não configurada")
                .setMessage("Sem a pasta compartilhada selecionada, o app baixa os repositórios SEM compactar (.tar.xz) e mantém a cópia inteira na pasta interna.\n\nEscolha a pasta GameArchive para ativar a compressão máxima (LZMA2 nível 8) e liberar espaço automaticamente.")
                .setPositiveButton("Escolher pasta") { _, _ -> folderDialog() }
                .setNeutralButton("Baixar mesmo assim") { _, _ -> launchDownloadService() }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        launchDownloadService()
    }

    private fun launchDownloadService() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        startForegroundService(Intent(this, DownloadService::class.java).setAction(DownloadService.START))
        refresh()
    }

    private fun pauseQueue() {
        if (!DownloadService.running) {
            DownloadService.pausing = false
            toast("Nenhum download em andamento")
            refresh()
            return
        }
        startService(Intent(this, DownloadService::class.java).setAction(DownloadService.STOP))
        refresh()
    }

    private fun clearQueue() {
        if (!idle()) return
        val queued = all.filter { it.state.startsWith("queued") }
        if (queued.isEmpty()) {
            toast("A fila já está vazia")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Limpar fila (${queued.size} itens)?")
            .setMessage("Os repositórios voltarão para 'Não baixados' (ou 'Baixados' se já tiverem clone local). Nenhum arquivo salvo será apagado.")
            .setPositiveButton("Limpar fila") { _, _ ->
                for (r in queued) {
                    db.save(r.copy(state = if (r.path.isBlank()) "catalog" else "ready", error = ""))
                }
                refresh()
                toast("Fila limpa (${queued.size} removidos da fila)")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun searchDialog() {
        val presets = listOf(
            "Xbox 360 recompiler", "Nintendo Switch 2 recompilation", "Nintendo Switch recompilation",
            "PlayStation 3 recompilation", "PlayStation 2 recompiler", "GameCube recompilation",
            "Nintendo 64 recompilation", "PS Vita emulator", "Wii U emulator", "Dreamcast emulator"
        )
        val options = presets + listOf("Consulta personalizada…") + if (lastQuery.isNotBlank()) listOf("Próxima página ($nextPage)") else emptyList()
        AlertDialog.Builder(this).setTitle("Buscar repositórios públicos").setItems(options.toTypedArray()) { _, i ->
            when {
                i < presets.size -> searchGithub(presets[i], 1)
                i == presets.size -> {
                    val input = EditText(this).apply { hint = "Ex.: Xbox 360 recompilation"; setSingleLine() }
                    AlertDialog.Builder(this).setTitle("Consulta GitHub").setView(input)
                        .setPositiveButton("Buscar") { _, _ ->
                            val q = input.text.toString().trim()
                            if (q.isNotBlank()) searchGithub(q, 1)
                        }.setNegativeButton("Cancelar", null).show()
                }
                else -> if (nextPage <= 10) searchGithub(lastQuery, nextPage) else toast("Limite de páginas atingido")
            }
        }.show()
    }

    private fun searchGithub(query: String, page: Int) {
        if (!idle()) return
        background("Consultando GitHub…", {
            val found = Network.githubSearch(query, page, secrets.get("github"))
            val added = found.filter { db.insert(it) }
            Triple(added.size, found.size, autoReview(added))
        }) { (count, total, aiStatus) ->
            lastQuery = query; nextPage = page + 1
            alert(
                "Busca concluída",
                "$total resultados · $count novos no catálogo." + aiStatus +
                    if (total == 30 && page < 10) "\nUse Buscar GitHub para a próxima página." else ""
            )
        }
    }

    private fun forgeDialog() {
        val box = column().apply { setPadding(dp(18), dp(8), dp(18), dp(6)) }
        val hosts = listOf("gitlab.com", "codeberg.org", RepoUrl.EDEN)
        val host = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, hosts)
        }
        val input = EditText(this).apply { hint = "Nome ou termo de busca"; setSingleLine() }
        box.addView(host); box.addView(input)
        AlertDialog.Builder(this).setTitle("Busca pública").setView(box)
            .setPositiveButton("Buscar") { _, _ ->
                val q = input.text.toString().trim()
                if (!idle() || q.isBlank()) return@setPositiveButton
                val server = hosts[host.selectedItemPosition]
                background("Buscando em $server…", {
                    val added = Network.forgeSearch(server, q, 1).filter { db.insert(it) }
                    added.size.toString() + " novos projetos" + autoReview(added)
                }) { result -> alert("Busca concluída", result) }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun addDialog() {
        if (!idle()) return
        val input = EditText(this).apply { hint = "https://servidor/grupo/projeto.git"; setSingleLine() }
        AlertDialog.Builder(this).setTitle("Adicionar repositório público").setView(input)
            .setPositiveButton("Adicionar") { _, _ ->
                val url = RepoUrl.normalize(input.text.toString())
                if (url == null) {
                    alert("URL inválida", "Use a URL de clone Git HTTPS pública, sem usuário ou senha.")
                    return@setPositiveButton
                }
                background("Validando repositório…", {
                    val r = Network.publicRepo(url, secrets.get("github"))
                    val added = db.insert(r)
                    Pair(added, if (added) autoReview(listOf(r)) else "")
                }) { (added, aiStatus) ->
                    if (aiStatus.isNotBlank()) alert("Catálogo", aiStatus.trim())
                    else toast(if (added) "Adicionado" else "Já cadastrado")
                }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun autoReview(items: List<Repo>): String {
        val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
        val key = secrets.get("openrouter")
        if (!prefs.getBoolean("auto_ai", false) || key.isNullOrBlank() || items.isEmpty()) return ""
        var count = 0
        return try {
            val batches = items.chunked(12)
            for ((i, batch) in batches.withIndex()) {
                if (i > 0) Thread.sleep(3500)
                val results = Network.classifyAI(batch, key)
                for (r in batch) results[r.id]?.let { applyVerdict(r, it, true); count++ }
            }
            "\nIA: $count classificados."
        } catch (e: Exception) {
            "\nIA interrompida após $count classificações. As regras locais foram mantidas. " +
                (e.message ?: "Falha de conexão")
        }
    }

    private fun ai() {
        if (!idle()) return
        val key = secrets.get("openrouter")
        if (key.isNullOrBlank()) { settings(); return }
        val batch = visible.filter { !it.reviewed && !it.state.startsWith("queued") && checks[it.id]?.grade != Grade.BINARY }
            .sortedBy { if (it.platform == Platform.UNKNOWN) 0 else 1 }.take(12)
        if (batch.isEmpty()) { toast("Nenhum item pendente no filtro"); return }
        AlertDialog.Builder(this).setTitle("Revisar ${batch.size} com OpenRouter?")
            .setMessage("Serão enviados nomes, descrições e indícios públicos, incluindo nomes de arquivos do monitor. Usa apenas o roteador gratuito.")
            .setPositiveButton("Revisar") { _, _ ->
                background("Classificando com IA…", {
                    val results = Network.classifyAI(batch, key)
                    for (r in batch) results[r.id]?.let { applyVerdict(r, it, true) }
                    results.size
                }) { n -> alert("Revisão concluída", "$n de ${batch.size} classificações válidas aplicadas.") }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun selectMenu() {
        val box = column().apply { setPadding(dp(16), dp(6), dp(16), dp(6)) }
        val dialog = AlertDialog.Builder(this).setTitle("Biblioteca")
            .setView(ScrollView(this).apply { addView(box) }).setNegativeButton("Fechar", null).create()
        fun item(name: String, perform: () -> Unit) {
            box.addView(button(name) { dialog.dismiss(); perform() })
        }
        item("Buscar no GitHub") { searchDialog() }
        item("Buscar no GitLab, Codeberg ou Eden") { forgeDialog() }
        item("Adicionar URL Git") { addDialog() }
        item("Revisar até 12 com IA") { ai() }
        item("Configurar chaves e IA") { settings() }
        item("Pasta compartilhada") { folderDialog() }
        item("🧹 Sincronizar / limpar ausentes") { reconcileLocalFiles(manual = true) }
        item("Enfileirar seleção atual") { queueFilter() }
        item("Limpar fila pendente") { clearQueue() }
        item("↻ Verificar commits novos nos salvos") { checkUpdatesNow() }
        item("↻ Tentar erros novamente") { retryErrors() }
        item("▶ Iniciar downloads") { startQueue() }
        item("⏸ Pausar downloads") { pauseQueue() }
        dialog.show()
    }

    private fun filterDialog() {
        val box = column().apply { setPadding(dp(18), dp(6), dp(18), dp(6)) }
        fun options(title: String, items: List<String>, index: Int): Spinner {
            box.addView(label(title))
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
                setSelection(index.coerceAtLeast(0))
            }
            box.addView(spinner)
            return spinner
        }
        val section = options("Coleção", groups, group)
        val route = options("Perfil técnico", listOf("Todos os perfis") + Route.entries.map { it.label }, (routeFilter?.ordinal ?: -1) + 1)
        val grade = options("Conteúdo", listOf("Todos os conteúdos") + Grade.entries.map { it.label }, (selectedGrade?.ordinal ?: -1) + 1)
        val hosts = all.map { Uri.parse(it.url).host.orEmpty() }.distinct().sorted()
        val host = options("Servidor", listOf("Todos os servidores") + hosts, hosts.indexOf(selectedHost) + 1)
        AlertDialog.Builder(this).setTitle("Filtrar biblioteca").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Aplicar") { _, _ ->
                group = section.selectedItemPosition
                routeFilter = Route.entries.getOrNull(route.selectedItemPosition - 1)
                selectedGrade = Grade.entries.getOrNull(grade.selectedItemPosition - 1)
                selectedHost = hosts.getOrNull(host.selectedItemPosition - 1)
                refresh()
            }.setNeutralButton("Limpar tudo") { _, _ ->
                group = 0; selectedGrade = null; selectedHost = null; routeFilter = null; kindChipFilter = null
                search.setText(""); platform.setSelection(0); kind.setSelection(0); refresh()
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun monitorDialog() {
        val box = column().apply { setPadding(dp(18), dp(6), dp(18), dp(6)) }
        val enabled = watch.getBoolean("enabled", false)
        val choices = Discovery.platforms
        val selector = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, choices.map { it.label })
            setSelection(choices.indexOf(Discovery.selected(this@MainActivity)))
        }
        box.addView(label("Plataforma principal"))
        box.addView(selector)
        box.addView(label("Perfis adicionais · GitHub e Eden"))
        val tracks = Route.monitors.associateWith { route ->
            CheckBox(this).apply {
                text = route.label
                isChecked = route in Discovery.routes(this@MainActivity)
                box.addView(this)
            }
        }
        val autoUpdateBox = CheckBox(this).apply {
            text = "Verificar e baixar commits novos dos repositórios salvos"
            isChecked = Discovery.autoUpdate(this@MainActivity)
            box.addView(this)
        }
        box.addView(label("Busca horária com rede e bateria. Analisa READMEs, projetos relacionados e arquivos. Quando ativado acima, também compara o HEAD remoto dos clones salvos e baixa commits novos."))
        box.addView(label("\n" + watch.getString("status", "Ainda não iniciado"), 13f))
        val dialog = AlertDialog.Builder(this).setTitle("Monitor de recompilações")
            .setView(ScrollView(this).apply { addView(box) }).setNegativeButton("Fechar", null).create()
        if (enabled) box.addView(button("Pausar monitor") {
            Discovery.pause(this); dialog.dismiss(); refresh()
        })
        box.addView(button(if (enabled) "Aplicar e verificar agora" else "Iniciar monitor") {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            }
            Discovery.start(
                this,
                choices[selector.selectedItemPosition],
                tracks.filterValues { it.isChecked }.keys.toList(),
                autoUpdateBox.isChecked
            )
            dialog.dismiss(); refresh()
        })
        box.addView(button("↻ Verificar commits novos agora") {
            dialog.dismiss(); checkUpdatesNow()
        })
        box.addView(button("Ver descobertas") {
            dialog.dismiss(); group = 1; selectedGrade = null; selectedHost = null; routeFilter = null; kindChipFilter = null
            search.setText(""); platform.setSelection(0); kind.setSelection(0); refresh()
        })
        dialog.show()
    }

    private fun folderDialog() {
        val current = SharedFolder.current(this)
        val message = (current?.description() ?: "Selecione GameArchive no armazenamento interno.") +
            "\n\nCompactação máxima ativada:\n• Formato: .tar.xz (LZMA2 nível 8, dicionário 32 MiB, solid, sem .git)\n• Pasta: GameArchive / <Tipo> / <Rota> / <Console>\n• Após salvar o .tar.xz, a cópia interna é apagada para economizar espaço.\n• O Monitor continua detectando commits novos pelo hash HEAD salvo."
        val builder = AlertDialog.Builder(this).setTitle("Pasta compartilhada").setMessage(message)
            .setPositiveButton("Escolher pasta") { _, _ ->
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, SharedFolder.initial)
                        .addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                        ),
                    23
                )
            }.setNegativeButton("Sincronizar") { _, _ -> reconcileLocalFiles(manual = true) }
        if (current != null) builder.setNeutralButton("Compactar locais") { _, _ -> copyLocal(current) }
        builder.show()
    }

    private fun reconcileLocalFiles(manual: Boolean) {
        if (DownloadService.running || busy || syncing) {
            if (manual) toast("Pause a fila e aguarde a operação atual")
            return
        }
        val candidates = db.all().filter { it.state == "ready" || (it.path.isNotBlank() && !it.state.startsWith("queued") && it.state != "cloning" && it.state != "fetching") }
        if (candidates.isEmpty()) {
            if (manual) alert("Pasta sincronizada", "Nenhum repositório marcado como baixado para verificar.")
            return
        }
        val shared = SharedFolder.current(this)
        if (manual) {
            background("Verificando projetos na pasta…", {
                syncMissingFromDisk(candidates, shared)
            }) { (removed, checked) ->
                alert(
                    "Sincronização concluída",
                    if (removed > 0) {
                        "$removed de $checked projeto(s) não foram encontrados na pasta (apagados manualmente) e voltaram para \"Não baixados\"."
                    } else {
                        "Todos os $checked projeto(s) baixados continuam presentes na pasta."
                    }
                )
            }
        } else {
            syncing = true
            worker.execute {
                try {
                    val (removed, _) = syncMissingFromDisk(candidates, shared)
                    if (removed > 0) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                refresh()
                                toast("$removed projeto(s) apagado(s) da pasta foram movidos para Não baixados")
                            }
                        }
                    }
                } finally {
                    syncing = false
                }
            }
        }
    }

    private fun syncMissingFromDisk(candidates: List<Repo>, shared: SharedFolder?): Pair<Int, Int> {
        val archiveNames = shared?.listArchiveNames().orEmpty()
        var removed = 0
        for (r in candidates) {
            val hasWork = storage.hasWorkingCopy(r)
            val hasArchive = if (shared != null) {
                val prefix = SharedFolder.archivePrefix(r)
                archiveNames.any { it.startsWith(prefix) }
            } else {
                false
            }
            if (!hasWork && !hasArchive) {
                db.save(r.copy(state = "catalog", path = "", head = "", error = ""))
                removed++
            }
        }
        return removed to candidates.size
    }

    override fun onResume() {
        super.onResume()
        reconcileLocalFiles(manual = false)
    }

    private fun checkUpdatesNow() {
        if (!idle()) return
        val localCount = all.count { it.path.isNotBlank() && it.state == "ready" }
        if (localCount == 0) {
            toast("Nenhum repositório baixado para verificar")
            return
        }
        background("Verificando commits novos em $localCount salvo(s)…", {
            Discovery.checkLocalUpdates(this, startIfPossible = true)
        }) { (checked, queued) ->
            if (queued > 0) {
                group = 2
                refresh()
                alert("Atualizações encontradas", "$queued de $checked repositório(s) têm commits novos e foram colocados na fila de download.")
            } else {
                alert("Tudo atualizado", "$checked repositório(s) salvos verificados. Nenhum commit novo encontrado.")
            }
        }
    }

    private fun copyLocal(target: ArchiveTarget) {
        if (!idle()) return
        background("Compactando clones locais em .tar.xz (LZMA2)…", {
            val ready = db.all().filter { storage.hasWorkingCopy(it) && it.state == "ready" }
            for (r in ready) {
                db.recordCheck(r.id, storage.inspectClone(r))
                val (headSha, _) = storage.publishCompressed(r, target)
                if (headSha.isNotBlank()) db.save(r.copy(head = headSha, error = ""))
                storage.deleteWorkingCopy(r)
            }
            ready.size
        }) { n ->
            alert(
                "Pasta compartilhada",
                if (n == 1) "1 projeto compactado em .tar.xz (cópia interna removida para liberar espaço)."
                else "$n projetos compactados em .tar.xz (cópias internas removidas para liberar espaço)."
            )
        }
    }

    private fun inspect(r: Repo) {
        if (!idle()) return
        background("Verificando a estrutura…", {
            val check = if (storage.hasWorkingCopy(r)) storage.inspectClone(r)
            else Network.inspect(r, secrets.get("github"), r.kind == Kind.RECOMPILER)
            db.recordCheck(r.id, check)
            check
        }) { result -> alert(result.grade.label, result.detail) }
    }

    private fun settings() {
        val box = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        fun secret(h: String) = EditText(this).apply {
            hint = h
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val router = secret(if (secrets.get("openrouter") != null) "Chave OpenRouter salva" else "Chave OpenRouter")
        val github = secret(if (secrets.get("github") != null) "Token GitHub salvo" else "Token GitHub opcional")
        box.addView(label("Deixe em branco para manter a chave atual."))
        val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
        val auto = CheckBox(this).apply {
            text = "Revisar novos projetos com OpenRouter automaticamente"
            isChecked = prefs.getBoolean("auto_ai", false)
        }
        box.addView(router); box.addView(github); box.addView(auto)
        box.addView(label("Ao ativar, o OpenRouter recebe metadados e indícios públicos dos projetos, inclusive nomes de arquivos encontrados pelo monitor.", 12f))
        AlertDialog.Builder(this).setTitle("Chaves protegidas no aparelho").setView(box)
            .setPositiveButton("Salvar") { _, _ ->
                runCatching {
                    if (router.text.isNotBlank()) secrets.put("openrouter", router.text.toString().trim())
                    if (github.text.isNotBlank()) secrets.put("github", github.text.toString().trim())
                    require(!auto.isChecked || secrets.get("openrouter") != null) { "Informe uma chave OpenRouter" }
                    prefs.edit().putBoolean("auto_ai", auto.isChecked).apply()
                }.onSuccess { toast("Configurações salvas") }.onFailure { alert("Falha ao salvar", it.message.orEmpty()) }
            }.setNeutralButton("Limpar chaves") { _, _ ->
                secrets.put("openrouter", ""); secrets.put("github", "")
                prefs.edit().putBoolean("auto_ai", false).apply(); toast("Chaves removidas")
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { toast("Nenhum navegador disponível") }
    }

    private fun export(r: Repo) {
        if (!idle()) return
        exportId = r.id
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip").putExtra(Intent.EXTRA_TITLE, RepoUrl.name(r.url) + ".zip")
        startActivityForResult(intent, 22)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 23) {
            if (resultCode != RESULT_OK) return
            val target = data?.data ?: return
            runCatching {
                contentResolver.takePersistableUriPermission(target, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                SharedFolder.save(this, target)
            }.onSuccess {
                refresh()
                if (all.any { it.path.isNotBlank() }) folderDialog()
                else toast("Pasta configurada")
            }.onFailure { alert("Pasta indisponível", it.message.orEmpty()) }
            return
        }
        if (requestCode != 22) return
        val id = exportId; exportId = null
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK || id == null) return
        val r = db.get(id) ?: return
        background("Exportando ZIP…", {
            val out = contentResolver.openOutputStream(uri, "w") ?: error("Destino indisponível")
            out.use { storage.export(r, it) }
        }) { alert("Exportação concluída", "O ZIP inclui o checkout e os dados Git disponíveis.") }
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        worker.shutdown()
        super.onDestroy()
    }
}
