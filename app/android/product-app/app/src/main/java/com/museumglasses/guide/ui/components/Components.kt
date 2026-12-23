package com.museumglasses.guide.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.museumglasses.guide.ui.theme.Palette

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 52.dp),
        shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.buttonColors(
            containerColor = Palette.Bronze,
            contentColor = Palette.WarmWhite,
            disabledContainerColor = Palette.PaperDeep,
            disabledContentColor = Palette.InkFaint,
        ),
        elevation = null,
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, if (enabled) Palette.Ink else Palette.Line),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Palette.Ink),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
fun QuietButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = Palette.Bronze) {
    TextButton(onClick = onClick, modifier = modifier.heightIn(min = 44.dp)) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = color)
    }
}

/** 小节标签：古铜色小字，像展签上的分类名。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.labelMedium, color = Palette.Bronze)
}

@Composable
fun Hairline(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier = modifier, thickness = 1.dp, color = Palette.Line)
}

/** 模拟数据标记。凡是来自 assets/mock 的字段都必须带上它。 */
@Composable
fun MockTag(modifier: Modifier = Modifier) {
    Text("（模拟）", modifier = modifier, style = MaterialTheme.typography.labelSmall, color = Palette.InkFaint)
}

/** 展签式的"名称 + 值"一行。 */
@Composable
fun MetaItem(label: String, value: String, isMock: Boolean, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Palette.InkFaint)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value, style = MaterialTheme.typography.bodyMedium, color = if (isMock) Palette.InkSoft else Palette.Ink)
            if (isMock) MockTag(Modifier.padding(start = 2.dp))
        }
    }
}

/**
 * 展品图占位：米白底 + 古铜细框 + 简化的器物轮廓，右上角明确标注"模拟图片"。
 * 不使用任何看似真实馆藏的照片。
 */
@Composable
fun PlaceholderArtwork(modifier: Modifier = Modifier, label: String = "模拟图片") {
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(4f / 3f)
            .background(Palette.Paper),
    ) {
        Canvas(Modifier.matchParentSize().padding(28.dp)) {
            val stroke = 1.5.dp.toPx()
            val w = size.width
            val h = size.height
            // 内框
            drawRect(color = Palette.Line, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
            // 简化的瓶形轮廓
            val cx = w / 2f
            val p = androidx.compose.ui.graphics.Path().apply {
                moveTo(cx - w * 0.05f, h * 0.18f)
                lineTo(cx + w * 0.05f, h * 0.18f)
                cubicTo(cx + w * 0.05f, h * 0.32f, cx + w * 0.16f, h * 0.38f, cx + w * 0.16f, h * 0.58f)
                cubicTo(cx + w * 0.16f, h * 0.74f, cx + w * 0.09f, h * 0.82f, cx + w * 0.08f, h * 0.84f)
                lineTo(cx - w * 0.08f, h * 0.84f)
                cubicTo(cx - w * 0.09f, h * 0.82f, cx - w * 0.16f, h * 0.74f, cx - w * 0.16f, h * 0.58f)
                cubicTo(cx - w * 0.16f, h * 0.38f, cx - w * 0.05f, h * 0.32f, cx - w * 0.05f, h * 0.18f)
                close()
            }
            drawPath(p, color = Palette.Bronze.copy(alpha = 0.55f), style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
            drawLine(Palette.Line, Offset(w * 0.2f, h * 0.9f), Offset(w * 0.8f, h * 0.9f), stroke)
        }
        Text(
            label,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(10.dp)
                .border(1.dp, Palette.Line, MaterialTheme.shapes.extraSmall)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = Palette.InkSoft,
        )
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(8.dp).clip(CircleShape).background(color))
}

/** 空状态 / 提示块。 */
@Composable
fun Notice(title: String, body: String?, modifier: Modifier = Modifier, isError: Boolean = false) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Palette.Paper)
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = if (isError) Palette.Error else Palette.Ink)
        if (!body.isNullOrBlank()) Text(body, style = MaterialTheme.typography.bodyMedium, color = Palette.InkSoft)
    }
}

@Composable
fun CenteredHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.fillMaxWidth().padding(vertical = 32.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = Palette.InkFaint,
        textAlign = TextAlign.Center,
    )
}

@Composable
fun HSpace(w: Int) = Spacer(Modifier.width(w.dp))

/** material-icons-core 不含暂停图标，这里手绘一个，避免引入体积很大的扩展图标库。 */
val PauseIcon: ImageVector by lazy {
    ImageVector.Builder("Pause", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(7f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(7f, 19f); close()
            moveTo(14f, 5f); lineTo(17f, 5f); lineTo(17f, 19f); lineTo(14f, 19f); close()
        }
    }.build()
}
