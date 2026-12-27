package com.mobileagent.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.model.AppLanguage
import com.mobileagent.model.ThemeMode
import com.mobileagent.model.ThemeSettings
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Spacing

/** 设置页共用小件（从 SettingsScreen.kt 拆出，仅供拆分出的各屏复用） */
@Composable
internal fun ThemeModeRow(
    theme: ThemeSettings,
    onThemeModeChange: (ThemeMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
            .padding(horizontal = Spacing.page, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ThemeMode.entries.forEach { mode ->
            val selected = theme.mode == mode
            Surface(
                shape = RoundedCornerShape(Radius.lg),
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .selectable(selected = selected, role = Role.RadioButton) {
                        onThemeModeChange(mode)
                    }
            ) {
                Text(
                    text = when (mode) {
                        ThemeMode.SYSTEM -> stringResource(R.string.appearance_theme_system)
                        ThemeMode.LIGHT -> stringResource(R.string.appearance_theme_light)
                        ThemeMode.DARK -> stringResource(R.string.appearance_theme_dark)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = Spacing.page, vertical = 8.dp)
                )
            }
        }
    }
}

internal fun languageLabel(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.appearance_language_system
    AppLanguage.ZH -> R.string.appearance_language_zh
    AppLanguage.EN -> R.string.appearance_language_en
}
