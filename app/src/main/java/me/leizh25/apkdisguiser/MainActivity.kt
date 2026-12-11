package me.leizh25.apkdisguiser

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.net.URL
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.leizh25.apkdisguiser.ui.theme.APKTheme
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File
import java.text.DateFormat
import java.util.Date

open class MainActivity : ComponentActivity() {
    protected open val floatingSearch = false

    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(this)) startFloatingButton()
        else message = "请允许在其他应用上层显示"
    }

    private fun startFloatingButton(showMessage: Boolean = true) {
        androidx.core.content.ContextCompat.startForegroundService(
            this, Intent(this, FloatingSearchService::class.java)
        )
        if (showMessage) message = "悬浮按钮已开启"
    }

    private fun enableFloatingButton() {
        if (Settings.canDrawOverlays(this)) {
            startFloatingButton()
        } else {
            try {
                overlayPermission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri(packageName)))
            } catch (_: android.content.ActivityNotFoundException) {
                message = "设备无法打开悬浮窗权限设置"
            }
        }
    }
    private val catalog = Catalog()
    private val storage by lazy { getSharedPreferences("installations", MODE_PRIVATE) }
    private var history by mutableStateOf(emptyList<String>())
    private var embedIcon by mutableStateOf(false)
    private companion object {
        const val SHIZUKU_PERMISSION_REQUEST = 1
        const val SHIZUKU_PERMISSION_DEBOUNCE_MS = 2_000L
        var requestingRoot by mutableStateOf(false)
    }

    private var rootGranted by mutableStateOf(false)
    private var shizukuStatus by mutableStateOf(ShizukuStatus.Unavailable)
    private var shizukuEnabled by mutableStateOf(true)
    private var nextShizukuPermissionRequestAt = 0L
    private val shizukuActive get() = shizukuEnabled && shizukuStatus == ShizukuStatus.Authorized
    private val shizukuReceived = Shizuku.OnBinderReceivedListener { refreshShizukuStatus() }
    private val shizukuDead = Shizuku.OnBinderDeadListener { refreshShizukuStatus() }
    private val shizukuPermission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == SHIZUKU_PERMISSION_REQUEST) {
            refreshShizukuStatus()
            if (result == PackageManager.PERMISSION_GRANTED) {
                setShizukuMode(true)
            } else {
                message = "未获得 Shizuku 授权"
            }
        }
    }

    private fun refreshShizukuStatus() {
        shizukuStatus = runCatching {
            when {
                !Shizuku.pingBinder() || Shizuku.isPreV11() -> ShizukuStatus.Unavailable
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> ShizukuStatus.Authorized
                else -> ShizukuStatus.NeedsPermission
            }
        }.getOrDefault(ShizukuStatus.Unavailable)
    }

    private fun requestShizukuPermission() {
        refreshShizukuStatus()
        if (shizukuStatus == ShizukuStatus.Authorized) {
            setShizukuMode(true)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now < nextShizukuPermissionRequestAt) return
        nextShizukuPermissionRequestAt = now + SHIZUKU_PERMISSION_DEBOUNCE_MS
        message = "请授权Shizuku权限"
        if (shizukuStatus == ShizukuStatus.Unavailable) return
        try {
            if (!Shizuku.shouldShowRequestPermissionRationale()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
            }
        } catch (exception: RuntimeException) {
            android.util.Log.w("MainActivity", "无法请求 Shizuku 授权", exception)
            refreshShizukuStatus()
        }
    }

    private fun setShizukuMode(enabled: Boolean) {
        shizukuEnabled = enabled
        storage.edit().putBoolean("shizukuMode", enabled).apply()
    }

    private fun setRootMode(enabled: Boolean) {
        rootGranted = enabled
        storage.edit().putBoolean("rootMode", enabled).apply()
    }

    private fun enableRootMode() {
        if (requestingRoot) return
        requestingRoot = true
        lifecycleScope.launch {
            try {
                setRootMode(withContext(Dispatchers.IO) { RootPackages.available() })
                if (!rootGranted) message = "未获得 Root 授权"
            } finally {
                requestingRoot = false
            }
        }
    }
    private var uninstallTarget by mutableStateOf<Pair<CatalogApp, PackageOperationMode>?>(null)
    private var systemUninstallIds = emptyList<String>()
    private var systemUninstallIndex = 0
    private var records by mutableStateOf(emptyList<Record>())
    private var revision by mutableIntStateOf(0)
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private val installer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refresh()
        busy = false
    }
    private val systemUninstaller = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (systemUninstallIndex < systemUninstallIds.size) {
            systemUninstallIndex++
            refresh()
            launchNextSystemUninstall()
        }
    }

    private val permissionScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val selected = storage.getString("permissionSelection", null)?.let(::JSONObject)
        storage.edit().remove("permissionSelection").apply()
        if (selected != null && packageManager.canRequestPackageInstalls()) {
            install(CatalogApp(selected.getString("id"), selected.getString("name"), selected.optString("icon"), selected.optString("versionName")))
        } else {
            busy = false
            message = "请先允许此应用安装未知应用"
        }
    }

    private var checkingUpdate by mutableStateOf(false)
    private var latestUpdate by mutableStateOf<AppUpdates.Release?>(null)
    private var availableUpdate by mutableStateOf<AppUpdates.Release?>(null)

    @Suppress("DEPRECATION")
    private fun checkForUpdate(manual: Boolean) {
        if (checkingUpdate) return
        val now = System.currentTimeMillis()
        val last = storage.getLong("lastUpdateCheck", 0)
        if (!manual && now - last in 0 until 86_400_000L) return
        checkingUpdate = true
        storage.edit().putLong("lastUpdateCheck", now).apply()
        lifecycleScope.launch {
            try {
                val release = withContext(Dispatchers.IO) { AppUpdates.latest() }
                val installed = packageManager.getPackageInfo(packageName, 0)
                val versionCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(installed)
                if (release != null && release.versionCode > versionCode) {
                    latestUpdate = release
                    availableUpdate = release
                } else {
                    latestUpdate = null
                    if (manual)
                    message = if (release == null) "暂无正式发布版本" else "当前已是最新版本"
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: AppUpdates.MissingManifest) {
                if (manual) message = "最新发布缺少更新清单"
            } catch (_: Exception) {
                if (manual) message = "无法检查更新，请稍后重试"
            } finally {
                checkingUpdate = false
            }
        }
    }

    private fun downloadUpdate(update: AppUpdates.Release, useProxy: Boolean) {
        try {
            val url = if (useProxy) "https://v6.gh-proxy.org/${update.apkUrl}" else update.apkUrl
            val fileName = update.fileName
            val directory = android.os.Environment.DIRECTORY_DOWNLOADS
            val request = android.app.DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (Build.VERSION.SDK_INT >= 29) {
                request.setDestinationInExternalPublicDir(directory, fileName)
            } else {
                request.setDestinationInExternalFilesDir(this, directory, fileName)
            }
            getSystemService(android.app.DownloadManager::class.java).enqueue(request)
            message = "已开始下载"
            availableUpdate = null
        } catch (_: RuntimeException) {
            message = "无法启动系统下载"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        embedIcon = storage.getBoolean("embedIcon", false)
        shizukuEnabled = storage.getBoolean("shizukuMode", true)
        if (savedInstanceState == null) {
            storage.edit().remove("permissionSelection").apply()
        }
        systemUninstallIds = savedInstanceState?.getStringArrayList("systemUninstallIds").orEmpty()
        systemUninstallIndex = savedInstanceState?.getInt("systemUninstallIndex") ?: 0
        busy = storage.contains("permissionSelection") || systemUninstallIds.isNotEmpty()
        if (floatingSearch) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        } else {
            val lightBars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK)
            enableEdgeToEdge(statusBarStyle = lightBars, navigationBarStyle = lightBars)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // 让三键导航也直接显示页面背景，去掉系统附加的半透明底色。
                window.isNavigationBarContrastEnforced = false
            }
        }
        setContent { APKTheme(darkTheme = false) { Home() } }
        if (!floatingSearch) {
            Shizuku.addBinderReceivedListenerSticky(shizukuReceived)
            Shizuku.addBinderDeadListener(shizukuDead)
            Shizuku.addRequestPermissionResultListener(shizukuPermission)
        }
        if (!floatingSearch) checkForUpdate(manual = false)
        if (!floatingSearch && savedInstanceState == null && Settings.canDrawOverlays(this)) {
            startFloatingButton(showMessage = false)
        }
    }

    override fun onResume() {
        super.onResume()
        rootGranted = storage.getBoolean("rootMode", false)
        embedIcon = storage.getBoolean("embedIcon", false)
        shizukuEnabled = storage.getBoolean("shizukuMode", true)
        refreshShizukuStatus()
        refresh()
    }

    override fun onDestroy() {
        if (!floatingSearch) {
            Shizuku.removeBinderReceivedListener(shizukuReceived)
            Shizuku.removeBinderDeadListener(shizukuDead)
            Shizuku.removeRequestPermissionResultListener(shizukuPermission)
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList("systemUninstallIds", ArrayList(systemUninstallIds))
        outState.putInt("systemUninstallIndex", systemUninstallIndex)
    }

    private fun refresh() {
        records = storage.all.filterKeys { it.startsWith("record:") }.values.map { value ->
            val json = JSONObject(value as String)
            Record(CatalogApp(json.getString("id"), json.getString("name"), json.optString("icon"), json.optString("versionName")), json.getLong("date"))
        }.sortedByDescending { it.date }
        if (!storage.contains("searchHistory")) {
            saveHistory(records.map { it.app.name })
        } else {
            val saved = org.json.JSONArray(storage.getString("searchHistory", "[]"))
            history = List(saved.length()) { saved.getString(it) }
        }
        val pending = storage.getString("pending", null)?.let(::JSONObject)
        if (pending != null && confirmPending(pending)) {
            refresh()
            return
        }
        revision++
    }

    private fun saveHistory(names: List<String>) {
        history = names.distinct().take(20)
        storage.edit().putString("searchHistory", org.json.JSONArray(history).toString()).apply()
    }

    private fun confirmPending(pending: JSONObject): Boolean {
        val id = pending.getString("id")
        if (!isShellInstalled(id, Signature(pending.getString("certificate")))) return false
        val record = JSONObject().put("id", id).put("name", pending.getString("name"))
            .put("date", System.currentTimeMillis()).put("icon", pending.optString("icon")).put("versionName", pending.optString("versionName"))
        val saved = if (storage.contains("searchHistory")) history else records.map { it.app.name }
        saveHistory(listOf(record.getString("name")) + saved)
        storage.edit().putString("record:$id", record.toString()).apply()
        storage.edit().remove("pending").apply()
        return true
    }

    @Suppress("DEPRECATION")
    private fun isShellInstalled(id: String, certificate: Signature): Boolean = try {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val info = packageManager.getPackageInfo(id, flags)
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners
            else info.signatures
        signers?.singleOrNull() == certificate
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun installed(id: String): Boolean = try {
        packageManager.getPackageInfo(id, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun install(app: CatalogApp) {
        if (installed(app.id)) {
            busy = false
            refresh()
            return
        }
        busy = true
        val data = JSONObject().put("id", app.id).put("name", app.name).put("icon", app.iconUrl).put("versionName", app.versionName)
        refreshShizukuStatus()
        val mode = packageOperationMode()
        val includeIcon = embedIcon
        if (mode == PackageOperationMode.System && Build.VERSION.SDK_INT >= 26 &&
            !packageManager.canRequestPackageInstalls()
        ) {
            storage.edit().putString("permissionSelection", data.toString()).apply()
            try {
                permissionScreen.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri(packageName)))
            } catch (_: Exception) {
                storage.edit().remove("permissionSelection").apply()
                busy = false
                message = "无法打开未知应用安装设置"
            }
            return
        }
        lifecycleScope.launch {
            var generated: File? = null
            try {
                val (apk, certificate) = withContext(Dispatchers.IO) {
                    val key = ShellApk.signingKey(this@MainActivity)
                    val icon = if (includeIcon && app.iconUrl.isNotBlank()) fetchIcon(app.iconUrl) else null
                    ShellApk.create(this@MainActivity, app, key, icon) to Signature(key.certificate.encoded)
                }
                generated = apk

                data.put("certificate", certificate.toCharsString())
                check(storage.edit().putString("pending", data.toString()).commit())
                if (mode != PackageOperationMode.System) {
                    if (mode == PackageOperationMode.Root) {
                        withContext(Dispatchers.IO) { RootPackages.install(apk) }
                    } else {
                        withShizukuPackages(this@MainActivity) { service ->
                            withContext(Dispatchers.IO) {
                                ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY).use {
                                    service.install(it)
                                }
                            }
                        }
                    }
                    apk.delete()
                    refresh()
                    busy = false
                    message = "安装成功"
                    return@launch
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.apks", apk)
                installer.launch(Intent(Intent.ACTION_INSTALL_PACKAGE)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .apply { clipData = android.content.ClipData.newRawUri("APK", uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(Intent.EXTRA_RETURN_RESULT, true))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                android.util.Log.e("ShellApk", "Could not generate or install shell", exception)
                storage.edit().remove("pending").apply()
                generated?.delete()
                busy = false
                message = "无法生成或启动安装：${exception.localizedMessage ?: "未知错误"}"
            }
        }
    }

    private fun packageUri(id: String): Uri = Uri.fromParts("package", id, null)

    private fun open(app: CatalogApp) {
        try {
            val intent = packageManager.getLaunchIntentForPackage(app.id)
            if (intent == null) message = "该应用没有可打开的界面" else startActivity(intent)
        } catch (_: Exception) {
            message = "无法打开应用"
        }
    }

    private fun uninstall(app: CatalogApp) {
        refreshShizukuStatus()
        val mode = packageOperationMode()
        if (mode != PackageOperationMode.System) {
            uninstallTarget = app to mode
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_DELETE, packageUri(app.id)))
        } catch (_: Exception) {
            message = "无法打开系统卸载界面"
        }
    }

    private fun packageOperationMode(): PackageOperationMode = when {
        storage.getBoolean("rootMode", false) -> PackageOperationMode.Root
        shizukuActive -> PackageOperationMode.Shizuku
        else -> PackageOperationMode.System
    }

    private fun uninstallSelected(apps: List<CatalogApp>, mode: PackageOperationMode) {
        if (busy) return
        val ids = apps.map { it.id }.filter { it != packageName && installed(it) }
        if (ids.isEmpty()) {
            refresh()
            message = "所选应用已卸载"
            return
        }
        busy = true
        if (mode != PackageOperationMode.System) {
            lifecycleScope.launch {
                try {
                    if (mode == PackageOperationMode.Root) {
                        uninstallInBackground(ids, RootPackages::uninstall)
                    } else {
                        withShizukuPackages(this@MainActivity) { service ->
                            uninstallInBackground(ids, service::uninstall)
                        }
                    }
                    showBatchUninstallResult(ids)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    android.util.Log.w("MainActivity", "批量卸载失败", exception)
                    refreshShizukuStatus()
                    message = "无法使用 Shizuku 批量卸载，请检查服务和授权"
                } finally {
                    busy = false
                    refresh()
                }
            }
        } else {
            systemUninstallIds = ids
            systemUninstallIndex = 0
            launchNextSystemUninstall()
        }
    }

    private suspend fun uninstallInBackground(ids: List<String>, uninstall: (String) -> Unit) {
        for (id in ids) {
            try {
                withContext(Dispatchers.IO) { uninstall(id) }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                android.util.Log.w("MainActivity", "卸载失败：$id", exception)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun launchNextSystemUninstall() {
        // 等待当前系统卸载界面返回后，再处理下一项。
        while (systemUninstallIndex < systemUninstallIds.size) {
            val id = systemUninstallIds[systemUninstallIndex]
            if (installed(id)) {
                try {
                    systemUninstaller.launch(Intent(Intent.ACTION_UNINSTALL_PACKAGE, packageUri(id))
                        .putExtra(Intent.EXTRA_RETURN_RESULT, true))
                    return
                } catch (exception: Exception) {
                    android.util.Log.w("MainActivity", "无法打开系统卸载界面：$id", exception)
                }
            }
            systemUninstallIndex++
        }
        showBatchUninstallResult(systemUninstallIds)
        systemUninstallIds = emptyList()
        systemUninstallIndex = 0
        busy = false
        refresh()
    }

    private fun showBatchUninstallResult(ids: List<String>) {
        val remaining = ids.count(::installed)
        message = "已卸载 ${ids.size - remaining} 个应用" +
            if (remaining > 0) "，$remaining 个应用未卸载" else ""
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Home() {
        var showSettings by rememberSaveable { mutableStateOf(false) }
        var selectedTab by rememberSaveable { mutableIntStateOf(0) }
        val tab = if (floatingSearch) 0 else selectedTab
        val searchFocus = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(Unit) {
            if (tab == 0) {
                searchFocus.requestFocus()
                keyboard?.show()
            }
        }
        var query by rememberSaveable { mutableStateOf("") }
        var retry by remember { mutableIntStateOf(0) }
        var results by remember { mutableStateOf(emptyList<CatalogApp>()) }
        var status by remember { mutableStateOf(SearchStatus.Idle) }
        LaunchedEffect(message) {
            val text = message ?: return@LaunchedEffect
            android.widget.Toast.makeText(this@MainActivity, text, android.widget.Toast.LENGTH_SHORT).show()
            message = null
        }
        LaunchedEffect(query.trim(), retry) {
            val keyword = query.trim()
            results = emptyList()
            status = if (keyword.isEmpty()) SearchStatus.Idle else SearchStatus.Loading
            if (keyword.isNotEmpty()) {
                delay(350)
                try {
                    results = withContext(Dispatchers.IO) { catalog.search(keyword) }
                    status = SearchStatus.Ready
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Exception) {
                    status = SearchStatus.Error
                }
            }
        }
        val recordList = records
        val installedIds = remember(results, recordList, revision) {
            (results + recordList.map { it.app }).map { it.id }.distinct().filter(::installed).toSet()
        }
        val selectableIds = remember(recordList, installedIds) {
            recordList.map { it.app.id }.filter { it != packageName && it in installedIds }.toSet()
        }
        var selectedIds by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
        val selected = selectedIds.intersect(selectableIds)
        LaunchedEffect(selectableIds) {
            if (selectedIds.size != selected.size) selectedIds = ArrayList(selected)
        }
        var recordToDelete by remember { mutableStateOf<Record?>(null) }
        recordToDelete?.let { record ->
            AlertDialog(
                onDismissRequest = { recordToDelete = null },
                title = { Text("删除安装记录") },
                text = { Text("确定从列表删除「${record.app.name}」的安装记录？") },
                dismissButton = {
                    TextButton(onClick = { recordToDelete = null }) { Text("取消") }
                },
                confirmButton = {
                    TextButton(onClick = {
                        storage.edit().remove("record:${record.app.id}").apply()
                        selectedIds = ArrayList(selectedIds - record.app.id)
                        recordToDelete = null
                        refresh()
                    }) { Text("删除") }
                }
            )
        }
        var batchUninstallTargets by remember { mutableStateOf(emptyList<CatalogApp>()) }
        val batchUninstallMode = packageOperationMode()
        if (batchUninstallTargets.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { batchUninstallTargets = emptyList() },
                title = { Text("确认批量卸载") },
                text = {
                    Column {
                        Text("确定卸载选中的 ${batchUninstallTargets.size} 个应用？")
                        when (batchUninstallMode) {
                            PackageOperationMode.Root -> Unit
                            PackageOperationMode.Shizuku -> Text("将通过 Shizuku 一键卸载。")
                            PackageOperationMode.System -> Text("系统会逐个要求确认卸载。")
                        }
                        LazyColumn(Modifier.heightIn(max = 180.dp).padding(top = 8.dp)) {
                            items(batchUninstallTargets, key = { it.id }) { app ->
                                Text(app.name, modifier = Modifier.padding(vertical = 4.dp))
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { batchUninstallTargets = emptyList() }) { Text("取消") }
                },
                confirmButton = {
                    TextButton(enabled = !busy, onClick = {
                        val targets = batchUninstallTargets
                        batchUninstallTargets = emptyList()
                        uninstallSelected(targets, batchUninstallMode)
                    }) { Text("卸载") }
                }
            )
        }
        uninstallTarget?.let { (app, mode) ->
            AlertDialog(
                onDismissRequest = { uninstallTarget = null },
                title = { Text("确认卸载") },
                text = {
                    Text("名称：${app.name}\n包名：${app.id}")
                },
                dismissButton = { TextButton(onClick = { uninstallTarget = null }) { Text("取消") } },
                confirmButton = {
                    TextButton(onClick = {
                        uninstallTarget = null
                        busy = true
                        lifecycleScope.launch {
                            try {
                                if (mode == PackageOperationMode.Root) {
                                    withContext(Dispatchers.IO) { RootPackages.uninstall(app.id) }
                                } else {
                                    withShizukuPackages(this@MainActivity) { service ->
                                        withContext(Dispatchers.IO) { service.uninstall(app.id) }
                                    }
                                }
                                message = "卸载成功"
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                message = "卸载失败：${exception.localizedMessage}"
                            } finally {
                                busy = false
                                refresh()
                            }
                        }
                    }) { Text("卸载") }
                }
            )
        }

        availableUpdate?.let { update ->
            var useProxy by rememberSaveable(update.apkUrl) { mutableStateOf(true) }
            AlertDialog(
                onDismissRequest = { availableUpdate = null },
                title = { Text("发现新版本") },
                text = {
                    val notes = update.notes.ifBlank { "--" }
                    Column {
                        val version = update.versionName.takeIf { it.isNotBlank() }?.let { "V$it" } ?: "--"
                        Text("版本 $version")
                        val size = update.size?.let { android.text.format.Formatter.formatFileSize(this@MainActivity, it) } ?: "--"
                        Text("大小 $size", Modifier.padding(bottom = 8.dp))
                        Text(notes, Modifier.heightIn(max = 280.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState()))
                    }
                },
                confirmButton = {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(value = useProxy, role = Role.Checkbox,
                                    onValueChange = { useProxy = it }),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                                Checkbox(checked = useProxy, onCheckedChange = null)
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("使用GitHub代理链接下载")
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { availableUpdate = null }) { Text("取消") }
                            Spacer(Modifier.width(8.dp))
                            TextButton(onClick = { downloadUpdate(update, useProxy) }) { Text("更新") }
                        }
                    }
                }
            )
        }

        if (showSettings && !floatingSearch && availableUpdate == null) {
            AlertDialog(
                onDismissRequest = { showSettings = false },
                title = { Text("设置") },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Root权限一键安装与卸载", Modifier.weight(1f))
                            Switch(
                                checked = rootGranted,
                                enabled = !requestingRoot,
                                onCheckedChange = { enabled ->
                                    if (enabled) enableRootMode() else setRootMode(false)
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Shizuku权限一键安装与卸载", Modifier.weight(1f))
                            Switch(
                                checked = shizukuActive,
                                onCheckedChange = { enabled ->
                                    if (enabled) requestShizukuPermission() else setShizukuMode(false)
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("空壳APP嵌入图标", Modifier.weight(1f))
                            Switch(checked = embedIcon, onCheckedChange = { checked ->
                                embedIcon = checked
                                storage.edit().putBoolean("embedIcon", checked).apply()
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("悬浮窗", Modifier.weight(1f))
                            Switch(checked = FloatingSearchService.isShowing, onCheckedChange = { checked ->
                                if (checked) {
                                    enableFloatingButton()
                                } else {
                                    stopService(Intent(this@MainActivity, FloatingSearchService::class.java))
                                }
                            })
                        }
                        HorizontalDivider()
                        val version = remember {
                            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("当前版本 V$version", Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall)
                            val update = latestUpdate
                            TextButton(
                                onClick = {
                                    if (update == null) checkForUpdate(manual = true)
                                    else availableUpdate = update
                                },
                                enabled = !checkingUpdate,
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Text(when {
                                    checkingUpdate -> "检测中…"
                                    update != null -> update.versionName.takeIf { it.isNotBlank() }?.let { "新版本V$it" } ?: "新版本--"
                                    else -> "检测更新"
                                })
                            }
                        }
                        val sourceUrl = "https://github.com/leizh25/ApkDisguiser"
                        Text("开源地址 $sourceUrl",
                            modifier = Modifier.fillMaxWidth().clickable {
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sourceUrl)))
                                } catch (_: android.content.ActivityNotFoundException) {
                                    message = "无法打开开源地址"
                                }
                            }.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = { TextButton(onClick = { showSettings = false }) { Text("完成") } }
            )
        }
        val pageBackground = MaterialTheme.colorScheme.background
        Scaffold(
            modifier = if (floatingSearch) Modifier.fillMaxWidth().heightIn(min = 250.dp, max = 450.dp) else Modifier,
            containerColor = pageBackground,
            topBar = {
                TopAppBar(
                    title = { Text(if (floatingSearch) "搜索应用" else "APK 伪装器") },
                    expandedHeight = if (floatingSearch) TopAppBarDefaults.TopAppBarExpandedHeight else 52.dp,
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = pageBackground),
                    actions = {
                        if (floatingSearch) {
                            TextButton(onClick = { finish() }) { Text("关闭") }
                        } else {
                            TextButton(onClick = { keyboard?.hide(); showSettings = true }) { Text("设置") }
                        }
                    }
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                if (!floatingSearch) PrimaryTabRow(selectedTabIndex = tab, containerColor = pageBackground) {
                    Tab(tab == 0, { selectedTab = 0 }, text = { Text("搜索应用") })
                    Tab(tab == 1, { selectedTab = 1 }, text = { Text("安装记录") })
                }
                if (tab == 0) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().padding(16.dp).focusRequester(searchFocus),
                        label = { Text("搜索应用名称") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("清除") } }
                    )
                }
                if (tab == 0 && !floatingSearch && results.isEmpty() && history.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("安装历史", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = { saveHistory(emptyList()) }) { Text("清除安装历史") }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        history.forEach { name ->
                            Text(
                                text = name,
                                modifier = Modifier.widthIn(max = 220.dp)
                                    .clickable { query = name }
                                    .padding(vertical = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                if (busy || tab == 0 && status == SearchStatus.Loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (tab == 1 && recordList.isNotEmpty()) {
                    val allSelected = selectableIds.isNotEmpty() && selected.size == selectableIds.size
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = !busy && selectableIds.isNotEmpty(),
                            onClick = { selectedIds = if (allSelected) arrayListOf() else ArrayList(selectableIds) }
                        ) { Text(if (allSelected) "取消全选" else "全选") }
                        Text("已选 ${selected.size} 项", Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge)
                        UninstallButton(
                            enabled = !busy && selected.isNotEmpty(),
                            onClick = {
                                batchUninstallTargets = recordList.map { it.app }.filter { it.id in selected }
                            },
                            label = "卸载已勾选",
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier
                        )
                    }
                }
                if (tab == 0 && results.isNotEmpty() || tab == 1 && recordList.isNotEmpty()) {
                    LazyColumn(
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        if (tab == 0) {
                            items(results, key = { it.id }) { app ->
                                AppRow(app, app.id in installedIds)
                            }
                        } else {
                            items(recordList, key = { it.app.id }) { record ->
                                val id = record.app.id
                                AppRow(
                                    app = record.app,
                                    installed = id in installedIds,
                                    installedAt = record.date,
                                    selected = id in selected,
                                    onSelect = { checked ->
                                        selectedIds = ArrayList(if (checked) selected + id else selected - id)
                                    },
                                    onDeleteRecord = { recordToDelete = record }
                                )
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Text(when {
                            tab == 1 -> "暂无安装记录"
                            status == SearchStatus.Loading -> "正在搜索…"
                            status == SearchStatus.Error -> "搜索失败，请重试"
                            status == SearchStatus.Ready -> "没有找到匹配的应用"
                            else -> "输入关键字搜索应用"
                        }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (tab == 0 && status == SearchStatus.Error) {
                            TextButton(onClick = { retry++ }) { Text("重试") }
                        }
                    }
                }
            }
        }
    }

    private val icons = LruCache<String, Bitmap>(64)

    private fun fetchIcon(rawUrl: String): Bitmap? {
        icons.get(rawUrl)?.let { return it }
        return runCatching {
            val url = URL(rawUrl.replaceFirst("http://", "https://"))
            if (url.protocol != "https" || url.host != "pp.myapp.com") return null
            val connection = url.openConnection() as javax.net.ssl.HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 4000
                connection.readTimeout = 4000
                val data = connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (output.size() <= 512 * 1024) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                if (data.size > 512 * 1024) return null
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, options)
                if (options.outWidth !in 1..1024 || options.outHeight !in 1..1024) return null
                options.inJustDecodeBounds = false
                options.inSampleSize = (maxOf(options.outWidth, options.outHeight) / 128).coerceAtLeast(1)
                BitmapFactory.decodeByteArray(data, 0, data.size, options)?.also { icons.put(rawUrl, it) }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    @Composable
    private fun UninstallButton(
        enabled: Boolean,
        onClick: () -> Unit,
        label: String = "卸载",
        colors: ButtonColors = ButtonDefaults.textButtonColors(),
        modifier: Modifier = Modifier.width(52.dp)
    ) {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
            colors = colors,
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) { Text(label) }
    }

    @Composable
    private fun AppRow(
        app: CatalogApp,
        installed: Boolean,
        installedAt: Long? = null,
        selected: Boolean = false,
        onSelect: ((Boolean) -> Unit)? = null,
        onDeleteRecord: (() -> Unit)? = null
    ) {
        val bitmap by produceState<Bitmap?>(null, app.iconUrl) {
            value = null
            if (app.iconUrl.isNotBlank()) value = withContext(Dispatchers.IO) { fetchIcon(app.iconUrl) }
        }
        val shape = RoundedCornerShape(10.dp)
        val deleteRecord by rememberUpdatedState(onDeleteRecord)
        val recordActions = if (onDeleteRecord != null && !busy) {
            val interactionSource = remember { MutableInteractionSource() }
            Modifier.indication(interactionSource, ripple()).pointerInput(app.id, interactionSource) {
                detectTapGestures(
                    onPress = { position ->
                        val press = PressInteraction.Press(position)
                        interactionSource.emit(press)
                        var released = false
                        try {
                            released = tryAwaitRelease()
                        } finally {
                            interactionSource.tryEmit(
                                if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press)
                            )
                        }
                    },
                    onLongPress = { deleteRecord?.invoke() }
                )
            }.semantics {
                customActions = listOf(CustomAccessibilityAction("删除安装记录") {
                    onDeleteRecord()
                    true
                })
            }
        } else {
            Modifier
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).then(recordActions)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val iconSelection = if (onSelect != null && installed && app.id != packageName) {
                Modifier.combinedClickable(
                    enabled = !busy,
                    role = Role.Checkbox,
                    onClickLabel = if (selected) "取消勾选" else "勾选",
                    onLongClickLabel = "删除安装记录",
                    onLongClick = onDeleteRecord,
                    onClick = { onSelect(!selected) }
                ).semantics {
                    contentDescription = app.name
                    toggleableState = if (selected) ToggleableState.On else ToggleableState.Off
                }
            } else {
                Modifier
            }
            Box(
                Modifier.size(if (onSelect != null) 48.dp else 36.dp).then(iconSelection),
                contentAlignment = Alignment.Center
            ) {
                val icon = bitmap
                if (icon != null) {
                    Image(icon.asImageBitmap(), contentDescription = null, Modifier.size(36.dp).clip(shape))
                } else {
                    Surface(Modifier.size(36.dp), shape = shape, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(app.name.take(1), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                if (onSelect != null && installed && app.id != packageName) {
                    Box(Modifier.align(Alignment.TopEnd).size(24.dp), contentAlignment = Alignment.Center) {
                        val colors = MaterialTheme.colorScheme
                        val accent = if (busy) colors.outline else colors.primary
                        Canvas(Modifier.size(16.dp)) {
                            drawCircle(if (selected) accent else colors.surface)
                            if (selected) {
                                val joint = Offset(size.width * 0.43f, size.height * 0.65f)
                                val checkColor = if (busy) colors.surface else colors.onPrimary
                                drawLine(checkColor, Offset(size.width * 0.27f, size.height * 0.49f),
                                    joint, strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
                                drawLine(checkColor, joint, Offset(size.width * 0.74f, size.height * 0.34f),
                                    strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
                            } else {
                                val strokeWidth = 1.5.dp.toPx()
                                drawCircle(accent, radius = size.minDimension / 2 - strokeWidth / 2,
                                    style = Stroke(strokeWidth))
                            }
                        }
                    }
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(app.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall)
                Text(app.id, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (installedAt != null) {
                    val time = remember(installedAt) {
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(installedAt))
                    }
                    Text("${if (installed) "已安装" else "已卸载"} · $time",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (installed) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val buttonPadding = PaddingValues(horizontal = 8.dp)
            if (installed) {
                FilledTonalButton(onClick = { open(app) }, enabled = !busy,
                    modifier = Modifier.width(56.dp), contentPadding = buttonPadding) { Text("打开") }
                if (app.id != packageName) {
                    UninstallButton(onClick = { uninstall(app) }, enabled = !busy)
                }
            } else if (installedAt == null) {
                FilledTonalButton(onClick = { install(app) }, enabled = !busy,
                    modifier = Modifier.width(56.dp), contentPadding = buttonPadding) { Text("安装") }
            }
        }
        HorizontalDivider(Modifier.padding(start = if (onSelect != null) 70.dp else 58.dp, end = 12.dp))
    }

    private data class Record(val app: CatalogApp, val date: Long)
    private enum class ShizukuStatus { Unavailable, NeedsPermission, Authorized }
    private enum class PackageOperationMode { Root, Shizuku, System }
    private enum class SearchStatus { Idle, Loading, Ready, Error }
}
