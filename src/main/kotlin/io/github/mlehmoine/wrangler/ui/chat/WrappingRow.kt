package io.github.mlehmoine.wrangler.ui.chat

import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JPanel

/**
 * A right-aligned row of controls that wraps onto more rows when it doesn't fit.
 *
 * [FlowLayout] already wraps when laid out narrower than one row, but reports its preferred and minimum
 * size as everything in one row, so a parent sized by them never gives it less. This row asks for at most
 * [availableWidth] (when positive), with the height the wrapped rows need, and has no minimum width.
 * Call [revalidate] when the available width changes.
 */
internal class WrappingRow(
    hgap: Int,
    private val availableWidth: () -> Int,
) : JPanel(FlowLayout(FlowLayout.RIGHT, hgap, 0)) {

    override fun getPreferredSize(): Dimension {
        val oneRow = super.getPreferredSize()
        val available = availableWidth()
        if (isPreferredSizeSet || available <= 0 || oneRow.width <= available) return oneRow
        return Dimension(available, heightFor(available))
    }

    override fun getMinimumSize(): Dimension =
        if (isMinimumSizeSet) super.getMinimumSize() else Dimension(0, super.getMinimumSize().height)

    /** The height [FlowLayout.layoutContainer] uses at [width]: the same row breaks, rows stacked with vgap. */
    private fun heightFor(width: Int): Int {
        val flow = layout as FlowLayout
        val insets = insets
        val maxWidth = width - insets.left - insets.right - flow.hgap * 2
        var height = 0
        var rowWidth = 0
        var rowHeight = 0
        var rows = 0
        for (c in components) {
            if (!c.isVisible) continue
            val d = c.preferredSize
            if (rowWidth == 0 || rowWidth + d.width <= maxWidth) {
                if (rowWidth > 0) rowWidth += flow.hgap
                rowWidth += d.width
                rowHeight = maxOf(rowHeight, d.height)
            } else {
                height += rowHeight
                rows++
                rowWidth = d.width
                rowHeight = d.height
            }
        }
        if (rowWidth > 0) { height += rowHeight; rows++ }
        return insets.top + insets.bottom + height + flow.vgap * (rows + 1)
    }
}
