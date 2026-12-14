package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun InterfaceStylePicker(
    selectedKey: String,
    onSelect: (String) -> Unit,
) {
    val selected = AppInterfaceStyle.fromKey(selectedKey)
    Text("Стиль интерфейса", style = MaterialTheme.typography.labelLarge)
    Text(
        "Меняет главную, поиск, карточки, вкладки, списки и плеер на телефоне, компьютере и в автомобиле",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AppInterfaceStyle.entries.chunked(2).forEach { rowStyles ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowStyles.forEach { style ->
                    val isSelected = style == selected
                    Column(
                        Modifier.weight(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .border(
                                if (isSelected) 2.dp else 1.dp,
                                if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(16.dp),
                            )
                            .clickable { onSelect(style.key) }
                            .pointerHoverIcon(PointerIcon.Hand)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(58.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(Brush.linearGradient(listOf(style.previewBackground, style.previewSecondary.copy(alpha = 0.42f))))
                                .padding(9.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Box(Modifier.fillMaxWidth(0.62f).height(7.dp).clip(CircleShape).background(style.previewPrimary))
                                Box(Modifier.fillMaxWidth(0.86f).height(24.dp).clip(RoundedCornerShape(7.dp)).background(style.previewPrimary.copy(alpha = 0.18f)).border(1.dp, style.previewPrimary.copy(alpha = 0.55f), RoundedCornerShape(7.dp)))
                            }
                            if (isSelected) {
                                Box(Modifier.align(Alignment.TopEnd).size(22.dp).clip(CircleShape).background(style.previewPrimary), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Filled.Check, null, tint = style.previewBackground, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                        Text(style.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(style.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
