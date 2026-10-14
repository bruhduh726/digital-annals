package cz.inknotes.ui

import android.content.Intent
import android.graphics.Matrix
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import cz.inknotes.markdown.MarkdownParser
import cz.inknotes.markdown.RelativePath
import cz.inknotes.svg.SvgWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.ThematicBreak
import org.commonmark.node.Text as TextNode

/**
 * Native Markdown preview (no WebView): blocks from the commonmark tree, sketches drawn with the
 * same Ink renderer as the canvas. Tapping a sketch or a link to another note calls [onOpen] with
 * its vault path; web links open in the browser.
 */
@Composable
fun MarkdownPreview(
    images: NoteImages,
    notePath: String,
    markdown: String,
    scroll: Pair<Int, Int>,
    onScrollSaved: (Pair<Int, Int>) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val blocks = remember(markdown) { MarkdownParser.parse(markdown).children() }
    val listState = rememberLazyListState(scroll.first, scroll.second)
    val ctx = PreviewContext(images, notePath, rememberUpdatedState(onOpen).value)
    DisposableEffect(Unit) {
        onDispose { onScrollSaved(listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset) }
    }
    SelectionContainer(modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 40.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            itemsIndexed(blocks) { _, block ->
                Box(Modifier.widthIn(max = 960.dp)) { Block(block, ctx) }
            }
        }
    }
}

private class PreviewContext(val images: NoteImages, val notePath: String, val onOpen: (String) -> Unit)

private fun Node.children(): List<Node> = generateSequence(firstChild) { it.next }.toList()

private val BODY = TextStyle(fontSize = 17.sp, lineHeight = 27.sp, color = Color(0xFF1F2328))
private val CODE_BG = Color(0xFFF2F4F6)
private val MUTED = Color(0xFF59636E)

@Composable
private fun Block(node: Node, ctx: PreviewContext) {
    when (node) {
        is Heading -> {
            val size = when (node.level) { 1 -> 30.sp; 2 -> 25.sp; 3 -> 21.sp; 4 -> 18.sp; else -> 17.sp }
            Column(Modifier.padding(top = if (node.level <= 2) 22.dp else 16.dp, bottom = 8.dp)) {
                InlineText(node, ctx, BODY.copy(fontSize = size, lineHeight = size * 1.25f, fontWeight = FontWeight.SemiBold))
                if (node.level <= 2) HorizontalDivider(Modifier.padding(top = 6.dp), color = Color(0xFFD8DEE4))
            }
        }
        is Paragraph -> Paragraph(node, ctx)
        is BulletList, is OrderedList -> ListBlock(node, ctx)
        is FencedCodeBlock -> CodeBlock(node.literal)
        is IndentedCodeBlock -> CodeBlock(node.literal)
        is BlockQuote -> Row(Modifier.padding(vertical = 6.dp).height(IntrinsicSize.Min)) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(Color(0xFFD1D9E0)))
            Column(Modifier.padding(start = 14.dp)) { node.children().forEach { Block(it, ctx) } }
        }
        is ThematicBreak -> HorizontalDivider(Modifier.padding(vertical = 16.dp))
        is TableBlock -> Table(node, ctx)
        is HtmlBlock -> Text(node.literal.trimEnd(), style = BODY.copy(fontFamily = FontFamily.Monospace, color = MUTED, fontSize = 14.sp))
        else -> Column { node.children().forEach { Block(it, ctx) } }
    }
}

/** A paragraph is split around images, so sketches become full-width blocks between text runs. */
@Composable
private fun Paragraph(node: Paragraph, ctx: PreviewContext) {
    val runs = ArrayList<Any>() // List<Node> (inline run) or Image
    var current = ArrayList<Node>()
    for (child in node.children()) {
        if (child is Image) {
            if (current.any { !(it is SoftLineBreak || it is HardLineBreak) }) runs.add(current)
            current = ArrayList()
            runs += child
        } else current += child
    }
    if (current.any { !(it is SoftLineBreak || it is HardLineBreak) }) runs.add(current)
    Column(Modifier.padding(vertical = 6.dp)) {
        for (run in runs) {
            if (run is Image) ImageBlock(run, ctx)
            else {
                @Suppress("UNCHECKED_CAST")
                val nodes = run as List<Node>
                InlineText(nodes, ctx, BODY)
            }
        }
    }
}

@Composable
private fun InlineText(parent: Node, ctx: PreviewContext, style: TextStyle) = InlineText(parent.children(), ctx, style)

