package app.particlebook.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.particlebook.android.data.LibraryDatabaseProvider
import app.particlebook.android.data.LibraryRuntime
import app.particlebook.android.ui.ParticleBookApp
import app.particlebook.android.ui.data.ReadingProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import app.particlebook.android.zlib.ZlibClient

/**
 * 系统「打开方式」（ACTION_VIEW）带进来的 URI。
 *
 * [token] 是消费代数：同一份 savedInstanceState 下重建（旋转 / 字体缩放导致的重建）token 不变，
 * 新到达的 VIEW 一定 +1，AppRoot 只认没见过的 token，因而既不会漏开，也不会把同一个 URI 重复导入。
 */
internal data class ViewIntentState(
    val uri: String? = null,
    val token: Long = 0L,
) {
    fun withNewIntent(action: String?, data: String?): ViewIntentState {
        if (action != ACTION_VIEW || data.isNullOrBlank()) return this
        return ViewIntentState(uri = data, token = token + 1L)
    }

    companion object {
        const val ACTION_VIEW = "android.intent.action.VIEW"

        fun fromIntent(action: String?, data: String?): ViewIntentState =
            ViewIntentState().withNewIntent(action, data)
    }
}

/**
 * 重建时的状态选择：正常旋转沿用已消费 token；若保存状态之后又来了一个不同的 VIEW，
 * [Intent] 已是新 URI，必须以它为准并推进 token，否则新文件会被旧 savedInstanceState 吞掉。
 * 抽成纯函数便于 JVM 单测（Activity 本身需要 Robolectric，项目没有）。
 */
internal fun restoreViewIntentState(
    hasSavedState: Boolean,
    savedUri: String?,
    savedToken: Long,
    action: String?,
    data: String?,
): ViewIntentState {
    if (!hasSavedState) return ViewIntentState.fromIntent(action, data)
    val isNewView = action == ViewIntentState.ACTION_VIEW &&
        !data.isNullOrBlank() &&
        data != savedUri
    return if (isNewView) {
        ViewIntentState(uri = data, token = savedToken + 1L)
    } else {
        ViewIntentState(uri = savedUri, token = savedToken)
    }
}

/**
 * Compose + Material 3 唯一门面：书架 / Z-Library / 设置三屏与原生 EPUB/PDF 阅读器都在这里起。
 * 旧 WebView 壳已在 P1 出口轮移除，不再有第二套阅读入口。
 *
 * 同时是系统「打开方式」的落点：VIEW URI 存进 [viewIntentState]，再交给 [ParticleBookApp] 消费。
 */
class MobileActivity : ComponentActivity() {
    private var viewIntentState by mutableStateOf(ViewIntentState())

    override fun onCreate(savedInstanceState: Bundle?) {
        // 性能体检：冷启动 t0 取在 onCreate 最早期（进程已起、但 Activity 刚开始创建）。
        val coldStartBegin = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        // 重建时沿用已消费的 token；保存状态之后到达的新 VIEW 则以当前 intent 为准。
        viewIntentState = restoreViewIntentState(
            hasSavedState = savedInstanceState?.containsKey(KEY_VIEW_TOKEN) == true,
            savedUri = savedInstanceState?.getString(KEY_VIEW_URI),
            savedToken = savedInstanceState?.getLong(KEY_VIEW_TOKEN) ?: 0L,
            action = intent?.action,
            data = intent?.dataString,
        )
        enableEdgeToEdge()
        applyDebugMirrorOverride()
        // 恢复书库必须先于 prewarm 和首帧：books.json/DB 换入后，UI 与随后打开的连接才同源。
        LibraryDatabaseProvider.applyPendingRestoreBeforeStartup(applicationContext)
        setContent {
            ParticleBookApp(
                viewIntentUri = viewIntentState.uri,
                viewIntentToken = viewIntentState.token,
            )
        }
        // P1-b：启动后台线程打开 SQLite，避免数据库建表计入冷启动关键路径。
        LibraryRuntime.prewarm(applicationContext)
        // 首帧绘制回调只跑一次；release 也需要，所以不加 BuildConfig.DEBUG 判断。
        Choreographer.getInstance().postFrameCallback {
            Log.i(
                PERF_TAG,
                "PBPERF|phase=cold_start|ms=" + (SystemClock.elapsedRealtime() - coldStartBegin) +
                    "|extra=first_frame:1",
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 让后续 intent 读取（例如调试镜像 extra）看到最新一份。
        setIntent(intent)
        viewIntentState = viewIntentState.withNewIntent(intent.action, intent.dataString)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 重建（旋转 / 深色模式 / 字体缩放）必须复用同一 token，否则同一个 VIEW URI 会被重复导入。
        outState.putString(KEY_VIEW_URI, viewIntentState.uri)
        outState.putLong(KEY_VIEW_TOKEN, viewIntentState.token)
    }

    override fun onStop() {
        super.onStop()
        progressFlushScope.launch {
            if (!ReadingProgress.flush()) {
                Log.w("PBProgress", "progress flush incomplete; pending writes retained")
            }
        }
    }

    /**
     * DEBUG 专用：允许用 intent extra 固定镜像基址（离线 mock 服务或排查某一个镜像）。
     *
     *     adb shell am start -n app.particlebook/.android.MobileActivity \
     *         --es pb_zlib_mirror http://127.0.0.1:8899
     *
     * release 包忽略该 extra（非 debuggable）。mock 为 http 明文，因此 debug 变体的
     * AndroidManifest 允许 cleartext（src/debug/AndroidManifest.xml），release 不受影响。
     */
    private fun applyDebugMirrorOverride() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        val base = intent?.getStringExtra(EXTRA_ZLIB_MIRROR)?.trim()?.trimEnd('/') ?: return
        if (base.isEmpty()) return
        ZlibClient.get(this).mirror = base
        Log.i("PBZlib", "debug_mirror_override base=$base")
    }

    private companion object {
        // Activity/Compose 销毁不取消停止时的落库屏障；进程退出后随进程回收。
        val progressFlushScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val PERF_TAG = "PBPERF"
        const val EXTRA_ZLIB_MIRROR = "pb_zlib_mirror"
        const val KEY_VIEW_URI = "pb_view_uri"
        const val KEY_VIEW_TOKEN = "pb_view_token"
    }
}
