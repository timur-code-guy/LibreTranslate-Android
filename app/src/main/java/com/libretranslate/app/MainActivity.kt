package com.libretranslate.app

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.libretranslate.app.data.Language
import com.libretranslate.app.data.LibreTranslateApi
import com.libretranslate.app.data.AppUpdate
import com.libretranslate.app.data.AppUpdateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

private const val PREFERENCES_NAME = "translator_settings"
private const val UI_LANGUAGE_KEY = "ui_language"
private const val SYSTEM_LANGUAGE = "system"
private const val TRANSLATION_IDLE_DELAY_MS = 500L
private val supportedFileExtensions = setOf("txt", "odt", "odp", "docx", "pptx", "epub", "html", "srt", "pdf")
private val supportedFileMimeTypes = arrayOf(
    "text/plain", "text/html", "application/pdf", "application/epub+zip", "application/vnd.oasis.opendocument.text",
    "application/vnd.oasis.opendocument.presentation", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation", "application/x-subrip", "application/octet-stream"
)

private val uiLanguages = listOf(
    SYSTEM_LANGUAGE to null,
    "en" to "English",
    "uk" to "Українська",
    "ru" to "Русский",
    "es" to "Español",
    "fr" to "Français",
    "de" to "Deutsch"
)

class MainActivity : ComponentActivity() {
    private var installerFile: File? = null

