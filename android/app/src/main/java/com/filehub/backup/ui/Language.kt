package com.filehub.backup.ui

import android.content.SharedPreferences
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.filehub.backup.AppLanguage
import com.filehub.backup.LANGUAGE_KEY
import com.filehub.backup.R
import com.filehub.backup.languagePreferences

private class LanguageSelection(private val storage: SharedPreferences) {
    var language by mutableStateOf(AppLanguage.from(storage.getString(LANGUAGE_KEY, null)))
        private set

    fun select(choice: AppLanguage) {
        if (choice == language) return
        storage.edit().putString(LANGUAGE_KEY, choice.tag).apply()
        language = choice
    }
}

private val LocalLanguage = compositionLocalOf<LanguageSelection> { error("AppTheme is required") }
internal val LocalAppResources = compositionLocalOf<Resources> { error("AppTheme is required") }

@Composable
internal fun ProvideAppLanguage(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val system = LocalConfiguration.current.locales
    val selection = remember(context) { LanguageSelection(languagePreferences(context)) }
    val language = selection.language
    val resources = remember(context, system, language) { language.resources(context, system) }
    // Keep the real Activity context for biometrics, permission launchers and Android intents.
    CompositionLocalProvider(LocalLanguage provides selection, LocalAppResources provides resources, content = content)
}

@Composable
internal fun appString(@StringRes id: Int, vararg args: Any): String =
    if (args.isEmpty()) LocalAppResources.current.getString(id) else LocalAppResources.current.getString(id, *args)

@Composable
internal fun appQuantity(@PluralsRes id: Int, count: Int): String =
    LocalAppResources.current.getQuantityString(id, count, count)

@Composable
internal fun LanguagePicker(modifier: Modifier = Modifier) {
    val selection = LocalLanguage.current
    val options = listOf(
        AppLanguage.SYSTEM.tag to appString(R.string.language_system),
        AppLanguage.RUSSIAN.tag to appString(R.string.language_russian),
        AppLanguage.ENGLISH.tag to appString(R.string.language_english),
    )
    var expanded by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(appString(R.string.language_title), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, color = Fh.Text)
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(options.first { it.first == selection.language.tag }.second)
                Icon(Icons.Outlined.ArrowDropDown, null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (tag, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        expanded = false
                        selection.select(AppLanguage.from(tag))
                    })
                }
            }
        }
    }
}
