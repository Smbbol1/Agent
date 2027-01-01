package com.example.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AiAgentOption(
    val id: String,
    val name: String,
    val description: String,
    var targetUrl: String
)

data class AiPlatform(
    val id: String,
    val name: String,
    val supportsGuestMode: Boolean,
    val agents: MutableList<AiAgentOption>,
    var hasCreditsAvailable: Boolean = true
)

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var webViewContainer: FrameLayout
	private val tabWebViews = mutableListOf<WebView>()
	private var activeTabIndex = 0
	private lateinit var btnTabs: Button
	private lateinit var webView: WebView
    private lateinit var tvActiveAgent: TextView
    private lateinit var tvGoogleStatus: TextView
    private lateinit var switchGoogleAccount: SwitchCompat
    private lateinit var tvRememberCheck: TextView
    private lateinit var listAiPlatforms: ListView
    private lateinit var layoutLiveErrorBanner: LinearLayout
    private lateinit var tvLiveErrorMsg: TextView
    private lateinit var btnTermuxGit: Button
    private lateinit var btnTermuxAuto: Button
    private var termuxAutoPaste = true
    private var lastAutoExecHash = 0
    private var lastAutoExecTime = 0L

    private val platforms = mutableListOf<AiPlatform>()
    private lateinit var selectedPlatform: AiPlatform
    private lateinit var selectedAgent: AiAgentOption

    private var googleAccountOn = true
    private var rememberFileManager = false
    private var lastBackPressTime = 0L
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var tempCameraUri: Uri? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private val webMediaPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res -> val req = pendingWebPermissionRequest; pendingWebPermissionRequest = null; if (req != null) { if (res.values.all { it }) req.grant(req.resources) else { req.deny(); reportLiveError("Permiso de microfono o camara denegado") } } }
    private var onFolderPickedCallback: ((String) -> Unit)? = null
    private var pendingTermuxAction: (() -> Unit)? = null
    private val termuxPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) { pendingTermuxAction?.invoke(); pendingTermuxAction = null } else showTermuxPermHelp() }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris: Array<Uri>? = when {
            result.data?.clipData != null -> {
                val c = result.data!!.clipData!!.itemCount
                Array(c) { i -> result.data!!.clipData!!.getItemAt(i).uri }
            }
            result.data?.data != null -> arrayOf(result.data!!.data!!)
            tempCameraUri != null && result.resultCode == RESULT_OK -> arrayOf(tempCameraUri!!)
            else -> null
        }
        if (filePathCallback != null) {
            filePathCallback?.onReceiveValue(uris)
        } else if (uris != null && uris.isNotEmpty()) {
            runCatching {
                val dst = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "AgentM_${System.currentTimeMillis()}.jpg")
                contentResolver.openInputStream(uris[0])?.use { inp -> dst.outputStream().use { out -> inp.copyTo(out) } }
                Toast.makeText(this, "Foto guardada en Descargas: ${dst.name}", Toast.LENGTH_LONG).show()
            }
        }
        filePathCallback = null
        tempCameraUri = null
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openSystemSelector(true)
        else {
            reportLiveError("Permiso de camara denegado")
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    private val folderTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            try {
                contentResolver.takePersistableUriPermission(
                    it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                val parts = DocumentsContract.getTreeDocumentId(it).split(":")
                if (parts.size >= 2 && parts[0].equals("primary", true)) {
                    onFolderPickedCallback?.invoke("/sdcard/${parts[1]}")
                } else {
                    reportLiveError("Elige una carpeta del almacenamiento interno")
                }
            } catch (e: Exception) {
                reportLiveError("Error carpeta: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        File(cacheDir, "camera_temp").deleteRecursively()
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("agentm_prefs", MODE_PRIVATE)
        googleAccountOn = prefs.getBoolean("google_account_on", true)
        rememberFileManager = prefs.getBoolean("remember_file_manager", false)
        termuxAutoPaste = prefs.getBoolean("termux_auto_paste", true)

        platforms.addAll(loadCatalog())
        val lp = prefs.getString("last_platform_id", null)
        val la = prefs.getString("last_agent_id", null)
        selectedPlatform = platforms.find { it.id == lp } ?: platforms.first()
        selectedAgent = selectedPlatform.agents.find { it.id == la } ?: selectedPlatform.agents.first()

        bindViews()
        setupWebView()
        setupDrawerList()
        setupListeners()
        setupBackNavigation()
        val savedUrl = prefs.getString("last_url_" + selectedAgent.id, prefs.getString("last_chat_url", null))
        applyGoogleSessionState(false)
        val r = restoreWebViewFromDisk()
        if (!r) webView.loadUrl(savedUrl ?: selectedAgent.targetUrl)
        if (ContextCompat.checkSelfPermission(this, "com.termux.permission.RUN_COMMAND") != PackageManager.PERMISSION_GRANTED) termuxPermLauncher.launch("com.termux.permission.RUN_COMMAND")
    }

    private fun bindViews() {
        drawerLayout = findViewById(R.id.drawerLayout)
        webViewContainer = findViewById(R.id.webViewContainer)
		btnTabs = findViewById(R.id.btnTabs)
		webView = createAndAttachWebView()
        tvActiveAgent = findViewById(R.id.tvActiveAgent)
        tvGoogleStatus = findViewById(R.id.tvGoogleStatus)
        switchGoogleAccount = findViewById(R.id.switchGoogleAccount)
        tvRememberCheck = findViewById(R.id.tvRememberCheck)
        listAiPlatforms = findViewById(R.id.listAiPlatforms)
        layoutLiveErrorBanner = findViewById(R.id.layoutLiveErrorBanner)
        tvLiveErrorMsg = findViewById(R.id.tvLiveErrorMsg)
        btnTermuxGit = findViewById(R.id.btnTermuxGit)
        btnTermuxAuto = findViewById(R.id.btnTermuxAuto)
        updateTermuxAutoLabel()
        updateTermuxFolderLabel(); navigateTermuxToFolder(currentRepoPath())

        switchGoogleAccount.isChecked = googleAccountOn
        updateGoogleStatusLabel()
        updateRememberLabel()
        tvActiveAgent.text = selectedAgent.name
    }

    private fun reportLiveError(msg: String) {
        runOnUiThread {
            tvLiveErrorMsg.text = msg
            layoutLiveErrorBanner.visibility = View.VISIBLE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(target: WebView = webView) {
		val webView = target
        webView.setBackgroundColor(Color.BLACK)
        webView.addJavascriptInterface(TermuxAutoBridge(), "AgentBridge")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setGeolocationEnabled(false)
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        }
        webView.setDownloadListener { url, ua, disp, mime, _ ->
            try {
                val req = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mime)
                    addRequestHeader("User-Agent", ua)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, disp, mime))
                }
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, "Descargando archivo...", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                reportLiveError("Fallo descarga: ${e.message}")
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank() && url.startsWith("http")) {
                    prefs.edit().putString("last_chat_url", url).putString("last_url_" + selectedAgent.id, url).apply()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && url.startsWith("http")) prefs.edit().putString("last_chat_url", url).putString("last_platform_id", selectedPlatform.id).putString("last_agent_id", selectedAgent.id).apply()
                view?.evaluateJavascript("(function(){if(!window._agHook){window._agHook=1;if(navigator.clipboard&&navigator.clipboard.writeText){var ow=navigator.clipboard.writeText.bind(navigator.clipboard);navigator.clipboard.writeText=function(t){try{AgentBridge.onCopyClicked(String(t||''));}catch(e){}return ow(t);};}try{var oe=document.execCommand;document.execCommand=function(c){var r=oe.apply(this,arguments);if(String(c).toLowerCase()==='copy'){setTimeout(function(){try{AgentBridge.onCopyClicked('')}catch(e){}},120);}return r;};}catch(e){}document.addEventListener('copy',function(){setTimeout(function(){try{AgentBridge.onCopyClicked('');}catch(e){}},80);},true);document.addEventListener('click',function(e){var b=e.target.closest('button,[role=button]');if(b){var t=(b.innerText||b.getAttribute('aria-label')||'').toLowerCase();if(t.indexOf('cop')!=-1)AgentBridge.onCopyClicked('');}},true);}})()", null)
                val css = "javascript:(function(){var s=document.createElement('style');s.innerHTML='html,body{background-color:#000000 !important;color:#E3E3E8 !important;}';document.head.appendChild(s);})()"
                view?.evaluateJavascript(css, null)
            }
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val u = prefs.getString("last_url_" + selectedAgent.id, prefs.getString("last_chat_url", selectedAgent.targetUrl)) ?: selectedAgent.targetUrl
                runOnUiThread { webView.loadUrl(u) }
                return true
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    reportLiveError("Error de red: ${error?.description}")
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) { runOnUiThread { val perms = mutableListOf<String>(); if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) perms.add(Manifest.permission.RECORD_AUDIO); if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) perms.add(Manifest.permission.CAMERA); val miss = perms.filter { ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED }; if (miss.isEmpty()) request.grant(request.resources) else { pendingWebPermissionRequest?.deny(); pendingWebPermissionRequest = request; webMediaPermLauncher.launch(miss.toTypedArray()) } } }
            override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = cb
                val isImg = p?.acceptTypes?.any { it.contains("image", ignoreCase = true) } == true
                if (isImg) openGalleryDirect() else openSystemSelector(false)
                return true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); saveWebViewToDisk(); webView.url?.let { prefs.edit().putString("last_chat_url", it).apply() } }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) persistSessionNow()
    }
    override fun onPause() {
        persistSessionNow()
        super.onPause()
    }

    override fun onStop() {
        persistSessionNow()
        super.onStop()
    }

    private fun persistSessionNow() {
        val u = webView.url ?: ""
        if (u.startsWith("http")) {
            prefs.edit().putString("last_chat_url", u).putString("last_url_" + selectedAgent.id, u).commit()
        }
        runCatching {
            webView.evaluateJavascript("window.location.href") { raw ->
                val domUrl = raw?.trim('"') ?: ""
                if (domUrl.startsWith("http")) {
                    prefs.edit().putString("last_chat_url", domUrl).putString("last_url_" + selectedAgent.id, domUrl).apply()
                }
            }
        }
        saveWebViewToDisk()
        android.webkit.CookieManager.getInstance().flush()
    }

    private fun saveWebViewToDisk(){
try{
val b=Bundle()
if(webView.saveState(b)!=null){
val x=android.os.Parcel.obtain()
b.writeToParcel(x,0)
File(filesDir,"webview_state.bin").writeBytes(x.marshall())
x.recycle()
}
}catch(_:Exception){}
}
private fun restoreWebViewFromDisk():Boolean{
return try{
val f=File(filesDir,"webview_state.bin")
if(!f.exists()||f.length()==0L)return false
val bs=f.readBytes()
val x=android.os.Parcel.obtain()
x.unmarshall(bs,0,bs.size)
x.setDataPosition(0)
val b=Bundle.CREATOR.createFromParcel(x)
x.recycle()
webView.restoreState(b)!=null
}catch(_:Exception){false}
}

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
        val cur = webView.url
        if (cur.isNullOrBlank() || cur == "about:blank") {
            val u = prefs.getString("last_url_" + selectedAgent.id, prefs.getString("last_chat_url", selectedAgent.targetUrl)) ?: selectedAgent.targetUrl
            webView.loadUrl(u)
        }
    }

	private fun createAndAttachWebView(): WebView {
		val wv = WebView(this)
		wv.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
		webViewContainer.addView(wv)
		tabWebViews.add(wv)
		activeTabIndex = tabWebViews.lastIndex
		tabWebViews.forEachIndexed { idx, v -> v.visibility = if (idx == activeTabIndex) View.VISIBLE else View.GONE }
		updateTabsButtonLabel()
		return wv
	}

	private fun switchToTab(index: Int) {
		if (index !in tabWebViews.indices) return
		activeTabIndex = index
		webView = tabWebViews[index]
		tabWebViews.forEachIndexed { idx, v -> v.visibility = if (idx == index) View.VISIBLE else View.GONE }
		webView.onResume()
		updateTabsButtonLabel()
	}

	private fun updateTabsButtonLabel() {
		if (::btnTabs.isInitialized) btnTabs.text = "+${tabWebViews.size}"
	}

	private fun showTabsManagerDialog() {
		val items = mutableListOf("+ Nueva pestaña (${selectedAgent.name})")
		tabWebViews.forEachIndexed { idx, wv ->
			val mark = if (idx == activeTabIndex) "● " else "○ "
			val title = wv.title?.takeIf { it.isNotBlank() }?.take(26) ?: selectedAgent.name
			items.add("$mark Pestaña ${idx + 1}: $title")
		}
		AlertDialog.Builder(this).setTitle("Pestañas activas (${tabWebViews.size})").setItems(items.toTypedArray()) { _, which ->
			if (which == 0) {
				val newWv = createAndAttachWebView()
				webView = newWv
				setupWebView(newWv)
				applyGoogleSessionState(false)
				newWv.loadUrl(selectedAgent.targetUrl)
				Toast.makeText(this, "Pestaña ${tabWebViews.size} creada", Toast.LENGTH_SHORT).show()
			} else switchToTab(which - 1)
		}.setNeutralButton("Cerrar actual") { _, _ ->
			if (tabWebViews.size > 1) {
				val rem = tabWebViews.removeAt(activeTabIndex)
				webViewContainer.removeView(rem)
				rem.stopLoading(); rem.destroy()
				switchToTab((activeTabIndex - 1).coerceAtLeast(0))
			} else Toast.makeText(this, "Debe quedar al menos 1 pestaña", Toast.LENGTH_SHORT).show()
		}.setNegativeButton("Cerrar", null).show()
	}

	override fun onDestroy() {
		tabWebViews.forEach { runCatching { it.stopLoading(); it.destroy() } }
		tabWebViews.clear()
		super.onDestroy()
	}

    private fun applyGoogleSessionState(loadUrlAfter: Boolean) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)
        if (!googleAccountOn && loadUrlAfter) {
            cm.removeAllCookies(null)
            cm.flush()
            WebStorage.getInstance().deleteAllData()
        }
        if (loadUrlAfter) {
            prefs.edit().remove("last_chat_url").putString("last_platform_id", selectedPlatform.id).putString("last_agent_id", selectedAgent.id).apply()
            tvActiveAgent.text = selectedAgent.name
            webView.loadUrl(selectedAgent.targetUrl)
        }
    }

    private fun updateGoogleStatusLabel() {
        tvGoogleStatus.text = if (googleAccountOn) "Google ON" else "Invitado"
        tvGoogleStatus.setTextColor(ContextCompat.getColor(this, if (googleAccountOn) R.color.accent_blue else R.color.muted_text))
    }

    private fun updateRememberLabel() {
        tvRememberCheck.text = if (rememberFileManager) "[v] Gestor fijo" else "[ ] Recordar"
        tvRememberCheck.setTextColor(ContextCompat.getColor(this, if (rememberFileManager) R.color.accent_blue else R.color.muted_text))
    }

    private fun setupDrawerList() {
        val adapter = object : ArrayAdapter<AiPlatform>(this, android.R.layout.simple_list_item_2, android.R.id.text1, platforms) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val p = platforms[position]
                val t1 = view.findViewById<TextView>(android.R.id.text1)
                val t2 = view.findViewById<TextView>(android.R.id.text2)
                t1.text = "${p.name}  ${if (p.hasCreditsAvailable) "[Activa]" else "[Agotada]"}"
                t1.setTextColor(ContextCompat.getColor(context, R.color.white_soft))
                t1.textSize = 15f
                t2.text = if (p.supportsGuestMode) "Invitado y Google (Toca largo: estado)" else "Requiere Google ON (Toca largo: estado)"
                t2.setTextColor(if (!googleAccountOn && !p.supportsGuestMode) Color.parseColor("#F28B82") else ContextCompat.getColor(context, R.color.muted_text))
                t2.textSize = 11f
                view.setBackgroundColor(if (p.id == selectedPlatform.id) ContextCompat.getColor(context, R.color.card_dark) else Color.TRANSPARENT)
                return view
            }
        }
        listAiPlatforms.adapter = adapter
        listAiPlatforms.setOnItemClickListener { _, _, pos, _ ->
            selectedPlatform = platforms[pos]
            selectedAgent = selectedPlatform.agents.first()
            tvActiveAgent.text = selectedAgent.name
            val u = prefs.getString("last_url_" + selectedAgent.id, selectedAgent.targetUrl) ?: selectedAgent.targetUrl
            prefs.edit().putString("last_chat_url", u).putString("last_platform_id", selectedPlatform.id).putString("last_agent_id", selectedAgent.id).apply()
            webView.loadUrl(u)
            adapter.notifyDataSetChanged()
            drawerLayout.closeDrawer(GravityCompat.START)
        }
        listAiPlatforms.setOnItemLongClickListener { _, _, pos, _ ->
            val p = platforms[pos]
            p.hasCreditsAvailable = !p.hasCreditsAvailable
            saveCatalog()
            adapter.notifyDataSetChanged()
            Toast.makeText(this, "${p.name}: ${if (p.hasCreditsAvailable) "Activa" else "Agotada"}", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btnOpenDrawer).setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }
        findViewById<LinearLayout>(R.id.btnSelectAgent).setOnClickListener { view ->
            val popup = PopupMenu(this, view)
            selectedPlatform.agents.forEachIndexed { idx, agent ->
                popup.menu.add(0, idx, idx, "${agent.name} - ${agent.description}")
            }
            popup.menu.add(1, 998, 998, "Nuevo chat limpio (${selectedAgent.name})")
            popup.menu.add(1, 999, 999, "Editar URL de ${selectedAgent.name}...")
            popup.setOnMenuItemClickListener { item ->
                if (item.itemId == 999) showEditUrlDialog(selectedAgent)
                else if (item.itemId == 998) {
                    prefs.edit().remove("last_url_" + selectedAgent.id).putString("last_chat_url", selectedAgent.targetUrl).apply()
                    webView.loadUrl(selectedAgent.targetUrl)
                } else {
                    selectedAgent = selectedPlatform.agents[item.itemId]
                    tvActiveAgent.text = selectedAgent.name
                    val u = prefs.getString("last_url_" + selectedAgent.id, selectedAgent.targetUrl) ?: selectedAgent.targetUrl
                    prefs.edit().putString("last_chat_url", u).putString("last_agent_id", selectedAgent.id).apply()
                    webView.loadUrl(u)
                }
                true
            }
            popup.show()
        }
        switchGoogleAccount.setOnCheckedChangeListener { _, isChecked ->
            googleAccountOn = isChecked
            prefs.edit().putBoolean("google_account_on", isChecked).apply()
            updateGoogleStatusLabel()
            (listAiPlatforms.adapter as? BaseAdapter)?.notifyDataSetChanged()
            applyGoogleSessionState(true)
        }
        findViewById<LinearLayout>(R.id.btnRememberManager).setOnClickListener {
            rememberFileManager = !rememberFileManager
            prefs.edit().putBoolean("remember_file_manager", rememberFileManager).apply()
            if (!rememberFileManager) prefs.edit().remove("saved_file_manager_pkg").apply()
            updateRememberLabel()
        }
        findViewById<ImageButton>(R.id.btnReloadPage).setOnClickListener { webView.reload(); Toast.makeText(this, "Actualizando pestaña...", Toast.LENGTH_SHORT).show() }
		btnTabs.setOnClickListener { showTabsManagerDialog() }
		findViewById<ImageButton>(R.id.btnQuickCamera).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openSystemSelector(true)
            else cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
        findViewById<Button>(R.id.btnContextVault).setOnClickListener { showContextVaultDialog() }
        btnTermuxGit.setOnClickListener { showQuickRepoPicker() }
        btnTermuxGit.setOnLongClickListener { showTermuxDeployDialog(); true }
        btnTermuxAuto.setOnClickListener { termuxAutoPaste = !termuxAutoPaste; prefs.edit().putBoolean("termux_auto_paste", termuxAutoPaste).apply(); updateTermuxAutoLabel() }
        findViewById<ImageButton>(R.id.btnUpdateCatalog).setOnClickListener {
            Toast.makeText(this, "Vinculos verificados", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnCopyLiveError).setOnClickListener {
            val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("AgentM Error", tvLiveErrorMsg.text))
            Toast.makeText(this, "Error copiado", Toast.LENGTH_SHORT).show()
        }
        findViewById<ImageButton>(R.id.btnDismissLiveError).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                tvLiveErrorMsg.text = ""
                layoutLiveErrorBanner.visibility = View.GONE
            }
        }
    }

    private fun buildFileIntent(action: String, pkg: String? = null): Intent {
        return Intent(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            if (!pkg.isNullOrEmpty()) setPackage(pkg)
        }
    }

    private fun openGalleryDirect() {
        try {
            val pick = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            fileChooserLauncher.launch(pick)
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            fileChooserLauncher.launch(fallback)
        }
    }

    private fun openSystemSelector(forceCamera: Boolean) {
        try {
            val savedPkg = prefs.getString("saved_file_manager_pkg", null)
            val tempDir = File(cacheDir, "camera_temp").apply { mkdirs() }
            val photoFile = File.createTempFile("cam_", ".jpg", tempDir)
            val camUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
            tempCameraUri = camUri
            val camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, camUri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            if (forceCamera) {
                fileChooserLauncher.launch(camIntent)
                return
            }
            if (rememberFileManager && !savedPkg.isNullOrEmpty()) {
                try {
                    fileChooserLauncher.launch(buildFileIntent(Intent.ACTION_GET_CONTENT, savedPkg))
                    return
                } catch (_: Exception) {
                    prefs.edit().remove("saved_file_manager_pkg").apply()
                }
            }
            val pm = packageManager
            val map = LinkedHashMap<String, Pair<String, String>>()
            listOf(Intent.ACTION_GET_CONTENT, Intent.ACTION_OPEN_DOCUMENT).forEach { act ->
                pm.queryIntentActivities(buildFileIntent(act), 0).forEach { ri ->
                    val pkg = ri.activityInfo.packageName
                    if (pkg != packageName && !map.containsKey(pkg)) {
                        map[pkg] = Pair(ri.loadLabel(pm).toString(), act)
                    }
                }
            }
            val entries = map.entries.toList()
            val labels = entries.map { it.value.first }.toMutableList()
            labels.add("Selector del sistema (Recientes)")
            labels.add("Camara (Tomar foto)")
            val cbRemember = android.widget.CheckBox(this).apply {
                text = "Recordar este gestor para proximas veces"
                isChecked = rememberFileManager
                setTextColor(Color.WHITE)
                setPadding(48, 24, 48, 8)
            }
            AlertDialog.Builder(this)
                .setTitle("Elegir gestor de archivos")
                .setView(cbRemember)
                .setItems(labels.toTypedArray()) { _, which ->
                    rememberFileManager = cbRemember.isChecked
                    prefs.edit().putBoolean("remember_file_manager", rememberFileManager).apply()
                    when {
                        which < entries.size -> {
                            val chosen = entries[which]
                            if (rememberFileManager) {
                                prefs.edit().putString("saved_file_manager_pkg", chosen.key).apply()
                            }
                            fileChooserLauncher.launch(buildFileIntent(chosen.value.second, chosen.key))
                        }
                        which == entries.size -> {
                            fileChooserLauncher.launch(buildFileIntent(Intent.ACTION_OPEN_DOCUMENT))
                        }
                        else -> fileChooserLauncher.launch(camIntent)
                    }
                }
                .setOnCancelListener {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                }
                .show()
        } catch (e: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            reportLiveError("Error selector: ${e.message}")
        }
    }

	private fun saveContextTxtToDownloads(content: String): String { val fn = "Tema_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault()).format(java.util.Date()) + ".txt"; val bytes = content.toByteArray(Charsets.UTF_8); if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { try { val cv = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, fn); put(MediaStore.Downloads.MIME_TYPE, "text/plain"); put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS); put(MediaStore.Downloads.IS_PENDING, 1) }; val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!; contentResolver.openOutputStream(u, "wt")!!.use { it.write(bytes); it.flush() }; cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0); contentResolver.update(u, cv, null, null); return fn } catch (e: Exception) { reportLiveError("Error Descargas: " + e.message) } }; return try { val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }; File(dir, fn).writeBytes(bytes); fn } catch (e: Exception) { val fb = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fn); fb.writeBytes(bytes); fb.absolutePath } }
    private fun showContextVaultDialog() {
		val input = EditText(this).apply { setText("Extrayendo resumen tecnico del chat..."); setTextColor(Color.WHITE); minLines = 8; maxLines = 14 }
		val js = "(function(){try{var els=document.querySelectorAll('article,[data-message-author-role],.conversation-turn,.message-content,main p,main pre');var out=[];els.forEach(function(e){var tx=(e.innerText||'').trim();if(tx.length>15&&out.indexOf(tx)===-1)out.push(tx);});if(!out.length)out=[(document.body.innerText||'').trim()];return out.slice(-12).join(' --- ').slice(0,4500);}catch(e){return '';}})()"
		webView.evaluateJavascript(js) { raw ->
			val clean = (raw ?: "").trim().trim(34.toChar()).replace(92.toChar().toString() + 34.toChar(), 34.toChar().toString())
			val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
			val nl = 10.toChar().toString()
			val summary = if (clean.length > 20) "=== RESUMEN TECNICO DEL TEMA ($date) ===" + nl + "Agente: ${selectedAgent.name}" + nl + "URL: ${webView.url ?: selectedAgent.targetUrl}" + nl + nl + "CONTENIDO Y AVANCES DEL CHAT:" + nl + clean else prefs.getString("saved_context_prompt", "") ?: ""
			input.setText(summary)
		}
		AlertDialog.Builder(this).setTitle("Mochila de Contexto (Tema)").setView(input).setPositiveButton("Guardar y Copiar") { _, _ ->
			val nl = 10.toChar().toString(); val sep = nl + "===TEMA===" + nl
			val txt = input.text.toString().trim()
			val stamp = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
			val prev = prefs.getString("saved_themes_hist", "") ?: ""
			val entry = "[$stamp - ${selectedAgent.name}]" + nl + txt
			val updated = (listOf(entry) + prev.split(sep).filter { it.isNotBlank() }).take(15).joinToString(sep)
			prefs.edit().putString("saved_context_prompt", txt).putString("saved_themes_hist", updated).apply()
			val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
			cb.setPrimaryClip(ClipData.newPlainText("AgentM Context", "Continua ayudandome con este proyecto basandote en el contexto previo:" + nl + nl + txt))
			val savedFile = saveContextTxtToDownloads(txt); Toast.makeText(this, "Copiado y guardado en Descargas: " + savedFile, Toast.LENGTH_LONG).show()
		}.setNeutralButton("Temas guardados") { _, _ ->
			val nl = 10.toChar().toString(); val sep = nl + "===TEMA===" + nl
			val list = (prefs.getString("saved_themes_hist", "") ?: "").split(sep).filter { it.isNotBlank() }
			if (list.isEmpty()) Toast.makeText(this, "Aun no hay temas guardados", Toast.LENGTH_SHORT).show()
			else AlertDialog.Builder(this).setTitle("Recuperar tema guardado").setItems(list.map { it.lines().take(2).joinToString(" - ").take(55) }.toTypedArray()) { _, i ->
				val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
				cb.setPrimaryClip(ClipData.newPlainText("AgentM Context", "Continua ayudandome con este proyecto basandote en el contexto previo:" + nl + nl + list[i]))
				Toast.makeText(this, "Tema recuperado y copiado", Toast.LENGTH_SHORT).show()
			}.show()
		}.setNegativeButton("Cerrar", null).show()
	}

    private fun showEditUrlDialog(agent: AiAgentOption) {
        val input = EditText(this).apply {
            setText(agent.targetUrl)
            setTextColor(Color.WHITE)
        }
        AlertDialog.Builder(this)
            .setTitle("Actualizar URL: ${agent.name}")
            .setView(input)
            .setPositiveButton("Guardar") { _, _ ->
                agent.targetUrl = input.text.toString().trim()
                saveCatalog()
                webView.loadUrl(agent.targetUrl)
                Toast.makeText(this, "URL actualizada", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun currentRepoPath(): String = prefs.getString("termux_repo_root", "/data/data/com.termux/files/home/Agent") ?: "/data/data/com.termux/files/home/Agent"

    private fun updateTermuxAutoLabel() { btnTermuxAuto.text = if (termuxAutoPaste) "Auto ON" else "Auto OFF"; btnTermuxAuto.setTextColor(ContextCompat.getColor(this, if (termuxAutoPaste) R.color.accent_blue else R.color.muted_text)) }


    private fun updateTermuxFolderLabel() {
        val name = currentRepoPath().trimEnd('/').substringAfterLast('/').ifEmpty { "Agent" }
        btnTermuxGit.text = ">_ $name"
    }

    private fun navigateTermuxToFolder(folderPath: String) { val r64 = android.util.Base64.encodeToString(folderPath.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP); val cmd = "DIR=$(echo '$r64' | base64 -d); mkdir -p \"${'$'}DIR\" && cd \"${'$'}DIR\" && if command -v tmux >/dev/null 2>&1; then if tmux has-session 2>/dev/null; then tmux send-keys -t 0 \"cd '${'$'}DIR' && clear\" Enter; else tmux new-session -d -s main -c \"${'$'}DIR\" && am startservice --user 0 -n com.termux/com.termux.app.RunCommandService -a com.termux.RUN_COMMAND --es com.termux.RUN_COMMAND_PATH /data/data/com.termux/files/usr/bin/tmux --esa com.termux.RUN_COMMAND_ARGUMENTS attach,-t,main --ez com.termux.RUN_COMMAND_BACKGROUND false; fi; fi"; sendCommandToTermux(cmd, true) }
    private fun showQuickRepoPicker() {
        val base = "/data/data/com.termux/files/home"
        val saved = prefs.getString("repo_history", "Agent,Fulguris,HeliBoard") ?: "Agent"
        val list = saved.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        val opts = list.map { "Carpeta: $it" } + listOf("+ Escribir otra carpeta...")
        AlertDialog.Builder(this).setTitle("Destino Termux (${currentRepoPath().substringAfterLast('/')})").setPositiveButton("Escanear carpetas Termux (~)") { _, _ -> syncTermuxFolders(base) }.setNeutralButton("Gestor de archivos") { _, _ -> onFolderPickedCallback = { path -> prefs.edit().putString("termux_repo_root", path).apply(); updateTermuxFolderLabel(); navigateTermuxToFolder(currentRepoPath()) }; folderTreeLauncher.launch(null) }.setItems(opts.toTypedArray()) { _, w ->
            if (w < list.size) {
                prefs.edit().putString("termux_repo_root", "$base/${list[w]}").apply()
                updateTermuxFolderLabel(); navigateTermuxToFolder(currentRepoPath())
            } else showNewFolderInput(base, list)
        }.show()
    }

    private fun syncTermuxFolders(base: String) {
		val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
		val out = File(dir, "termux_repos.txt")
		runCatching { if (out.exists()) out.delete() }
		val cmd = "ls -d /data/data/com.termux/files/home/*/.git 2>/dev/null | xargs -n1 dirname 2>/dev/null | xargs -n1 basename 2>/dev/null > ${out.absolutePath}"
		sendCommandToTermux(cmd, true)
		Toast.makeText(this, "Escaneando repositorios en Termux...", Toast.LENGTH_SHORT).show()
		webView.postDelayed({ showScannedTermuxFolders(base, out) }, 2500L)
	}

    private fun showScannedTermuxFolders(base: String, out: File) {
        val found = runCatching {
            if (out.exists() && out.canRead()) out.readLines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            else emptyList()
        }.getOrElse { emptyList() }
        if (found.isEmpty()) { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + packageName))); Toast.makeText(this, "Activa Acceso a todos los archivos para AgentM", Toast.LENGTH_LONG).show(); return }; val st = if (!out.exists()) "Termux no genero el archivo (revisa allow-external-apps)" else "0 carpetas .git en home (bytes=" + out.length() + ")"; reportLiveError(st); return }
        prefs.edit().putString("repo_history", found.joinToString(",")).apply()
        AlertDialog.Builder(this).setTitle("Carpetas en Termux (${found.size})").setItems(found.toTypedArray()) { _, w -> prefs.edit().putString("termux_repo_root", "$base/${found[w]}").apply(); updateTermuxFolderLabel(); navigateTermuxToFolder(currentRepoPath()); Toast.makeText(this, "Carpeta activa: ${found[w]}", Toast.LENGTH_SHORT).show() }.setNegativeButton("Cerrar", null).show()
    }

    private fun showNewFolderInput(base: String, list: MutableList<String>) {
        val et = EditText(this).apply { hint = "Ej: MiNuevaApp"; setTextColor(Color.WHITE) }
        AlertDialog.Builder(this).setTitle("Nombre de carpeta en Termux").setView(et).setPositiveButton("Usar") { _, _ ->
            val n = et.text.toString().trim().trim('/')
            if (n.isNotEmpty()) {
                if (!list.contains(n)) list.add(0, n)
                prefs.edit().putString("repo_history", list.joinToString(",")).putString("termux_repo_root", "$base/$n").apply()
                updateTermuxFolderLabel(); navigateTermuxToFolder(currentRepoPath())
            }
        }.setNegativeButton("Cancelar", null).show()
    }

    inner class TermuxAutoBridge {
        @android.webkit.JavascriptInterface
        fun onCopyClicked(directText: String? = null) {
            runOnUiThread {
                webView.postDelayed({
                    val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    val code = (directText?.takeIf { it.isNotBlank() } ?: cb.primaryClip?.getItemAt(0)?.text?.toString() ?: "").trim()
                    val now = System.currentTimeMillis(); if (!termuxAutoPaste) { reportLiveError("Termux AutoPaste desactivado"); return@postDelayed }; if (code.isEmpty()) { reportLiveError("Copiar vacio: sin texto en portapapeles"); return@postDelayed }; if (code.hashCode() == lastAutoExecHash && now - lastAutoExecTime <= 2500L) { return@postDelayed }; if (true) {
                        lastAutoExecHash = code.hashCode(); lastAutoExecTime = now
                        val repo = currentRepoPath()
                        val b64 = android.util.Base64.encodeToString((code + "\n").toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        val r64 = android.util.Base64.encodeToString(repo.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
                        val st = "/data/data/com.termux/files/usr/tmp/agentm_tmux.state"; val sh = "/data/data/com.termux/files/usr/tmp/agentm_exec.sh"
                    val cmd = """TARGET=$(echo '$r64' | base64 -d); mkdir -p "${'$'}TARGET" && cd "${'$'}TARGET" && { echo "cd \"${'$'}TARGET\""; echo '$b64' | base64 -d; } > $sh; if ! command -v tmux >/dev/null 2>&1; then echo NO_TMUX > $st; bash $sh; elif ! tmux has-session 2>/dev/null; then echo NO_SESSION > $st; bash $sh; else echo OK > $st; tmux send-keys "bash $sh" Enter; fi"""
                    sendCommandToTermux(cmd, false)
                    webView.postDelayed({ val v = runCatching { java.io.File(st).readText().trim() }.getOrDefault(""); if (v == "NO_TMUX") reportLiveError("Nota Termux: instala tmux (pkg install -y tmux) y ejecuta tmux para verlo en vivo") else if (v == "NO_SESSION") reportLiveError("Nota Termux: escribe tmux en Termux para ver los comandos ejecutarse en vivo") }, 1100L)
                    }
                }, 250L)
            }
        }
    }

    private fun showTermuxPermHelp() {
        AlertDialog.Builder(this).setTitle("Permiso de Termux requerido").setMessage("1. En Termux ejecuta: allow-external-apps = true\n2. En Ajustes > Aplicaciones > AgentM > Permisos activa Ejecutar comandos en entorno Termux (si aparece gris, toca menu 3 puntos > Permitir ajustes restringidos).").setPositiveButton("Abrir Ajustes") { _, _ -> startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }.setNegativeButton("Cerrar", null).show()
    }

    private fun sendCommandToTermux(bashCmd: String, bg: Boolean) {
        val perm = "com.termux.permission.RUN_COMMAND"
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) { pendingTermuxAction = { sendCommandToTermux(bashCmd, bg) }; reportLiveError("Termux: falta permiso RUN_COMMAND"); termuxPermLauncher.launch(perm); return }
        try {
            val intent = Intent("com.termux.RUN_COMMAND").apply {
                setClassName("com.termux", "com.termux.app.RunCommandService")
                putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
                putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", bashCmd))
                putExtra("com.termux.RUN_COMMAND_WORKDIR", currentRepoPath())
                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            if (!bg) packageManager.getLaunchIntentForPackage("com.termux")?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }?.let { startActivity(it) } ?: reportLiveError("Termux app no encontrada"); if (!bg) Toast.makeText(this, "Termux OK -> ${currentRepoPath().substringAfterLast(47.toChar())}", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            reportLiveError("Termux error (${e.javaClass.simpleName}): ${e.message}"); showTermuxPermHelp()
        }
    }

    private fun showTermuxDeployDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etRepo = EditText(this).apply {
            setText(prefs.getString("termux_repo_root", "/data/data/com.termux/files/home/Agent"))
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        val etSub = EditText(this).apply {
            setText(prefs.getString("termux_sub_folder", "app/src/main/java/com/example/app"))
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        val etFile = EditText(this).apply {
            setText(prefs.getString("termux_target_file", "MainActivity.kt"))
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        val btnQuick = Button(this).apply {
            text = "Archivos rapidos: MainActivity / Manifest / Gradle"
            textSize = 11f
            setOnClickListener {
                val items = arrayOf(
                    "MainActivity.kt -> app/src/main/java/com/example/app",
                    "AndroidManifest.xml -> app/src/main",
                    "build.gradle.kts -> app",
                    "strings.xml -> app/src/main/res/values"
                )
                AlertDialog.Builder(this@MainActivity).setItems(items) { _, w ->
                    val parts = items[w].split(" -> ")
                    etFile.setText(parts[0])
                    etSub.setText(parts[1])
                }.show()
            }
        }
        val btnBrowse = Button(this).apply {
            text = "Explorar carpeta en almacenamiento"
            textSize = 11f
            setOnClickListener {
                onFolderPickedCallback = { path -> etRepo.setText(path); etSub.setText("") }
                folderTreeLauncher.launch(null)
            }
        }
        layout.addView(btnQuick)
        layout.addView(btnBrowse)
        layout.addView(etRepo)
        layout.addView(etSub)
        layout.addView(etFile)

        AlertDialog.Builder(this)
            .setTitle("Enviar Codigo a Termux / GitHub")
            .setView(layout)
            .setPositiveButton("Push a GitHub") { _, _ ->
                val repo = etRepo.text.toString().trim().trimEnd('/')
                val sub = etSub.text.toString().trim().trim('/')
                val file = etFile.text.toString().trim()
                prefs.edit()
                    .putString("termux_repo_root", repo)
                    .putString("termux_sub_folder", sub)
                    .putString("termux_target_file", file)
                    .apply()
                executeTermuxSafePush(repo, sub, file)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun executeTermuxSafePush(repoRoot: String, subFolder: String, fileName: String) {
        val cb = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val code = cb.primaryClip?.getItemAt(0)?.text?.toString()
        if (code.isNullOrBlank()) {
            reportLiveError("Portapapeles vacio: copia primero el codigo de la IA")
            return
        }
        try {
            val syncDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ai_code_sync").apply { mkdirs() }
            val bridgeFile = File(syncDir, fileName)
            bridgeFile.writeText(code)

            val targetDir = if (subFolder.isEmpty()) repoRoot else "$repoRoot/$subFolder"
            val fullPath = "$targetDir/$fileName"

            val bashCmd = """
                if [ -d "$repoRoot/.git" ]; then
                    cd "$repoRoot" &&
                    git pull --rebase &&
                    mkdir -p "$targetDir" &&
                    cp "${bridgeFile.absolutePath}" "$fullPath" &&
                    git add "$fullPath" &&
                    git commit -m "Update $fileName desde AgentM" &&
                    git push &&
                    echo "OK: Subido a GitHub" &&
                    sleep 2
                else
                    echo "ERROR: $repoRoot no es un repo .git valido"
                    read -p "Presiona Enter..."
                fi
            """.trimIndent()

            sendCommandToTermux(bashCmd, false)
        } catch (e: Exception) { reportLiveError("Error sync: ${e.message}") }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    drawerLayout.isDrawerOpen(GravityCompat.START) -> drawerLayout.closeDrawer(GravityCompat.START)
                    webView.canGoBack() -> webView.goBack()
                    else -> {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressTime < 2000) finish()
                        else {
                            lastBackPressTime = now
                            drawerLayout.openDrawer(GravityCompat.START)
                            Toast.makeText(this@MainActivity, "Elige otra IA o presiona Atras para salir", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        })
    }

    private fun saveCatalog() {
        val root = JSONArray()
        platforms.forEach { p ->
            val obj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("guest", p.supportsGuestMode)
                put("credits", p.hasCreditsAvailable)
                val arr = JSONArray()
                p.agents.forEach { a ->
                    arr.put(JSONObject().apply {
                        put("id", a.id)
                        put("name", a.name)
                        put("desc", a.description)
                        put("url", a.targetUrl)
                    })
                }
                put("agents", arr)
            }
            root.put(obj)
        }
        prefs.edit().putString("saved_catalog_json", root.toString()).apply()
    }

    private fun loadCatalog(): List<AiPlatform> {
        val json = prefs.getString("saved_catalog_json", null)
        if (json != null) {
            try {
                val arr = JSONArray(json)
                val res = MutableList(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    val aArr = o.getJSONArray("agents")
                    val agents = MutableList(aArr.length()) { j ->
                        val ao = aArr.getJSONObject(j)
                        AiAgentOption(ao.getString("id"), ao.getString("name"), ao.getString("desc"), ao.getString("url"))
                    }
                    AiPlatform(o.getString("id"), o.getString("name"), o.getBoolean("guest"), agents, o.optBoolean("credits", true))
                }
                if (res.none { it.id == "google_ai" }) { val u3 = "https://" + intArrayOf(120,120,120,47,104,112,112,104,109,102,47,100,112,110,48,116,102,98,115,100,105,64,118,101,110,62,54,49).map { (it - 1).toChar() }.joinToString(""); res.add(0, AiPlatform("google_ai", "Google Modo IA", true, mutableListOf(AiAgentOption("gai1", "Google Modo IA", "Chat directo sin cuenta", u3)))) }
                return res
            } catch (_: Exception) {}
        }
        fun u(arr: IntArray): String = "https://" + arr.map { (it - 1).toChar() }.joinToString("")
        val uGem1 = u(intArrayOf(104,102,110,106,111,106,47,104,112,112,104,109,102,47,100,112,110,48,98,113,113))
        val uGem2 = u(intArrayOf(104,102,110,106,111,106,47,104,112,112,104,109,102,47,100,112,110,48,104,102,110,116,48,119,106,102,120))
        val uGem3 = u(intArrayOf(120,120,120,47,104,112,112,104,109,102,47,100,112,110,48,116,102,98,115,100,105,64,118,101,110,62,54,49))
        val uGpt1 = u(intArrayOf(100,105,98,117,104,113,117,47,100,112,110,48))
        val uGpt2 = u(intArrayOf(100,105,98,117,104,113,117,47,100,112,110,48,104,113,117,116))
        val uCld1 = u(intArrayOf(100,109,98,118,101,102,47,98,106,48,111,102,120))
        val uCld2 = u(intArrayOf(100,109,98,118,101,102,47,98,106,48,113,115,112,107,102,100,117,116))
        val uDs1  = u(intArrayOf(100,105,98,117,47,101,102,102,113,116,102,102,108,47,100,112,110,48))
        val uPpl1 = u(intArrayOf(120,120,120,47,113,102,115,113,109,102,121,106,117,122,47,98,106,48))
        val uPpl2 = u(intArrayOf(120,120,120,47,113,102,115,113,109,102,121,106,117,122,47,98,106,48,116,113,98,100,102,116))
        val uCop1 = u(intArrayOf(100,112,113,106,109,112,117,47,110,106,100,115,112,116,112,103,117,47,100,112,110,48))
        val uGrk1 = u(intArrayOf(104,115,112,108,47,100,112,110,48))
        val uQwn1 = u(intArrayOf(100,105,98,117,47,114,120,102,111,47,98,106,48))
        val uMis1 = u(intArrayOf(100,105,98,117,47,110,106,116,117,115,98,109,47,98,106,48,100,105,98,117))
        val uPoe1 = u(intArrayOf(113,112,102,47,100,112,110,48))

        return listOf(
            AiPlatform("google_ai", "Google Modo IA", true, mutableListOf(
                AiAgentOption("gai1", "Google Modo IA", "Chat directo sin cuenta", uGem3)
            )),
            AiPlatform("gemini", "Gemini", false, mutableListOf(
                AiAgentOption("g1", "Gemini Chat", "Uso diario multimodal", uGem1),
                AiAgentOption("g2", "Gems (Agentes)", "Asistentes personalizados", uGem2),
                AiAgentOption("g3", "Modo IA (Sin cuenta)", "Chat directo Google AI", uGem3)
            )),
            AiPlatform("chatgpt", "ChatGPT", true, mutableListOf(
                AiAgentOption("c1", "ChatGPT", "Chat general y voz", uGpt1),
                AiAgentOption("c2", "Explorar GPTs", "Agentes especializados", uGpt2)
            )),
            AiPlatform("claude", "Claude", false, mutableListOf(
                AiAgentOption("cl1", "Claude Chat", "Codigo y analisis", uCld1),
                AiAgentOption("cl2", "Proyectos", "Espacios con contexto", uCld2)
            )),
            AiPlatform("deepseek", "DeepSeek", false, mutableListOf(
                AiAgentOption("d1", "DeepSeek V3 / R1", "Chat y razonamiento", uDs1)
            )),
            AiPlatform("perplexity", "Perplexity", true, mutableListOf(
                AiAgentOption("p1", "Busqueda Rapida", "Respuestas con fuentes", uPpl1),
                AiAgentOption("p2", "Spaces (Agentes)", "Colecciones tematicas", uPpl2)
            )),
            AiPlatform("copilot", "Microsoft Copilot", true, mutableListOf(
                AiAgentOption("co1", "Copilot Chat", "Asistente diario web", uCop1)
            )),
            AiPlatform("grok", "Grok", true, mutableListOf(
                AiAgentOption("gr1", "Grok Web", "Chat en tiempo real", uGrk1)
            )),
            AiPlatform("qwen", "Qwen", true, mutableListOf(
                AiAgentOption("qw1", "Qwen Chat", "Modelos Qwen y Coder", uQwn1)
            )),
            AiPlatform("mistral", "Mistral (Le Chat)", true, mutableListOf(
                AiAgentOption("mi1", "Le Chat", "Respuestas ultrarrapidas", uMis1)
            )),
            AiPlatform("poe", "Poe", false, mutableListOf(
                AiAgentOption("po1", "Multi-Agentes Poe", "Explorador de bots", uPoe1)
            ))
        )
    }
}
