package net.ryuya_dev.arrowsbar

/** メインスレッドで反映済みの入力だけを保持する。保留中の配色やフェードは確定扱いにしない。 */
internal class SettledFrame<Bounds, Element>(
    private val number: Long,
    private val hash: Int,
    private val crop: Bounds,
    private val targets: List<Element>,
    private val generation: Int,
    private val palette: Int,
    private val revision: Int,
    private val rotation: Int,
) {
    fun matches(
        number: Long, hash: Int, crop: Bounds, targets: List<Element>,
        generation: Int, palette: Int, revision: Int, rotation: Int,
    ): Boolean =
        this.number == number && this.hash == hash && this.generation == generation &&
            this.palette == palette && this.revision == revision && this.rotation == rotation &&
            this.crop == crop && this.targets == targets

    companion object {
        fun canReuse(applied: Boolean, fading: Boolean, groupingPending: Boolean) =
            applied && !fading && !groupingPending
    }
}