@Composable
private fun InlineText(nodes: List<Node>, ctx: PreviewContext, style: TextStyle) {
    val context = LocalContext.current
    val linkStyles = TextLinkStyles(SpanStyle(color = Color(0xFF0969DA), textDecoration = TextDecoration.Underline))
    val text = buildAnnotatedString {
        fun append(n: Node) {
            when (n) {
                is TextNode -> append(n.literal)
                is SoftLineBreak -> append(' ')
                is HardLineBreak -> append('\n')
                is Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = CODE_BG, fontSize = style.fontSize * 0.9f)) { append(n.literal) }
                is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { n.children().forEach(::append) }
                is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { n.children().forEach(::append) }
                is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { n.children().forEach(::append) }
                is HtmlInline -> withStyle(SpanStyle(color = MUTED)) { append(n.literal) }
                is Image -> append(n.title ?: "[image]")
                is TaskListItemMarker -> append(if (n.isChecked) "☑ " else "☐ ")
                is Link -> {
                    val target = RelativePath.resolve(ctx.notePath, n.destination)
                    val annotation = LinkAnnotation.Clickable(n.destination, linkStyles) {
                        when {
                            target != null -> ctx.onOpen(target)
                            n.destination.startsWith("http") ->
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(n.destination))) }
                        }
                    }
                    withLink(annotation) { n.children().forEach(::append) }
                }
                else -> n.children().forEach(::append)
            }
        }
        nodes.forEach(::append)
    }
    Text(text, style = style)
}

@Composable
private fun ListBlock(list: Node, ctx: PreviewContext) {
    var number = (list as? OrderedList)?.markerStartNumber ?: 1
    Column(Modifier.padding(vertical = 2.dp)) {
        for (item in list.children()) {
            if (item !is ListItem) continue
            val isTask = (item.firstChild?.firstChild as? TaskListItemMarker) != null
            val marker = when {
                isTask -> ""
                list is OrderedList -> "${number++}."
                else -> "•"
            }
            Row {
                Text(marker, style = BODY, modifier = Modifier.width(if (isTask) 4.dp else 28.dp))
                Column(Modifier.weight(1f)) {
                    for (child in item.children()) {
                        // Tight lists: paragraphs inside items without extra spacing.
                        if (child is Paragraph) InlineText(child, ctx, BODY) else Block(child, ctx)
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(code: String) {
    Box(
        Modifier.fillMaxWidth().padding(vertical = 6.dp)
            .background(CODE_BG, RoundedCornerShape(6.dp))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(code.trimEnd('\n'), style = BODY.copy(fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 22.sp), softWrap = false)
    }
}

@Composable
private fun Table(table: TableBlock, ctx: PreviewContext) {
    val rows = ArrayList<TableRow>()
    fun collect(n: Node) {
        for (c in n.children()) if (c is TableRow) rows += c else collect(c)
    }
    collect(table)
    Column(Modifier.padding(vertical = 8.dp).horizontalScroll(rememberScrollState()).border(1.dp, Color(0xFFD1D9E0))) {
        for (row in rows) {
            Row(Modifier.height(IntrinsicSize.Min)) {
                for (cell in row.children()) {
                    val header = (cell as? TableCell)?.isHeader == true
                    Box(Modifier.width(180.dp).fillMaxHeight().border(0.5.dp, Color(0xFFD1D9E0)).padding(horizontal = 10.dp, vertical = 6.dp)) {
                        InlineText(cell, ctx, if (header) BODY.copy(fontWeight = FontWeight.SemiBold) else BODY)
                    }
                }
            }
        }
    }
}

/** Sketches at their natural size (capped to the column width); tap opens them for editing. */
@Composable
private fun ImageBlock(node: Image, ctx: PreviewContext) {
    val path = RelativePath.resolve(ctx.notePath, node.destination)
    val image by produceState<NoteImage?>(null, path) {
        value = if (path == null) NoteImage.Unavailable("External image: ${node.destination}")
        else withContext(Dispatchers.IO) { ctx.images.load(path) }
    }
    Box(Modifier.padding(vertical = 8.dp)) {
        when (val img = image) {
            null -> Spacer(Modifier.height(80.dp))
            is NoteImage.Sketch -> SketchView(img, Modifier.clickable { path?.let(ctx.onOpen) })
            is NoteImage.Picture -> Image(
                img.bitmap.asImageBitmap(), node.title,
                Modifier.fillMaxWidth().aspectRatio(img.bitmap.width.toFloat() / img.bitmap.height),
                contentScale = ContentScale.Fit,
            )
            is NoteImage.Unavailable -> Text(
                img.reason,
                Modifier.background(CODE_BG, RoundedCornerShape(6.dp)).padding(12.dp),
                style = BODY.copy(color = MUTED, fontSize = 14.sp),
            )
        }
    }
}

@Composable
private fun SketchView(sketch: NoteImage.Sketch, modifier: Modifier) {
    val renderer = remember { CanvasStrokeRenderer.create() }
    // Same size as the SVG in a browser: viewBox units × CSS px per unit, 1 CSS px ≈ 1 dp.
    val naturalWidth = (sketch.box.w * SvgWriter.PX_PER_UNIT).dp
    BoxWithConstraints(modifier) {
        val width = minOf(naturalWidth, maxWidth)
        val height = width * (sketch.box.h / sketch.box.w)
        Canvas(Modifier.width(width).height(height).background(Color.White)) {
            val scale = size.width / sketch.box.w
            val m = Matrix().apply {
                setTranslate(-sketch.box.x, -sketch.box.y)
                postScale(scale, scale)
            }
            drawIntoCanvas { c ->
                val nc = c.nativeCanvas
                nc.save()
                nc.concat(m)
                for (s in sketch.strokes) renderer.draw(nc, s, m)
                nc.restore()
            }
        }
    }
}
