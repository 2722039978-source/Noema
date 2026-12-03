package dev.noema.office

internal const val SLIDE_WIDTH = 12000
internal const val SLIDE_HEIGHT = 6750
internal const val LAYOUT_NAME_PREFIX = "Noema layout: "

private const val SIDE = 620
private const val BODY_WIDTH = SLIDE_WIDTH - 2 * SIDE
private const val BODY_BOTTOM = 6100
private val milestone = Regex("""(?i)^\s*(?:(?:19|20)\d{2}(?!\d)|阶段\s*[一二三四五六七八九十\d]+|第[一二三四五六七八九十\d]+阶段|phase\s+\d+|Q[1-4]\b)""")
private val timelineTitle = Regex("时间线|里程碑|阶段|路线图|timeline|roadmap", RegexOption.IGNORE_CASE)

internal fun presentationSlide(page: OfficePage, index: Int, palette: OfficePalette, picture: OfficePng? = null): String = buildString {
    val layout = page.layout ?: when {
        picture != null -> SlideLayout.Picture
        index == 0 -> SlideLayout.Cover
        timelineTitle.containsMatchIn(page.title) || page.rows.any { milestone.containsMatchIn(it.first()) } -> SlideLayout.Timeline
        page.rows.any { it.size >= 3 } || (page.rows.size > 8 && page.rows.all { it.size >= 2 }) -> SlideLayout.Table
        else -> SlideLayout.Cards
    }
    val isCover = layout == SlideLayout.Cover
    append("""<p:sld xmlns:p="$PML" xmlns:a="$DRAW" xmlns:r="$REL"><p:cSld name="$LAYOUT_NAME_PREFIX${page.layout?.wireName ?: "auto"}">""")
    append("<p:bg><p:bgPr>").append(solidFill(if (isCover) palette.dark else palette.paper))
    append("<a:effectLst/></p:bgPr></p:bg><p:spTree>").append(groupShape)
    with(SlideXml(this)) {
        if (isCover) {
            cover(page, palette)
        } else {
            text("Title", page.title, SlideBox(SIDE, 455, BODY_WIDTH, 745), 3200, palette.ink, bold = true)
            page.subtitle?.let {
                text("Subtitle", it, SlideBox(SIDE, 1210, BODY_WIDTH, 400), 1550, palette.muted)
            }
            val top = if (page.subtitle == null) 1450 else 1730
            val body = SlideBox(SIDE, top, BODY_WIDTH, BODY_BOTTOM - top)
            when (layout) {
                SlideLayout.Cover -> error("Cover is drawn separately")
                SlideLayout.Cards -> cards(page.rows, body, palette)
                SlideLayout.Timeline -> timeline(page.rows, body, palette)
                SlideLayout.Split -> split(page.rows, body, palette)
                SlideLayout.Table -> table(page.rows, body, palette)
                SlideLayout.Picture -> {
                    val left = body.copy(width = body.width / 2 - 200)
                    val rowHeight = left.height / page.rows.size
                    page.rows.forEachIndexed { row, values ->
                        cells(row, values, left.copy(y = left.y + row * rowHeight, height = rowHeight), minOf(1750, rowHeight * 4), palette.ink)
                    }
                    picture(requireNotNull(picture), requireNotNull(page.image).alt,
                        SlideBox(left.x + left.width + 400, top, left.width, body.height))
                }
            }
        }
        fill("top-accent", SlideBox(0, 0, SLIDE_WIDTH, 46), if (isCover) palette.highlight else palette.accent)
        pageNumber(index + 1, SlideBox(SLIDE_WIDTH - SIDE - 630, 6250, 630, 260), if (isCover) palette.tint else palette.muted)
    }
    append("</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>")
}

private fun SlideXml.cover(page: OfficePage, palette: OfficePalette) {
    fill("cover-panel", SlideBox(9660, 46, 2340, SLIDE_HEIGHT - 46), palette.accent)
    fill("cover-bar", SlideBox(SIDE, 1500, 78, 1410), palette.highlight)
    text("Title", page.title, SlideBox(905, 1375, 8300, 1570), 4650, WHITE, bold = true)
    page.subtitle?.let { subtitle ->
        // At 17 pt a full-width Han character uses roughly 215 slide units. Reserve a little room for wrapping.
        val estimatedWidth = subtitle.sumOf { ch -> if (ch.code >= 0x2e80) 232 else 132 }
        val width = (estimatedWidth + 470).coerceIn(1700, 8150)
        val innerWidth = width - 360
        val lines = ((estimatedWidth + innerWidth - 1) / innerWidth).coerceIn(1, 3)
        val font = minOf(1700, 1700 * lines * innerWidth / estimatedWidth.coerceAtLeast(1))
        val pill = SlideBox(905, 3120, width, 515 + (lines - 1) * 140)
        fill("subtitle-capsule", pill, palette.tint, "roundRect", radius = (pill.height + 1) / 2)
        text("Subtitle", subtitle, SlideBox(pill.x + 180, pill.y + 25, innerWidth, pill.height - 50), font, palette.dark, bold = true)
    }
    fill("cover-divider", SlideBox(905, 4100, 8300, 10), palette.highlight)
    val columns = if (page.rows.size > 8) 2 else 1
    val rowsPerColumn = (page.rows.size + columns - 1) / columns
    val height = minOf(450, 1810 / rowsPerColumn)
    val width = 8200 / columns
    page.rows.forEachIndexed { index, row ->
        val body = SlideBox(905 + index / rowsPerColumn * width, 4260 + index % rowsPerColumn * height, width - 150, height)
        cells(index, row, body, if (rowsPerColumn > 5) 1150 else 1500, WHITE)
    }
}