    override fun attachBaseContext(newBase: Context) {
        val language = newBase.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getString(UI_LANGUAGE_KEY, SYSTEM_LANGUAGE) ?: SYSTEM_LANGUAGE
        val localizedContext = if (language == SYSTEM_LANGUAGE) {
            newBase
        } else {
            val locale = Locale.forLanguageTag(language)
            val configuration = Configuration(newBase.resources.configuration).apply {
                setLocale(locale)
                setLayoutDirection(locale)
            }
            newBase.createConfigurationContext(configuration)
        }
        super.attachBaseContext(localizedContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        File(cacheDir, "updates").deleteRecursively()
        val preferences = getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        setContent {
            var selectedUiLanguage by remember {
                mutableStateOf(preferences.getString(UI_LANGUAGE_KEY, SYSTEM_LANGUAGE) ?: SYSTEM_LANGUAGE)
            }
            val model: TranslatorViewModel = viewModel()
            LibreTranslateTheme {
                TranslatorScreen(
                    model = model,
                    selectedUiLanguage = selectedUiLanguage,
                    onUiLanguageSelected = { language ->
                        selectedUiLanguage = language
                        preferences.edit().putString(UI_LANGUAGE_KEY, language).apply()
                        recreate()
                    },
                    onInstallUpdate = ::installUpdate
                )
            }
        }
    }

    private fun installUpdate(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        installerFile = file
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    override fun onResume() {
        super.onResume()
        installerFile?.delete()
        installerFile = null
    }

}

class TranslatorViewModel : ViewModel() {
    private val api = LibreTranslateApi()
    private val updateRepository = AppUpdateRepository()
    private var debounceJob: Job? = null
    private var translationRevision = 0L

    var languages by mutableStateOf<List<Language>>(emptyList())
        private set
    var source by mutableStateOf("auto")
        private set
    var target by mutableStateOf("en")
        private set
    var input by mutableStateOf("")
        private set
    var output by mutableStateOf("")
        private set
    var loadingLanguages by mutableStateOf(true)
        private set
    var translating by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var errorResourceId by mutableStateOf<Int?>(null)
        private set
    var selectedFileName by mutableStateOf<String?>(null)
        private set
    var translatingFile by mutableStateOf(false)
        private set
    var fileError by mutableStateOf<String?>(null)
        private set
    var translatedFile by mutableStateOf<ByteArray?>(null)
        private set
    var filePreview by mutableStateOf<String?>(null)
        private set
    var translatedFileName by mutableStateOf<String?>(null)
        private set
    var updateInfo by mutableStateOf<AppUpdate?>(null)
        private set
    var checkingForUpdate by mutableStateOf(false)
        private set
    var downloadingUpdate by mutableStateOf(false)
        private set
    var downloadedUpdate by mutableStateOf<File?>(null)
        private set
    var updateError by mutableStateOf<String?>(null)
        private set

    init {
        checkForUpdates()
        viewModelScope.launch {
            try {
                languages = api.languages()
                if (languages.none { it.code == target }) target = languages.firstOrNull()?.code ?: target
                scheduleTranslation()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                error = exception.message ?: "Could not load languages"
            } finally {
                loadingLanguages = false
            }
        }
    }

    fun checkForUpdates() {
        if (checkingForUpdate || downloadingUpdate) return
        downloadedUpdate?.delete()
        downloadedUpdate = null
        updateInfo = null
        viewModelScope.launch {
            checkingForUpdate = true
            updateError = null
            try {
                updateInfo = updateRepository.latest(BuildConfig.VERSION_NAME)
            } catch (exception: Exception) {
                updateError = exception.message
            } finally {
                checkingForUpdate = false
            }
        }
    }

    fun downloadUpdate(context: Context) {
        val update = updateInfo ?: return
        if (downloadingUpdate) return
        viewModelScope.launch {
            downloadingUpdate = true
            updateError = null
            try {
                val file = File(context.cacheDir, "updates/libretranslate-${update.version}.apk")
                updateRepository.download(update, file)
                downloadedUpdate = file
            } catch (exception: Exception) {
                updateError = exception.message ?: context.getString(R.string.update_download_failed)
            } finally {
                downloadingUpdate = false
            }
        }
    }

    fun updateInput(value: String) {
        if (value.length > LibreTranslateApi.MAX_TRANSLATION_CHARS) return
        input = value
        scheduleTranslation()
    }

    fun selectSource(languageCode: String) {
        source = languageCode
        val allowedTargets = if (languageCode == "auto") {
            languages.map { it.code }
        } else {
            languages.firstOrNull { it.code == languageCode }?.targets.orEmpty()
        }
        if (target !in allowedTargets) target = allowedTargets.firstOrNull() ?: target
        scheduleTranslation()
    }

    fun selectTarget(languageCode: String) {
        target = languageCode
        scheduleTranslation()
    }

    fun swapLanguages() {
        val previousSource = source
        val previousTarget = target
        source = previousTarget
        val allowedTargets = languages.firstOrNull { it.code == source }?.targets.orEmpty()
        target = when {
            previousSource != "auto" && previousSource != source && previousSource in allowedTargets -> previousSource
            source != "en" && "en" in allowedTargets -> "en"
            else -> allowedTargets.firstOrNull { it != source } ?: previousTarget
        }
        scheduleTranslation()
    }

    fun selectFile(name: String) {
        selectedFileName = name
        translatedFile = null
        filePreview = null
        translatedFileName = null
        fileError = null
    }

    fun translateFile(context: Context, uri: Uri) {
        val name = selectedFileName ?: return
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension !in supportedFileExtensions) {
            fileError = context.getString(R.string.unsupported_file)
            return
        }
        viewModelScope.launch {
            translatingFile = true
            fileError = null
            try {
                val sourceFile = File.createTempFile("translate_", ".tmp", context.cacheDir)
                try {
                    context.contentResolver.openInputStream(uri).use { inputStream ->
                        checkNotNull(inputStream) { "Could not read selected file" }
                        FileOutputStream(sourceFile).use { outputStream -> inputStream.copyTo(outputStream) }
                    }
                    val result = api.translateFile(sourceFile, name, source, target)
                    translatedFile = result
                    translatedFileName = "${name.substringBeforeLast('.', name)}_${target}.${extension}"
                    filePreview = api.previewText(context, result, translatedFileName!!)
                } finally {
                    sourceFile.delete()
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                fileError = exception.message ?: context.getString(R.string.file_translation_failed)
            } finally {
                translatingFile = false
            }
        }
    }

    fun saveTranslatedFile(context: Context, uri: Uri) {
        val bytes = translatedFile ?: return
        viewModelScope.launch {
            try {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: error("Could not save translated file")
            } catch (exception: Exception) {
                fileError = exception.message ?: context.getString(R.string.file_save_failed)
            }
        }
    }

    private fun scheduleTranslation() {
        translationRevision += 1
        val revision = translationRevision
        debounceJob?.cancel()
        translating = false

        if (input.isBlank()) {
            output = ""
            error = null
            errorResourceId = null
            return
        }
        if (languages.isEmpty()) {
            output = ""
            return
        }
        error = null
        errorResourceId = null

        val text = input
        val sourceLanguage = source
        val targetLanguage = target
        output = ""
        debounceJob = viewModelScope.launch {
            delay(TRANSLATION_IDLE_DELAY_MS)
            viewModelScope.launch {
                if (revision != translationRevision) return@launch
                translating = true
                try {
                    val result = api.translate(text, sourceLanguage, targetLanguage)
                    if (revision == translationRevision) output = result
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    if (revision == translationRevision) error = exception.message ?: "Translation failed"
                } catch (_: LinkageError) {
                    if (revision == translationRevision) errorResourceId = R.string.engine_error
                } finally {
                    if (revision == translationRevision) translating = false
                }
            }
        }
    }
}

@Composable
private fun LibreTranslateTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val useDarkTheme = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && useDarkTheme -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicLightColorScheme(context)
        useDarkTheme -> darkColorScheme(
            primary = Color(0xFFB4C7FF),
            secondary = Color(0xFFC0C7DC),
            surface = Color(0xFF111318)
        )
        else -> lightColorScheme(
            primary = Color(0xFF315DA8),
            secondary = Color(0xFF52617A),
            surface = Color(0xFFF8F9FF)
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TranslatorScreen(
    model: TranslatorViewModel,
    selectedUiLanguage: String,
    onUiLanguageSelected: (String) -> Unit,
    onInstallUpdate: (File) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var settingsOpen by remember { mutableStateOf(false) }
    var fileMode by remember { mutableStateOf(false) }
    var previewOpen by remember { mutableStateOf(false) }
    var updateDialogOpen by remember { mutableStateOf(false) }
    var inputFocused by remember { mutableStateOf(false) }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: context.getString(R.string.selected_file)
            model.selectFile(name)
            model.translateFile(context, uri)
        }
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) model.saveTranslatedFile(context, uri)
    }
    val sourceChoices = listOf(
        Language("auto", stringResource(R.string.auto_detect), model.languages.map { it.code })
    ) + model.languages
    val targetChoices = if (model.source == "auto") {
        model.languages
    } else {
        model.languages.filter { it.code in model.languages.firstOrNull { language -> language.code == model.source }?.targets.orEmpty() }
    }

