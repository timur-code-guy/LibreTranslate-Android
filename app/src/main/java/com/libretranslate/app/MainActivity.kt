package com.libretranslate.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.libretranslate.app.data.Language
import com.libretranslate.app.data.LibreTranslateApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF315DA8), secondary = androidx.compose.ui.graphics.Color(0xFF52617A), surface = androidx.compose.ui.graphics.Color(0xFFF8F9FF))) { val model: TranslatorViewModel = androidx.lifecycle.viewmodel.compose.viewModel(); TranslatorScreen(model) } }
    }
}

class TranslatorViewModel : ViewModel() {
    private val api = LibreTranslateApi()
    var languages by mutableStateOf<List<Language>>(emptyList()); private set
    var source by mutableStateOf("auto"); var target by mutableStateOf("en")
    var input by mutableStateOf(""); var output by mutableStateOf("")
    var loading by mutableStateOf(false); var error by mutableStateOf<String?>(null)
    var errorResourceId by mutableStateOf<Int?>(null)

    init {
        viewModelScope.launch {
            try {
                languages = api.languages()
                if (languages.none { it.code == target }) target = languages.firstOrNull()?.code ?: target
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                error = exception.message ?: "Could not load languages"
            }
        }
    }
    fun translate() {
        if (input.isBlank() || input.length > LibreTranslateApi.MAX_TRANSLATION_CHARS || loading) return
        val text = input
        val sourceLanguage = source
        val targetLanguage = target
        viewModelScope.launch {
            loading = true; error = null; errorResourceId = null
            try {
                output = api.translate(text, sourceLanguage, targetLanguage)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                error = exception.message ?: "Translation failed"
            } catch (_: LinkageError) {
                errorResourceId = R.string.engine_error
            } finally {
                loading = false
            }
        }
    }
    fun swap() {
        if (source == "auto") return
        val oldSource = source
        source = target
        val allowedTargets = languages.firstOrNull { it.code == source }?.targets.orEmpty()
        target = if (oldSource in allowedTargets) oldSource else allowedTargets.firstOrNull() ?: oldSource
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslatorScreen(model: TranslatorViewModel) {
    val clipboard = LocalClipboardManager.current
    val sourceChoices = listOf(Language("auto", stringResource(R.string.auto_detect), model.languages.map { it.code })) + model.languages
    val targetChoices = if (model.source == "auto") model.languages else model.languages.filter { it.code in model.languages.firstOrNull { l -> l.code == model.source }?.targets.orEmpty() }
    Scaffold(topBar = { TopAppBar(title = { Column { Text(stringResource(R.string.title), style = MaterialTheme.typography.headlineSmall); Text(stringResource(R.string.brand), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (model.languages.isEmpty() && model.error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LanguagePicker(stringResource(R.string.from), model.source, sourceChoices, Modifier.weight(1f)) { model.source = it; val nextTargets = if (it == "auto") model.languages else model.languages.filter { language -> language.code in model.languages.firstOrNull { item -> item.code == it }?.targets.orEmpty() }; if (model.target !in nextTargets.map { language -> language.code }) model.target = nextTargets.firstOrNull()?.code ?: model.target }
                IconButton(onClick = model::swap, enabled = model.source != "auto") { Icon(Icons.Default.SwapHoriz, stringResource(R.string.swap_languages)) }
                LanguagePicker(stringResource(R.string.to), model.target, targetChoices, Modifier.weight(1f)) { model.target = it }
            }
            OutlinedTextField(value = model.input, onValueChange = { if (it.length <= LibreTranslateApi.MAX_TRANSLATION_CHARS) model.input = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 170.dp, max = 320.dp), label = { Text(stringResource(R.string.input_label)) }, placeholder = { Text(stringResource(R.string.input_hint)) }, supportingText = { Text(stringResource(R.string.character_count, model.input.length, LibreTranslateApi.MAX_TRANSLATION_CHARS)) }, shape = MaterialTheme.shapes.large)
            Button(onClick = model::translate, enabled = !model.loading && model.input.isNotBlank() && model.languages.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(54.dp), shape = MaterialTheme.shapes.large) {
                if (model.loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.translate))
            }
            model.errorResourceId?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            model.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            ElevatedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.translation), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f)); IconButton(onClick = { clipboard.setText(AnnotatedString(model.output)) }, enabled = model.output.isNotEmpty()) { Icon(Icons.Default.ContentCopy, stringResource(R.string.copy)) } }
                    Text(model.output.ifEmpty { stringResource(R.string.output_hint) }, style = MaterialTheme.typography.bodyLarge, color = if (model.output.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface, modifier = Modifier.heightIn(min = 72.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePicker(label: String, selected: String, choices: List<Language>, modifier: Modifier, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }, modifier = modifier) {
        OutlinedTextField(value = choices.firstOrNull { it.code == selected }?.name ?: selected, onValueChange = {}, readOnly = true, label = { Text(label) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) }, modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true).fillMaxWidth(), singleLine = true)
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { language -> DropdownMenuItem(text = { Text(language.name) }, onClick = { onSelect(language.code); expanded = false }) }
        }
    }
}