private fun SlideXml.cards(rows: List<List<String>>, box: SlideBox, palette: OfficePalette) {
    val columns = when (rows.size) {
        1 -> 1
        2, 4 -> 2
        else -> 3
    }
    val lines = (rows.size + columns - 1) / columns
    val gap = 215
    val width = (box.width - (columns - 1) * gap) / columns
    val height = minOf(2700, (box.height - (lines - 1) * gap) / lines)
    rows.forEachIndexed { index, row ->
        val card = SlideBox(box.x + (index % columns) * (width + gap), box.y + (index / columns) * (height + gap), width, height)
        fill("card-$index", card, palette.tint, "roundRect", radius = minOf(220, card.height / 6))
        fill("card-accent-$index", SlideBox(card.x + 220, card.y, card.width - 440, 40), palette.accent)
        val padding = minOf(245, card.height / 8)
        val badgeSize = minOf(360, card.height / 3)
        val badge = SlideBox(card.x + padding, card.y + padding, badgeSize, badgeSize)
        fill("card-badge-$index", badge, palette.accent, "ellipse")
        text("decor-card-number-$index", (index + 1).toString().padStart(2, '0'), badge, minOf(1200, badgeSize * 4), WHITE, bold = true, align = "ctr")
        val titleLeft = badge.x + badge.width + 110
        val title = SlideBox(titleLeft, badge.y, card.x + card.width - padding - titleLeft, badgeSize)
        text(cellName(index, 0), row.first(), title, minOf(2150, height * 4), palette.dark, bold = true)
        val bodyTop = badge.y + badgeSize + minOf(140, height / 7)
        val body = SlideBox(card.x + padding, bodyTop, card.width - 2 * padding, card.y + card.height - padding - bodyTop)
        cells(index, row.drop(1), body, minOf(1700, height * 3), palette.ink, startColumn = 1,
            columns = maxOf(1, (row.size - 1 + 2) / 3), anchor = "t")
    }
}

private fun SlideXml.timeline(rows: List<List<String>>, box: SlideBox, palette: OfficePalette) {
    val lanes = if (rows.size > 8) 2 else 1
    val width = (box.width - (lanes - 1) * 230) / lanes
    val slots = (rows.size + lanes - 1) / lanes
    val height = minOf(1020, box.height / slots)
    for (lane in 0 until lanes) {
        val x = box.x + lane * (width + 230)
        val size = minOf(slots, rows.size - lane * slots)
        if (size > 1) fill("timeline-axis-$lane", SlideBox(x + 100, box.y + height / 2, 18, (size - 1) * height), palette.border)
        repeat(size) { position ->
            val index = lane * slots + position
            val row = rows[index]
            val y = box.y + height * position
            val dot = minOf(180, height / 3)
            fill("milestone-$index", SlideBox(x + 109 - dot / 2, y + (height - dot) / 2, dot, dot), palette.accent, "ellipse")
            val group = SlideBox(x + 305, y + 30, width - 305, height - 60)
            fill("milestone-panel-$index", group, palette.tint, "roundRect")
            val inner = group.inset(100)
            val labelWidth = if (row.size == 1) inner.width else minOf(1860, inner.width / 3)
            val label = inner.copy(width = labelWidth)
            text(cellName(index, 0), row.first(), label, minOf(2000, inner.height * 4), palette.accent, bold = true)
            cells(index, row.drop(1), SlideBox(label.x + labelWidth + 120, inner.y, inner.width - labelWidth - 120, inner.height),
                minOf(1775, inner.height * 4), palette.ink, startColumn = 1)
        }
    }
}

private fun SlideXml.split(rows: List<List<String>>, box: SlideBox, palette: OfficePalette) {
    val left = box.copy(width = box.width * 35 / 100)
    val right = SlideBox(left.x + left.width + 420, box.y, box.width - left.width - 420, box.height)
    fill("kpi-panel", left, palette.accent, "roundRect", radius = 270)
    val kpi = rows.first()
    val label = SlideBox(left.x + 320, left.y + 375, left.width - 640, 750)
    text(cellName(0, 0), kpi.first(), label, if (kpi.size == 1) 3300 else 1850, WHITE, bold = true)
    kpi.getOrNull(1)?.let {
        text(cellName(0, 1), it, label.copy(y = label.y + label.height + 90, height = 1220), 4100, WHITE, bold = true)
    }
    val details = kpi.drop(2)
    cells(0, details, label.copy(y = label.y + 2270, height = left.height - 2980), 1500, WHITE,
        startColumn = 2, columns = details.size.coerceIn(1, 2))
    val height = minOf(780, right.height / (rows.size - 1).coerceAtLeast(1))
    rows.drop(1).forEachIndexed { position, row ->
        val y = right.y + position * height
        fill("split-point-$position", SlideBox(right.x, y + (height - 115) / 2, 115, 115), palette.accent, "ellipse")
        cells(position + 1, row, SlideBox(right.x + 245, y, right.width - 245, height), minOf(1750, height * 4), palette.ink)
    }
}

private fun SlideXml.cells(
    row: Int,
    values: List<String>,
    box: SlideBox,
    size: Int,
    color: String,
    startColumn: Int = 0,
    columns: Int = values.size,
    anchor: String = "ctr",
) {
    if (values.isEmpty()) return
    val width = box.width / columns
    val lines = (values.size + columns - 1) / columns
    val height = box.height / lines
    values.forEachIndexed { index, value ->
        val cell = SlideBox(box.x + index % columns * width, box.y + index / columns * height, width - minOf(55, width / 10), height)
        text(cellName(row, startColumn + index), value, cell, size, color, anchor = anchor)
    }
}

private fun cellName(row: Int, column: Int) = "row-$row-col-$column"
