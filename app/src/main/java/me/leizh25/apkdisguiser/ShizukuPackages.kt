package me.leizh25.apkdisguiser

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.system.exitProcess

// Shizuku 通过类名创建此 Binder，运行在已授权的 shell 或 Root 进程中。
class ShizukuPackages : IShizukuPackages.Stub() {
    override fun install(apk: ParcelFileDescriptor) {
        val userId = Binder.getCallingUid() / 100000
        ParcelFileDescriptor.AutoCloseInputStream(apk).use { input ->
            val size = apk.statSize
            require(size > 0) { "无法读取 APK 文件大小" }
            RootPackages.installAsShell(input, size, userId)
        }
    }

    override fun uninstall(packageName: String) {
        val userId = Binder.getCallingUid() / 100000
        RootPackages.uninstallAsShell(packageName, userId)
    }

    override fun destroy() {
        exitProcess(0)
    }
}

private val serviceLock = Mutex()

internal suspend fun withShizukuPackages(
    context: Context,
    operation: suspend (IShizukuPackages) -> Unit
) = serviceLock.withLock {
    val service = CompletableDeferred<IShizukuPackages>()
    val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuPackages::class.java))
        .processNameSuffix("packages")
        .daemon(false)
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete(IShizukuPackages.Stub.asInterface(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service.completeExceptionally(IllegalStateException("Shizuku 服务已断开"))
        }
    }
    Shizuku.bindUserService(args, connection)
    try {
        val packages = withTimeoutOrNull(15_000) { service.await() }
        checkNotNull(packages) { "连接 Shizuku 服务超时" }
        operation(packages)
    } finally {
        runCatching { Shizuku.unbindUserService(args, connection, true) }
            .onFailure { Log.w("ShizukuPackages", "停止 Shizuku 应用管理服务失败", it) }
    }
}
