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
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var platform: Spinner
    private lateinit var kind: Spinner
    private var all = emptyList<Repo>()
    private var visible = emptyList<Repo>()
    private var busy = false
    private var exportId: String? = null
    private var lastQuery = ""
    private var nextPage = 1
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (::summary.isInitialized) refresh()
        }
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
    private fun label(text: String, size: Float = 14f) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(Color.rgb(28, 43, 61))
    }
    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; setOnClickListener { action() }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun rowButtons(vararg buttons: Button): View {
        val box = row()
        for (b in buttons) box.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return box
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportId = savedInstanceState?.getString("exportId")
        val root = column().apply {
            setPadding(dp(14), dp(12), dp(14), dp(8))
            setBackgroundColor(Color.rgb(244, 247, 251))
        }
        root.addView(label("GameArchive", 26f).apply { setTypeface(typeface, 1) })
        root.addView(label("Catálogo e clones Git para Android"))
        summary = label("Carregando catálogo…").apply { setPadding(0, dp(8), 0, dp(4)) }
        root.addView(summary)
        root.addView(rowButtons(button("Buscar GitHub") { searchDialog() }, button("Adicionar URL") { addDialog() }))
        root.addView(rowButtons(button("IA · 12") { ai() }, button("Configurações") { settings() }))
        search = EditText(this).apply { hint = "Pesquisar nome ou descrição"; setSingleLine() }
        root.addView(search)
        val filters = row()
        platform = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Todos os consoles") + Platform.entries.map { it.label })
        }
        kind = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Todos os tipos") + Kind.entries.map { it.label })
        }
        filters.addView(platform, LinearLayout.LayoutParams(0, dp(48), 1.2f))
        filters.addView(kind, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(filters)
        root.addView(rowButtons(button("Enfileirar filtro") { queueFilter() },
            button("Iniciar / pausar") { toggleQueue() }))
        status = label("Pronto", 12f).apply { setPadding(0, dp(3), 0, dp(5)) }
        root.addView(status)
        list = ListView(this).apply {
            dividerHeight = dp(1)
            setOnItemClickListener { _, _, position, _ -> visible.getOrNull(position)?.let { detail(it.id) } }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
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
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(DownloadService.CHANGED), RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, IntentFilter(DownloadService.CHANGED))
        background("Importando catálogo local…", {
            db.seed(this)
            val prefs = getSharedPreferences("app", Context.MODE_PRIVATE)
            if (!DownloadService.running && !prefs.getBoolean("rules_v2", false)) {
                for (r in db.all().filter { !it.reviewed && !it.state.startsWith("queued") }) {
                    val v = Classifier.classify(r.title, r.description, r.hint)
                    applyVerdict(r, v, false)
                }
                prefs.edit().putBoolean("rules_v2", true).apply()
            }
            Unit
        }) { refresh() }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("exportId", exportId); super.onSaveInstanceState(outState)
    }
    private fun <T> background(message: String, work: () -> T, done: (T) -> Unit = {}) {
        if (busy) { toast("Aguarde a operação atual"); return }
        busy = true
        status.text = message
        worker.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                result.onSuccess { status.text = "Concluído"; done(it) }
                result.onFailure { status.text = "Falha"; alert("Falha", it.message ?: "Erro desconhecido") }
            }
        }
    }
    private fun refresh() {
        all = db.all()
        val ready = all.count { it.state == "ready" }
        val queued = all.count { it.state.startsWith("queued") }
        val errors = all.count { it.state == "error" }
        val space = storage.root.usableSpace / (1024 * 1024)
        summary.text = "Total ${all.size} · Locais $ready · Fila $queued · Erros $errors · Livre $space MiB"
        if (DownloadService.running) status.text = "Baixando · " + DownloadService.progress
        else if (!busy) status.text = "Fila parada"
        render()
    }
    private fun render() {
        if (!::list.isInitialized || !::search.isInitialized || !::platform.isInitialized || !::kind.isInitialized) return
        val q = search.text.toString().trim()
        val p = Platform.entries.getOrNull(platform.selectedItemPosition - 1)
        val k = Kind.entries.getOrNull(kind.selectedItemPosition - 1)
        visible = all.filter {
            (p == null || it.platform == p) && (k == null || it.kind == k) &&
                (q.isBlank() || (it.title + " " + it.description + " " + it.url + " " + it.hint).contains(q, true))
        }
        list.adapter = object : BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(position: Int) = visible[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val r = visible[position]
                val box = column().apply { setPadding(dp(9), dp(8), dp(9), dp(8)) }
                box.addView(label(r.title, 16f).apply { setTypeface(typeface, 1) })
                box.addView(label(r.platform.label + " · " + r.kind.label + " · " + stateLabel(r.state), 13f)
                    .apply { setTextColor(Color.rgb(42, 83, 128)) })
                if (r.error.isNotBlank()) box.addView(label(r.error, 12f))
                return box
            }
        }
    }
    private fun stateLabel(s: String) = when (s) {
        "catalog" -> "Catálogo"; "ready" -> "Local"; "queued_clone", "queued_fetch" -> "Na fila"
        "cloning" -> "Clonando"; "fetching" -> "Atualizando"; "error" -> "Erro"; else -> s
    }
    private fun alert(title: String, message: String) {
        if (!isFinishing && !isDestroyed) AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK", null).show()
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun idle(): Boolean {
        if (busy || DownloadService.running) { toast("Pause a fila e aguarde a operação atual"); return false }
        return true
    }
    private fun detail(id: String) {
        val r = db.get(id) ?: return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += (if (r.path.isBlank()) "Adicionar à fila de clone" else "Enfileirar atualização Git") to {
            if (idle()) {
                db.save(r.copy(state = if (r.path.isBlank()) "queued_clone" else "queued_fetch", error = ""))
                refresh(); toast("Adicionado à fila")
            }
        }
        if (r.state.startsWith("queued")) actions += "Retirar da fila" to {
            if (idle()) { db.save(r.copy(state = if (r.path.isBlank()) "catalog" else "ready", error = "")); refresh() }
        }
        actions += "Editar classificação" to { editClassification(r) }
        if (r.path.isNotBlank()) actions += "Exportar clone em ZIP" to { export(r) }
        actions += "Abrir repositório" to { open(r.url) }
        val body = column().apply { setPadding(dp(20), dp(10), dp(20), dp(10)) }
        body.addView(label(r.platform.label + " · " + r.kind.label + "\n" + r.description +
            "\n\n" + r.evidence + "\n" + r.url + if (r.path.isNotBlank()) "\n" + r.path else ""))
        val dialog = AlertDialog.Builder(this).setTitle(r.title)
            .setView(android.widget.ScrollView(this).apply { addView(body) })
            .setNegativeButton("Fechar", null).create()
        for ((title, action) in actions) body.addView(button(title) { dialog.dismiss(); action() })
        dialog.show()
    }
    private fun applyVerdict(r: Repo, v: Verdict, reviewed: Boolean) {
        var updated = r.copy(platform = v.platform, kind = v.kind, evidence = v.evidence, reviewed = reviewed)
        if (r.path.isNotBlank()) {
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
        box.addView(label("Console de origem")); box.addView(p); box.addView(label("Tipo")); box.addView(k)
        AlertDialog.Builder(this).setTitle("Classificação manual").setView(box)
            .setPositiveButton("Salvar") { _, _ ->
                applyVerdict(r, Verdict(Platform.entries[p.selectedItemPosition], Kind.entries[k.selectedItemPosition],
                    "Classificação manual"), true); refresh()
            }.setNegativeButton("Cancelar", null).show()
    }
    private fun queueFilter() {
        if (!idle()) return
        val candidates = visible.filter { it.path.isBlank() && it.state in setOf("catalog", "error") }
        if (candidates.isEmpty()) { toast("Nenhum clone pendente no filtro"); return }
        AlertDialog.Builder(this).setTitle("Enfileirar ${candidates.size} clones?")
            .setMessage("A fila baixa um repositório por vez e reserva 512 MiB livres.")
            .setPositiveButton("Enfileirar") { _, _ ->
                for (r in candidates) db.save(r.copy(state = "queued_clone", error = ""))
                refresh()
            }.setNegativeButton("Cancelar", null).show()
    }
    private fun toggleQueue() {
        val intent = Intent(this, DownloadService::class.java)
        if (DownloadService.running) {
            startService(intent.setAction(DownloadService.STOP)); status.text = "Pausando…"; return
        }
        if (busy) return
        if (all.none { it.state.startsWith("queued") }) { toast("Enfileire um projeto primeiro"); return }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        startForegroundService(intent.setAction(DownloadService.START))
    }
    private fun searchDialog() {
        val presets = listOf("Xbox 360 recompiler", "Nintendo Switch 2 recompilation", "Nintendo Switch recompilation",
            "PlayStation 3 recompilation", "PlayStation 2 recompiler", "GameCube recompilation",
            "Nintendo 64 recompilation", "PS Vita emulator", "Wii U emulator", "Dreamcast emulator")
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
            refresh(); alert("Busca concluída", "$total resultados · $count novos no catálogo." + aiStatus +
                if (total == 30 && page < 10) "\nUse Buscar GitHub para a próxima página." else "")
        }
    }
    private fun addDialog() {
        if (!idle()) return
        val input = EditText(this).apply { hint = "https://github.com/autor/projeto"; setSingleLine() }
        AlertDialog.Builder(this).setTitle("Adicionar repositório público").setView(input)
            .setPositiveButton("Adicionar") { _, _ ->
                val url = RepoUrl.normalize(input.text.toString())
                if (url == null) { alert("URL inválida", "Use HTTPS do GitHub, GitLab ou Codeberg."); return@setPositiveButton }
                background("Validando repositório…", {
                    val r = Network.publicRepo(url, secrets.get("github"))
                    val added = db.insert(r)
                    Pair(added, if (added) autoReview(listOf(r)) else "")
                }) { (added, aiStatus) ->
                    refresh()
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
        val batch = visible.filter { !it.reviewed && !it.state.startsWith("queued") }
            .sortedBy { if (it.platform == Platform.UNKNOWN) 0 else 1 }.take(12)
        if (batch.isEmpty()) { toast("Nenhum item pendente no filtro"); return }
        AlertDialog.Builder(this).setTitle("Revisar ${batch.size} com OpenRouter?")
            .setMessage("Serão enviados nomes, descrições e pistas do catálogo público. Usa apenas o roteador gratuito.")
            .setPositiveButton("Revisar") { _, _ ->
                background("Classificando com IA…", {
                    val results = Network.classifyAI(batch, key)
                    for (r in batch) results[r.id]?.let { applyVerdict(r, it, true) }
                    results.size
                }) { n -> refresh(); alert("Revisão concluída", "$n de ${batch.size} classificações válidas aplicadas.") }
            }.setNegativeButton("Cancelar", null).show()
    }
    private fun settings() {
        val box = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        fun secret(h: String) = EditText(this).apply {
            hint = h; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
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
        box.addView(label("Ao ativar, nomes, descrições e pistas públicas dos novos projetos serão enviados ao OpenRouter.", 12f))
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
