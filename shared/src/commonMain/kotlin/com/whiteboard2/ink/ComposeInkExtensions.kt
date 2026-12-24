package com.whiteboard2.ink

import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.ink.geometry.MutableVec
import androidx.ink.geometry.PartitionedMesh

fun PartitionedMesh.toComposePaths(): List<Path> {
    val out = MutableVec()
    return List(getRenderGroupCount()) { g ->
        Path().apply {
            fillType = PathFillType.NonZero
            for (o in 0 until getOutlineCount(g)) {
                val n = getOutlineVertexCount(g, o)
                if (n < 3) continue
                populateOutlinePosition(g, o, 0, out)
                moveTo(out.x, out.y)
                for (v in 1 until n) {
                    populateOutlinePosition(g, o, v, out)
                    lineTo(out.x, out.y)
                }
                close()
            }
        }
    }
}
