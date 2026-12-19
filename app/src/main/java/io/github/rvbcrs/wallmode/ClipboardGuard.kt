package io.github.rvbcrs.wallmode

import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.RemoteException
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Some Android 6 photo-frame firmwares (verified on the Denver PFF-1082) ship a system
 * ClipboardService whose hasPrimaryClip()/getPrimaryClip() always throw a NullPointerException
 * from inside system_server (its KeyguardManager has no TrustManager). Every text field that
 * shows a cut/copy/paste menu then crashes the app. When that failure is detected, the
 * process-wide clipboard binder is wrapped so such calls report an empty clipboard instead.
 */
internal object ClipboardGuard {
    private const val TAG = "WallModeClipboard"
    @Volatile private var checked = false

    fun installIfBroken(context: Context) {
        if (checked || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return
        synchronized(this) {
            if (checked) return
            checked = true
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val broken = runCatching { clipboard.hasPrimaryClip() }.isFailure
            if (!broken) return
            runCatching {
                val field = ClipboardManager::class.java.getDeclaredField("sService").apply { isAccessible = true }
                // Populate the static cache first; afterwards replace it with the guarded proxy.
                ClipboardManager::class.java.getDeclaredMethod("getService").apply { isAccessible = true }.invoke(null)
                val service = field.get(null) ?: error("Clipboard service unavailable")
                val iface = Class.forName("android.content.IClipboard")
                field.set(null, guardedProxy(iface, service))
                Log.w(TAG, "System clipboard is broken on this firmware; paste is disabled to prevent crashes")
            }.onFailure { Log.w(TAG, "Could not guard the broken system clipboard", it) }
        }
    }

    /**
     * Forwards every call to [delegate]; a runtime failure inside the call (not a declared
     * RemoteException) returns the type's empty value instead of crashing the caller.
     */
    internal fun guardedProxy(iface: Class<*>, delegate: Any): Any =
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                val cause = e.targetException
                if (cause is RemoteException || cause !is RuntimeException) throw cause
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        }
}
