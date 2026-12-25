package net.ryuya_dev.arrowsbar

internal enum class VectorSafetyState { HEALTHY, NO_ROOT, RESTARTED, CONTAMINATED, UNKNOWN }

internal data class ServerGeneration(val bootSession: Int, val startCount: Long, val startElapsed: Long) {
    fun encode() = "$bootSession $startCount $startElapsed"

    companion object {
        fun decode(value: String?): ServerGeneration? {
            val fields = value?.split(' ') ?: return null
            if (fields.size != 3) return null
            val session = fields[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val count = fields[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val elapsed = fields[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return ServerGeneration(session, count, elapsed)
        }
    }
}

internal data class VectorDaemon(val bootId: String, val pid: Int, val startTime: Long)

internal data class VectorInspection(
    val state: VectorSafetyState,
    val daemon: VectorDaemon,
    val generation: ServerGeneration,
) {
    val identity: String
        get() = "${daemon.bootId} ${daemon.pid} ${daemon.startTime} ${generation.startCount} ${generation.startElapsed}"

    fun encode() = "${generation.bootSession} $state $identity"

    companion object {
        val bootIdPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun decode(value: String?): VectorInspection? {
            val fields = value?.split(' ') ?: return null
            if (fields.size != 7 || !bootIdPattern.matches(fields[2])) return null
            val state = when (fields[1]) {
                "HEALTHY" -> VectorSafetyState.HEALTHY
                "CONTAMINATED" -> VectorSafetyState.CONTAMINATED
                else -> return null
            }
            val session = fields[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val pid = fields[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val start = fields[4].toLongOrNull()?.takeIf { it > 0 } ?: return null
            val count = fields[5].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val elapsed = fields[6].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return VectorInspection(state, VectorDaemon(fields[2], pid, start), ServerGeneration(session, count, elapsed))
        }
    }
}

/** 同一カーネルでの汚染は、デーモンの交代や再検査で解除しない。 */
internal object VectorSafetyGate {
    fun record(
        previous: VectorInspection?,
        inspected: VectorInspection?,
        bootId: String? = inspected?.daemon?.bootId,
    ): VectorInspection? {
        if (previous?.state != VectorSafetyState.CONTAMINATED) return inspected
        if (bootId == null || previous.daemon.bootId == bootId) return previous
        return inspected
    }

    // M08 は完全再起動直後でも起動回数が 2 になる。初回値を再検査で上書きしない。
    fun baseline(saved: ServerGeneration?, current: ServerGeneration): ServerGeneration =
        saved?.takeIf { it.bootSession == current.bootSession } ?: current

    // ロック解除前後で BOOT_COUNT の反映時期がずれても、同じホストでは実際の起動値で比較する。
    fun sameServer(first: ServerGeneration, current: ServerGeneration): Boolean =
        first.startCount == current.startCount && first.startElapsed == current.startElapsed

    fun state(
        initial: ServerGeneration?,
        current: ServerGeneration?,
        inspection: VectorInspection?,
        daemon: VectorDaemon?,
        rootUnavailable: Boolean = false,
    ): VectorSafetyState {
        if (inspection?.state == VectorSafetyState.CONTAMINATED) return VectorSafetyState.CONTAMINATED
        if (current == null) return VectorSafetyState.UNKNOWN
        if (current.startCount >= 3 || current.startElapsed >= 300_000L ||
            initial != null && initial != current
        ) return VectorSafetyState.RESTARTED
        if (inspection == null && rootUnavailable) return VectorSafetyState.NO_ROOT
        if (inspection?.generation == current && inspection.daemon == daemon) return inspection.state
        return VectorSafetyState.UNKNOWN
    }

    // 検査中・検査自体の異常と、su 未許可を区別する。形式不正の応答は許可しない。
    fun isReadableReport(value: String?, session: Int): Boolean {
        if (value == null || VectorInspection.decode(value) != null) return true
        val recorded = value.substringBefore(' ').toIntOrNull()?.takeIf { it >= 0 } ?: return false
        return value == "$recorded NO_ROOT" || value == "$recorded UNKNOWN" && recorded != session
    }

    fun allowsHotReload(
        initial: ServerGeneration?,
        current: ServerGeneration?,
        inspection: VectorInspection?,
        daemon: VectorDaemon?,
        tripped: Boolean,
    ): Boolean {
        if (tripped || initial == null || current == null) return false
        return when (state(initial, current, inspection, daemon)) {
            VectorSafetyState.HEALTHY -> true
            // 非 root ホストで開始時刻が読めなくても、世代が一致し矛盾がなければ更新できる。
            VectorSafetyState.UNKNOWN -> inspection == null ||
                inspection.state == VectorSafetyState.HEALTHY && inspection.generation == current && daemon == null
            else -> false
        }
    }

    fun allowsGuardReset(state: VectorSafetyState) =
        state == VectorSafetyState.HEALTHY || state == VectorSafetyState.NO_ROOT

    fun allowsHostRestart(state: VectorSafetyState) = state == VectorSafetyState.HEALTHY
}
