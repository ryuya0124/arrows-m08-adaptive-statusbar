package net.ryuya_dev.arrowsbar

/** 画素の比較と保存はワーカーに限定し、描画側へは不変の世代番号だけを渡す。 */
internal class FrameBackground {
    private var hash = 0
    private var snapshot = IntArray(0)
    var revision = 0L
        private set

    fun unchanged(pixels: IntArray): Boolean {
        val currentHash = pixels.contentHashCode()
        if (revision != 0L && hash == currentHash && snapshot.contentEquals(pixels)) return true
        if (snapshot.size != pixels.size) snapshot = IntArray(pixels.size)
        pixels.copyInto(snapshot)
        hash = currentHash
        revision++
        return false
    }
}

/** メインスレッドで反映済みの入力だけを保持する。保留中の配色やフェードは確定扱いにしない。 */
internal class SettledFrame<Bounds, Element>(
    private val number: Long,
    private val background: Long,
    private val crop: Bounds,
    private val targets: List<Element>,
    private val generation: Int,
    private val palette: Int,
    private val revision: Int,
    private val rotation: Int,
) {
    fun matches(
        number: Long, background: Long, crop: Bounds, targets: List<Element>,
        generation: Int, palette: Int, revision: Int, rotation: Int,
    ): Boolean =
        this.number == number && this.background == background && this.generation == generation &&
            this.palette == palette && this.revision == revision && this.rotation == rotation &&
            this.crop == crop && this.targets == targets

    companion object {
        fun canReuse(applied: Boolean, fading: Boolean, groupingPending: Boolean) =
            applied && !fading && !groupingPending
    }
}