    if (settingsOpen) {
        UiLanguageDialog(
            selectedLanguage = selectedUiLanguage,
            onDismiss = { settingsOpen = false },
            onSelect = onUiLanguageSelected
        )
    }

    if (previewOpen && model.filePreview != null) {
        Dialog(
            onDismissRequest = { previewOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.92f),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                    Text(stringResource(R.string.preview_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        model.translatedFileName.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp, bottom = 16.dp)
                    )
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        SelectionContainer {
                            Text(
                                model.filePreview.orEmpty(),
                                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(onClick = { previewOpen = false }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.close))
                        }
                        Button(
                            onClick = {
                                previewOpen = false
                                saveFile.launch(model.translatedFileName ?: "translated_file")
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(stringResource(R.string.save_translated_file)) }
                    }
                }
            }
        }
    }

    if (updateDialogOpen) {
        AlertDialog(
            onDismissRequest = { if (!model.downloadingUpdate) updateDialogOpen = false },
            title = {
                Text(
                    model.updateInfo?.let { stringResource(R.string.update_available, it.version) }
                        ?: when {
                            model.checkingForUpdate -> stringResource(R.string.checking_for_update)
                            model.updateError != null -> stringResource(R.string.update_check_failed)
                            else -> stringResource(R.string.app_is_up_to_date)
                        }
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val releaseNotes = model.updateInfo?.releaseNotes?.takeIf { it.isNotBlank() }
                    if (releaseNotes != null) {
                        Text(releaseNotes, modifier = Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()))
                    } else if (model.updateInfo != null) {
                        Text(stringResource(R.string.update_whats_new_fallback))
                    } else if (model.updateError != null) {
                        Text(stringResource(R.string.update_check_failed))
                    }
                    if (model.updateInfo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                        Text(stringResource(R.string.allow_unknown_sources), style = MaterialTheme.typography.bodySmall)
                    }
                    model.updateError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    if (model.downloadingUpdate) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(stringResource(R.string.downloading_update), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (model.updateInfo != null) {
                    TextButton(
                        enabled = !model.downloadingUpdate,
                        onClick = {
                            val downloaded = model.downloadedUpdate
                            if (downloaded == null || !downloaded.exists()) model.downloadUpdate(context) else onInstallUpdate(downloaded)
                        }
                    ) {
                        Text(if (model.downloadedUpdate?.exists() == true) stringResource(R.string.install_update) else stringResource(R.string.update_now))
                    }
                }
                if (model.updateInfo == null && model.updateError != null && !model.checkingForUpdate) {
                    TextButton(onClick = model::checkForUpdates) { Text(stringResource(R.string.retry)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { updateDialogOpen = false }, enabled = !model.downloadingUpdate) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                navigationIcon = {
                    IconButton(onClick = { settingsOpen = true }) {
                        Icon(painterResource(R.drawable.ic_settings), contentDescription = stringResource(R.string.settings))
                    }
                },
                title = {
                    Text("LibreTranslate", style = MaterialTheme.typography.headlineSmall)
                },
                actions = {
                    IconButton(onClick = {
                        updateDialogOpen = true
                        model.checkForUpdates()
                    }) {
                        BadgedBox(badge = { if (model.updateInfo != null) Badge() }) {
                            Icon(
                                painterResource(R.drawable.ic_update),
                                contentDescription = stringResource(R.string.check_for_updates)
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Box(
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !fileMode,
                    onClick = { fileMode = false },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                ) { Text(stringResource(R.string.text_mode)) }
                SegmentedButton(
                    selected = fileMode,
                    onClick = { fileMode = true },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                ) { Text(stringResource(R.string.files_mode)) }
            }
            if (model.loadingLanguages && model.languages.isEmpty()) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LanguagePicker(
                    label = stringResource(R.string.from),
                    selected = model.source,
                    choices = sourceChoices,
                    modifier = Modifier.weight(1f),
                    onSelect = model::selectSource
                )
                IconButton(onClick = model::swapLanguages, enabled = model.languages.isNotEmpty()) {
                    Icon(painterResource(R.drawable.ic_swap_horiz), contentDescription = stringResource(R.string.swap_languages))
                }
                LanguagePicker(
                    label = stringResource(R.string.to),
                    selected = model.target,
                    choices = targetChoices,
                    modifier = Modifier.weight(1f),
                    onSelect = model::selectTarget
                )
            }
            if (!fileMode) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.input_label), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                }
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.translation), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                    if (model.translating) {
                        CircularProgressIndicator(Modifier.padding(start = 6.dp).size(18.dp), strokeWidth = 2.dp)
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                OutlinedTextField(
                    value = model.input,
                    onValueChange = model::updateInput,
                    modifier = Modifier.weight(1f).heightIn(min = 260.dp, max = 420.dp).onFocusChanged { inputFocused = it.isFocused },
                    placeholder = {
                        if (!inputFocused && model.input.isEmpty()) {
                            Text(stringResource(R.string.input_hint), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    shape = MaterialTheme.shapes.large,
                    textStyle = MaterialTheme.typography.bodyMedium
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        OutlinedTextField(
                            value = model.output,
                            onValueChange = {},
                            enabled = false,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 420.dp),
                            placeholder = { Text(stringResource(R.string.output_hint), style = MaterialTheme.typography.bodySmall) },
                            shape = MaterialTheme.shapes.large,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            colors = OutlinedTextFieldDefaults.colors(
                                disabledTextColor = MaterialTheme.colorScheme.onSurface,
                                disabledContainerColor = MaterialTheme.colorScheme.surface,
                                disabledBorderColor = MaterialTheme.colorScheme.outline,
                                disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                        IconButton(
                            onClick = { clipboard.setText(AnnotatedString(model.output)) },
                            enabled = model.output.isNotEmpty(),
                            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 4.dp).size(36.dp)
                        ) {
                            Icon(painterResource(R.drawable.ic_copy), contentDescription = stringResource(R.string.copy), modifier = Modifier.size(18.dp))
                        }
                    }
                    model.errorResourceId?.let {
                        Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    }
                    model.error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Text(
                stringResource(R.string.character_count, model.input.length, LibreTranslateApi.MAX_TRANSLATION_CHARS),
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            } else {
                Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(stringResource(R.string.file_translation_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.supported_formats),
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = { openFile.launch(supportedFileMimeTypes) },
                            enabled = !model.translatingFile,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(model.selectedFileName ?: stringResource(R.string.choose_file))
                        }
                        if (model.translatingFile) {
                            CircularProgressIndicator()
                            Text(stringResource(R.string.translating_file), style = MaterialTheme.typography.bodyMedium)
                        }
                        model.translatedFile?.let {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(onClick = { previewOpen = true }, modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.preview_file))
                                }
                                Button(
                                    onClick = { saveFile.launch(model.translatedFileName ?: "translated_file") },
                                    modifier = Modifier.weight(1f)
                                ) { Text(stringResource(R.string.save_translated_file)) }
                            }
                        }
                        model.fileError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UiLanguageDialog(
    selectedLanguage: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.interface_language), style = MaterialTheme.typography.titleSmall)
                uiLanguages.forEach { (tag, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(tag) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedLanguage == tag, onClick = { onSelect(tag) })
                        Text(label ?: stringResource(R.string.system_default), modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguagePicker(
    label: String,
    selected: String,
    choices: List<Language>,
    modifier: Modifier,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = {
            expanded = it
            if (!it) focusManager.clearFocus(force = true)
        },
        modifier = modifier
    ) {
        OutlinedTextField(
            value = choices.firstOrNull { it.code == selected }?.name ?: selected,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled = true).fillMaxWidth(),
            singleLine = true
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = {
            expanded = false
            focusManager.clearFocus(force = true)
        }) {
            choices.forEach { language ->
                DropdownMenuItem(
                    text = { Text(language.name) },
                    onClick = {
                        onSelect(language.code)
                        expanded = false
                        focusManager.clearFocus(force = true)
                    }
                )
            }
        }
    }
}
