package net.ryuya_dev.arrowsbar

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.lang.ref.WeakReference

/** 受信処理と退役を直列化し、退役後のメインスレッドへの再投稿を防ぐ。 */
internal class MotionRelay<T : Any>(target: T) {
    private val owner = WeakReference(target)

    @Synchronized
    fun dispatch(deliver: (T) -> Unit): Boolean {
        val target = owner.get() ?: return false
        deliver(target)
        return true
    }

    @Synchronized
    fun close() = owner.clear()
}

internal class MotionEndpoint(
    private val launcherUid: Int,
    private val relay: MotionRelay<StatusBarMotion>,
) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != IBinder.FIRST_CALL_TRANSACTION || RuntimeHealthGuard.bypassed) return false
        if (launcherUid < 0 || getCallingUid() != launcherUid) throw SecurityException("FjHome required")
        return relay.dispatch { it.receive(data) }
    }
}

/** 別のワーカーから遅れて届く旧世代の登録・解除を拒否する。 */
internal class EndpointRegistry<T : Any> {
    private var generation = 0L
    private var revoked = false
    @Volatile var current: T? = null
        private set

    @Synchronized
    fun removeDead(version: Long, endpoint: T, alive: (T) -> Boolean): Boolean {
        if (version != generation || endpoint !== current || alive(endpoint)) return false
        return update(version, null)
    }

    @Synchronized
    fun update(version: Long, endpoint: T?): Boolean {
        if (version <= 0 || version < generation) return false
        if (version == generation && (revoked || current != null && endpoint != null)) return false
        // プロバイダー再起動直後は、登録が空でもホーム側に古い参照の破棄を促す。
        generation = version
        revoked = endpoint == null
        current = endpoint
        return true
    }
}
