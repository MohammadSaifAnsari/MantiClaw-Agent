package com.manticlaw.app.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Adds a labeled coordinate grid overlay to screenshots before sending to the VLM.
 * Inspired by MobileRun's resize_model_screenshot_with_grid().
 *
 * Helps the VLM refer to screen regions precisely using grid labels.
 * Grid: columns A–J (left→right), rows 1–10 (top→bottom).
 * The grid is semi-transparent so it doesn't obscure app content.
 */
object GridOverlay {

    private val COLUMN_LABELS = ('A'..'J').map { it.toString() }
    private const val GRID_ALPHA = 40   // 0-255, ~16% opacity for grid lines
    private const val LABEL_ALPHA = 180 // labels more visible

    /**
     * Applies the coordinate grid to a bitmap and returns a new annotated bitmap.
     *
     * @param source Source screenshot bitmap
     * @param columns Number of columns (default 10, labels A-J)
     * @param rows Number of rows (default 10, labels 1-10)
     * @return New bitmap with grid overlay applied
     */
    fun apply(source: Bitmap, columns: Int = 10, rows: Int = 10): Bitmap {
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)
        val w = result.width.toFloat()
        val h = result.height.toFloat()
        val cellW = w / columns
        val cellH = h / rows

        // Grid line paint
        val linePaint = Paint().apply {
            color = Color.argb(GRID_ALPHA, 255, 255, 255)
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
            isAntiAlias = true
        }

        // Label paint
        val labelPaint = Paint().apply {
            color = Color.argb(LABEL_ALPHA, 255, 255, 0) // yellow, easy to see
            textSize = minOf(cellW, cellH) * 0.18f
            typeface = Typeface.MONOSPACE
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        // Draw vertical lines
        for (col in 1 until columns) {
            val x = col * cellW
            canvas.drawLine(x, 0f, x, h, linePaint)
        }

        // Draw horizontal lines
        for (row in 1 until rows) {
            val y = row * cellH
            canvas.drawLine(0f, y, w, y, linePaint)
        }

        // Draw cell labels (A1, A2, ... J10)
        for (col in 0 until minOf(columns, COLUMN_LABELS.size)) {
            for (row in 0 until rows) {
                val label = "${COLUMN_LABELS[col]}${row + 1}"
                val x = col * cellW + 4f
                val y = row * cellH + labelPaint.textSize + 2f
                canvas.drawText(label, x, y, labelPaint)
            }
        }

        return result
    }

    /**
     * Converts a grid reference (e.g., "C4") to pixel coordinates at the center of that cell.
     * Returns null if the reference is invalid.
     */
    fun gridToPixel(
        gridRef: String,
        screenWidth: Int,
        screenHeight: Int,
        columns: Int = 10,
        rows: Int = 10,
    ): Pair<Int, Int>? {
        if (gridRef.length < 2) return null
        val colChar = gridRef[0].uppercaseChar()
        val rowStr = gridRef.substring(1)
        val colIdx = COLUMN_LABELS.indexOf(colChar.toString())
        val rowIdx = rowStr.toIntOrNull()?.let { it - 1 } ?: return null
        if (colIdx < 0 || colIdx >= columns || rowIdx < 0 || rowIdx >= rows) return null
        val cellW = screenWidth.toFloat() / columns
        val cellH = screenHeight.toFloat() / rows
        val x = (colIdx * cellW + cellW / 2).toInt()
        val y = (rowIdx * cellH + cellH / 2).toInt()
        return x to y
    }

    /**
     * Converts pixel coordinates to a grid reference string (e.g., "C4").
     */
    fun pixelToGrid(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        columns: Int = 10,
        rows: Int = 10,
    ): String {
        val cellW = screenWidth.toFloat() / columns
        val cellH = screenHeight.toFloat() / rows
        val col = minOf((x / cellW).toInt(), columns - 1)
        val row = minOf((y / cellH).toInt(), rows - 1)
        val colLabel = if (col < COLUMN_LABELS.size) COLUMN_LABELS[col] else col.toString()
        return "$colLabel${row + 1}"
    }

    /**
     * Set-of-Marks (SoM) element representation.
     */
    data class SomElement(
        val id: Int,
        val label: String,
        val bounds: android.graphics.Rect,
        val center: android.graphics.Point,
        val isInteractable: Boolean = true,
    )

    /**
     * Applies Set-of-Marks numbered bounding boxes and tags over detected interactable UI elements.
     * Returns the annotated bitmap and a markdown-ready text prompt listing element tags and labels.
     */
    fun applyWithElements(
        source: Bitmap,
        elements: List<SomElement>,
    ): Pair<Bitmap, String> {
        if (elements.isEmpty()) {
            return apply(source) to ""
        }

        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)

        val boxPaint = Paint().apply {
            color = Color.argb(180, 0, 230, 118) // bright green/cyan
            strokeWidth = 3f
            style = Paint.Style.STROKE
            isAntiAlias = true
        }

        val bgPaint = Paint().apply {
            color = Color.argb(220, 20, 20, 20) // dark badge background
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        val textPaint = Paint().apply {
            color = Color.WHITE
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        val promptBuilder = StringBuilder("=== DETECTED SCREEN ELEMENTS (Set-of-Marks) ===\n")

        for (el in elements) {
            // Draw element bounding box
            canvas.drawRect(
                el.bounds.left.toFloat(),
                el.bounds.top.toFloat(),
                el.bounds.right.toFloat(),
                el.bounds.bottom.toFloat(),
                boxPaint
            )

            // Draw ID badge at top-left
            val badgeText = "[${el.id}]"
            val textWidth = textPaint.measureText(badgeText)
            val badgeH = 28f
            val badgeW = textWidth + 8f

            val badgeLeft = el.bounds.left.toFloat()
            val badgeTop = maxOf(0f, el.bounds.top.toFloat() - badgeH)
            canvas.drawRect(badgeLeft, badgeTop, badgeLeft + badgeW, badgeTop + badgeH, bgPaint)
            canvas.drawText(badgeText, badgeLeft + 4f, badgeTop + badgeH - 6f, textPaint)

            promptBuilder.append("  - [${el.id}] \"${el.label}\" at (${el.center.x}, ${el.center.y})\n")
        }

        promptBuilder.append("================================================\n")
        return result to promptBuilder.toString()
    }
}
