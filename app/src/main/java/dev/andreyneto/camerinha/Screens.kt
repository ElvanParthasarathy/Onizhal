package dev.andreyneto.camerinha

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.util.TypedValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PanelEase = CubicBezierEasing(0.2f, 0f, 0f, 1f)

@Composable
internal fun rememberInitialFocus(vararg keys: Any?): FocusRequester {
    val requester = remember { FocusRequester() }
    LaunchedEffect(*keys) { runCatching { requester.requestFocus() } }
    return requester
}

enum class SettingsStart { List, Discovery, NewCamera }

private sealed interface SettingsRoute {
    data object Root : SettingsRoute
    data object Cameras : SettingsRoute
    data object AddCamera : SettingsRoute
    data object Discovery : SettingsRoute
    data class EditCamera(val camera: Camera, val returnTo: SettingsRoute = SettingsRoute.Cameras) : SettingsRoute
    data object AboutHub : SettingsRoute
    data object AboutApp : SettingsRoute
    data object AboutDeveloper : SettingsRoute
    data object Update : SettingsRoute
    data object Privacy : SettingsRoute
    data object Terms : SettingsRoute
    data object Licences : SettingsRoute
}

@Composable
private fun IconLabel(@DrawableRes icon: Int, text: String) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
    Spacer(Modifier.width(8.dp))
    ButtonText(text)
}

@Composable
fun EmptyScreen(onSearch: () -> Unit, onAdd: () -> Unit) {
    val focus = rememberInitialFocus()
    Box(
        modifier = Modifier.fillMaxSize().padding(horizontal = Safe.horizontal, vertical = Safe.vertical),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            EmptyState(
                icon = R.drawable.ic_videocam,
                title = stringResource(R.string.empty_title),
                body = stringResource(R.string.empty_body),
                centered = true,
            )
            Spacer(Modifier.height(28.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PrimaryPill(onClick = onSearch, modifier = Modifier.focusRequester(focus)) {
                    IconLabel(R.drawable.ic_search, stringResource(R.string.search_network))
                }
                PillButton(onClick = onAdd) { IconLabel(R.drawable.ic_add, stringResource(R.string.add_manually)) }
            }
        }
    }
}

/**
 * Multi-level Elvan TV Home–style edge-to-edge side panel with Udukkai's About/Legal/Update hub.
 */
@Composable
fun SettingsScreen(
    cameras: List<Camera>,
    onChange: (List<Camera>) -> Unit,
    start: SettingsStart = SettingsStart.List,
    onExit: () -> Unit,
    onStartConsumed: () -> Unit = {},
    onLanguageChanged: () -> Unit = {},
) {
    val initialRoute = when (start) {
        SettingsStart.Discovery -> SettingsRoute.Discovery
        SettingsStart.NewCamera -> SettingsRoute.EditCamera(Camera(name = "", url = ""), SettingsRoute.Root)
        SettingsStart.List -> SettingsRoute.Root
    }
    var route by remember { mutableStateOf<SettingsRoute>(initialRoute) }
    var exitOnBack by remember { mutableStateOf(start != SettingsStart.List) }
    var goingBack by remember { mutableStateOf(false) }
    val lastFocusedKey = remember { mutableStateMapOf<String, String>() }
    val rootScroll = rememberScrollState()
    val camerasScroll = rememberScrollState()
    val addCameraScroll = rememberScrollState()
    val aboutScroll = rememberScrollState()

    fun navigate(next: SettingsRoute, fromPage: String? = null, rowKey: String? = null) {
        if (fromPage != null && rowKey != null) lastFocusedKey[fromPage] = rowKey
        goingBack = false
        route = next
    }

    fun stepBack(to: SettingsRoute) {
        if (exitOnBack) {
            onExit()
            return
        }
        goingBack = true
        route = to
    }

    fun leaveStart() {
        if (exitOnBack) {
            exitOnBack = false
            onStartConsumed()
        }
    }

    DisposableEffect(Unit) { onDispose { Shortcut.learning = false } }

    AnimatedContent(
        targetState = route,
        transitionSpec = {
            val dir = if (goingBack) -1 else 1
            (slideInHorizontally(tween(240, easing = PanelEase)) { dir * it / 4 } + fadeIn(tween(180))) togetherWith
                (slideOutHorizontally(tween(200, easing = PanelEase)) { -dir * it / 5 } + fadeOut(tween(140)))
        },
        label = "settingsRoute",
    ) { current ->
        when (current) {
            SettingsRoute.Root -> RootSettingsPage(
                cameras = cameras,
                scrollState = rootScroll,
                initialFocusKey = lastFocusedKey["root"],
                onCameras = { navigate(SettingsRoute.Cameras, "root", "cameras") },
                onAddCamera = { navigate(SettingsRoute.AddCamera, "root", "add_camera") },
                onLanguageChanged = onLanguageChanged,
                onUpdate = { navigate(SettingsRoute.Update, "root", "update") },
                onAbout = { navigate(SettingsRoute.AboutHub, "root", "about") },
            )

            SettingsRoute.Cameras -> {
                BackHandler { stepBack(SettingsRoute.Root) }
                CamerasPage(
                    cameras = cameras,
                    scrollState = camerasScroll,
                    initialFocusKey = lastFocusedKey["cameras"],
                    onAdd = { navigate(SettingsRoute.AddCamera, "cameras", "add") },
                    onEdit = { navigate(SettingsRoute.EditCamera(it, SettingsRoute.Cameras), "cameras", it.id) },
                )
            }

            SettingsRoute.AddCamera -> {
                BackHandler { stepBack(SettingsRoute.Root) }
                AddCameraPage(
                    scrollState = addCameraScroll,
                    initialFocusKey = lastFocusedKey["add_camera"],
                    onSearch = { navigate(SettingsRoute.Discovery, "add_camera", "search") },
                    onManual = { navigate(SettingsRoute.EditCamera(Camera(name = "", url = ""), SettingsRoute.AddCamera), "add_camera", "manual") },
                )
            }

            SettingsRoute.Discovery -> {
                BackHandler { stepBack(SettingsRoute.AddCamera) }
                DiscoveryScreen(
                    existingCameras = cameras,
                    onFound = { cam ->
                        leaveStart()
                        navigate(SettingsRoute.EditCamera(cam, SettingsRoute.Cameras))
                    },
                    onAddAll = { added ->
                        val existingHosts = cameras.mapNotNull { RtspAddress.parse(it.url)?.host }.toSet()
                        val unique = added.filter { RtspAddress.parse(it.url)?.host !in existingHosts }
                        if (unique.isNotEmpty()) onChange(cameras + unique)
                        leaveStart()
                        goingBack = false
                        route = SettingsRoute.Cameras
                    },
                )
            }

            is SettingsRoute.EditCamera -> {
                val isNew = cameras.none { it.id == current.camera.id }
                var draft by remember(current.camera.id) { mutableStateOf(current.camera) }
                BackHandler { stepBack(current.returnTo) }
                CameraForm(
                    camera = draft,
                    cameras = cameras,
                    isNew = isNew,
                    onEdit = { draft = it },
                    onMove = { delta ->
                        val idx = cameras.indexOfFirst { it.id == draft.id }
                        val target = idx + delta
                        if (idx >= 0 && target in cameras.indices) {
                            val list = cameras.toMutableList()
                            val item = list.removeAt(idx)
                            list.add(target, item)
                            onChange(list)
                        }
                    },
                    onSave = {
                        onChange(if (isNew) cameras + draft else cameras.map { if (it.id == draft.id) draft else it })
                        leaveStart()
                        goingBack = true
                        route = SettingsRoute.Cameras
                    },
                    onDelete = {
                        onChange(cameras.filterNot { it.id == draft.id })
                        leaveStart()
                        goingBack = true
                        route = SettingsRoute.Cameras
                    },
                    onCancel = { stepBack(current.returnTo) },
                )
            }

            SettingsRoute.AboutHub -> {
                BackHandler { stepBack(SettingsRoute.Root) }
                AboutHubPage(
                    scrollState = aboutScroll,
                    initialFocusKey = lastFocusedKey["about"],
                    onAboutApp = { navigate(SettingsRoute.AboutApp, "about", "about_app") },
                    onDeveloper = { navigate(SettingsRoute.AboutDeveloper, "about", "developer") },
                    onPrivacy = { navigate(SettingsRoute.Privacy, "about", "privacy") },
                    onTerms = { navigate(SettingsRoute.Terms, "about", "terms") },
                    onLicences = { navigate(SettingsRoute.Licences, "about", "licences") },
                )
            }

            SettingsRoute.Update -> {
                BackHandler { stepBack(SettingsRoute.Root) }
                SoftwareUpdatePage()
            }

            SettingsRoute.AboutApp -> {
                BackHandler { stepBack(SettingsRoute.AboutHub) }
                AboutAppPage()
            }

            SettingsRoute.AboutDeveloper -> {
                BackHandler { stepBack(SettingsRoute.AboutHub) }
                AboutDeveloperPage()
            }

            SettingsRoute.Privacy -> {
                BackHandler { stepBack(SettingsRoute.AboutHub) }
                LegalDocPage(
                    title = stringResource(R.string.privacy_title),
                    sections = listOf(
                        stringResource(R.string.privacy_local_h) to stringResource(R.string.privacy_local_b),
                        stringResource(R.string.privacy_ads_h) to stringResource(R.string.privacy_ads_b),
                        stringResource(R.string.privacy_updates_h) to stringResource(R.string.privacy_updates_b),
                    ),
                )
            }

            SettingsRoute.Terms -> {
                BackHandler { stepBack(SettingsRoute.AboutHub) }
                LegalDocPage(
                    title = stringResource(R.string.terms_title),
                    sections = listOf(
                        stringResource(R.string.terms_use_h) to stringResource(R.string.terms_use_b),
                        stringResource(R.string.terms_warranty_h) to stringResource(R.string.terms_warranty_b),
                    ),
                )
            }

            SettingsRoute.Licences -> {
                BackHandler { stepBack(SettingsRoute.AboutHub) }
                LegalDocPage(
                    title = stringResource(R.string.oss_label),
                    sections = listOf(
                        stringResource(R.string.licences_cam_h) to stringResource(R.string.licences_cam_b),
                        stringResource(R.string.licences_rtsp_h) to stringResource(R.string.licences_rtsp_b),
                        stringResource(R.string.licences_core_h) to stringResource(R.string.licences_core_b),
                    ),
                )
            }
        }
    }
}

@Composable
private fun RootSettingsPage(
    cameras: List<Camera>,
    scrollState: ScrollState,
    initialFocusKey: String? = null,
    onCameras: () -> Unit,
    onAddCamera: () -> Unit,
    onLanguageChanged: () -> Unit,
    onUpdate: () -> Unit,
    onAbout: () -> Unit,
) {
    val context = LocalContext.current
    val focusCameras = remember { FocusRequester() }
    val focusAdd = remember { FocusRequester() }
    val focusUpdate = remember { FocusRequester() }
    val focusAbout = remember { FocusRequester() }
    LaunchedEffect(initialFocusKey) {
        withFrameNanos { }
        val target = when (initialFocusKey) {
            "add_camera" -> focusAdd
            "update" -> focusUpdate
            "about" -> focusAbout
            else -> focusCameras
        }
        runCatching { target.requestFocus() }
    }
    val isPlay = remember { UpdateChecker.isPlayStoreChannel(context) }
    var updateStatus by remember {
        mutableStateOf(
            if (isPlay) context.getString(R.string.update_play, BuildConfig.VERSION_NAME)
            else "v${BuildConfig.VERSION_NAME} · ${UpdateChecker.sourceLabel(context)}"
        )
    }
    LaunchedEffect(Unit) {
        if (!isPlay) {
            runCatching { withContext(Dispatchers.IO) { UpdateChecker.check(context, force = false) } }
                .onSuccess { info ->
                    val hasNew = if (info.versionCode > 0) info.versionCode > BuildConfig.VERSION_CODE
                    else UpdateChecker.isNewer(info.versionName)
                    if (hasNew) updateStatus = context.getString(R.string.update_available, info.versionName, BuildConfig.VERSION_NAME)
                }
        }
    }

    val langCode = LocaleHelper.get(context)
    val langLabel = when (langCode) {
        "en" -> "English"
        "ta" -> "தமிழ்"
        else -> stringResource(R.string.language_system)
    }

    TwoPane(title = stringResource(R.string.settings_title), body = null, scrollState = scrollState) {
        SettingsRow(
            icon = R.drawable.ic_videocam,
            label = stringResource(R.string.menu_cameras),
            value = stringResource(R.string.menu_cameras_count, cameras.size),
            showChevron = true,
            onClick = onCameras,
            modifier = Modifier.focusRequester(focusCameras),
        )
        SettingsRow(
            icon = R.drawable.ic_add,
            label = stringResource(R.string.menu_add_camera),
            value = null,
            showChevron = true,
            onClick = onAddCamera,
            modifier = Modifier.focusRequester(focusAdd),
        )
        PanelDivider()
        SettingsRow(
            icon = R.drawable.ic_edit,
            label = stringResource(R.string.language_label),
            value = langLabel,
            showChevron = true,
            onClick = {
                val codes = listOf("", "en", "ta")
                chooseOne(
                    context,
                    title = context.getString(R.string.language_label),
                    items = listOf(context.getString(R.string.language_system), "English", "தமிழ்"),
                    checked = codes.indexOf(langCode).coerceAtLeast(0),
                ) { idx ->
                    val next = codes[idx]
                    if (next != langCode) {
                        LocaleHelper.set(context, next)
                        onLanguageChanged()
                    }
                }
            },
        )
        SettingsRow(
            icon = R.drawable.ic_settings_remote,
            label = stringResource(R.string.shortcut_label),
            value = when {
                !Shortcut.connected -> stringResource(R.string.shortcut_unavailable)
                Shortcut.learning -> stringResource(R.string.shortcut_learning)
                Shortcut.keyCode == 0 -> stringResource(R.string.shortcut_unset)
                else -> stringResource(R.string.shortcut_set, KeyEvent.keyCodeToString(Shortcut.keyCode).removePrefix("KEYCODE_"))
            },
            active = Shortcut.learning,
            onClick = { if (Shortcut.connected) Shortcut.learning = !Shortcut.learning },
        )
        SettingsRow(
            icon = R.drawable.ic_update,
            label = stringResource(R.string.menu_software_update),
            value = updateStatus,
            showChevron = true,
            onClick = onUpdate,
            modifier = Modifier.focusRequester(focusUpdate),
        )
        SettingsRow(
            icon = R.drawable.ic_info,
            label = stringResource(R.string.menu_about),
            value = stringResource(R.string.menu_about_sub, BuildConfig.VERSION_NAME),
            showChevron = true,
            onClick = onAbout,
            modifier = Modifier.focusRequester(focusAbout),
        )
    }
}

@Composable
private fun CamerasPage(
    cameras: List<Camera>,
    scrollState: ScrollState,
    initialFocusKey: String? = null,
    onAdd: () -> Unit,
    onEdit: (Camera) -> Unit,
) {
    val addFocus = remember { FocusRequester() }
    val rowFocus = remember(cameras) { cameras.associate { it.id to FocusRequester() } }
    LaunchedEffect(initialFocusKey, cameras) {
        withFrameNanos { }
        val target = rowFocus[initialFocusKey] ?: addFocus
        runCatching { target.requestFocus() }
    }
    TwoPane(title = stringResource(R.string.menu_cameras), body = null, scrollState = scrollState) {
        SettingsRow(
            icon = R.drawable.ic_add,
            label = stringResource(R.string.menu_add_camera),
            value = null,
            showChevron = true,
            onClick = onAdd,
            modifier = Modifier.focusRequester(addFocus),
        )
        PanelDivider()
        if (cameras.isEmpty()) {
            InfoText(stringResource(R.string.cameras_none))
        } else {
            cameras.forEach { camera ->
                val host = RtspAddress.parse(camera.url)?.host.orEmpty()
                val subtitle = listOfNotNull(
                    host.ifBlank { null },
                    camera.model.ifBlank { null },
                    if (camera.ptz) "PTZ" else null,
                ).joinToString(" · ").ifBlank { maskPassword(camera.url) }
                SettingsRow(
                    icon = R.drawable.ic_videocam,
                    label = camera.name,
                    value = subtitle,
                    statusDotColor = Tones.liveGreen,
                    showChevron = true,
                    onClick = { onEdit(camera) },
                    modifier = Modifier.focusRequester(rowFocus[camera.id] ?: addFocus),
                )
            }
        }
    }
}

@Composable
private fun AddCameraPage(
    scrollState: ScrollState,
    initialFocusKey: String? = null,
    onSearch: () -> Unit,
    onManual: () -> Unit,
) {
    val focusSearch = remember { FocusRequester() }
    val focusManual = remember { FocusRequester() }
    LaunchedEffect(initialFocusKey) {
        withFrameNanos { }
        val target = if (initialFocusKey == "manual") focusManual else focusSearch
        runCatching { target.requestFocus() }
    }
    TwoPane(title = stringResource(R.string.menu_add_camera), body = null, scrollState = scrollState) {
        SettingsRow(
            icon = R.drawable.ic_search,
            label = stringResource(R.string.search_network),
            value = stringResource(R.string.add_all_sub),
            showChevron = true,
            onClick = onSearch,
            modifier = Modifier.focusRequester(focusSearch),
        )
        SettingsRow(
            icon = R.drawable.ic_add,
            label = stringResource(R.string.add_manually),
            value = null,
            showChevron = true,
            onClick = onManual,
            modifier = Modifier.focusRequester(focusManual),
        )
    }
}

@Composable
private fun AboutHubPage(
    scrollState: ScrollState,
    initialFocusKey: String? = null,
    onAboutApp: () -> Unit,
    onDeveloper: () -> Unit,
    onPrivacy: () -> Unit,
    onTerms: () -> Unit,
    onLicences: () -> Unit,
) {
    val focusApp = remember { FocusRequester() }
    val focusDev = remember { FocusRequester() }
    val focusPrivacy = remember { FocusRequester() }
    val focusTerms = remember { FocusRequester() }
    val focusLicences = remember { FocusRequester() }
    LaunchedEffect(initialFocusKey) {
        withFrameNanos { }
        val target = when (initialFocusKey) {
            "developer" -> focusDev
            "privacy" -> focusPrivacy
            "terms" -> focusTerms
            "licences" -> focusLicences
            else -> focusApp
        }
        runCatching { target.requestFocus() }
    }
    TwoPane(title = stringResource(R.string.menu_about), body = null, scrollState = scrollState) {
        SettingsRow(
            icon = R.drawable.ic_info,
            label = stringResource(R.string.about_app_title),
            value = stringResource(R.string.about_app_desc),
            showChevron = true,
            onClick = onAboutApp,
            modifier = Modifier.focusRequester(focusApp),
        )
        SettingsRow(
            icon = R.drawable.ic_person,
            label = stringResource(R.string.about_dev_title),
            value = stringResource(R.string.about_dev_desc),
            showChevron = true,
            onClick = onDeveloper,
            modifier = Modifier.focusRequester(focusDev),
        )
        PanelDivider()
        SettingsRow(
            icon = R.drawable.ic_shield,
            label = stringResource(R.string.privacy_title),
            value = stringResource(R.string.privacy_desc),
            showChevron = true,
            onClick = onPrivacy,
            modifier = Modifier.focusRequester(focusPrivacy),
        )
        SettingsRow(
            icon = R.drawable.ic_description,
            label = stringResource(R.string.terms_title),
            value = stringResource(R.string.terms_desc),
            showChevron = true,
            onClick = onTerms,
            modifier = Modifier.focusRequester(focusTerms),
        )
        SettingsRow(
            icon = R.drawable.ic_code,
            label = stringResource(R.string.oss_label),
            value = stringResource(R.string.oss_value),
            showChevron = true,
            onClick = onLicences,
            modifier = Modifier.focusRequester(focusLicences),
        )
    }
}

@Composable
private fun SoftwareUpdatePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val first = rememberInitialFocus()
    val isPlay = remember { UpdateChecker.isPlayStoreChannel(context) }
    var busy by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<UpdateInfo?>(null) }
    var statusText by remember {
        mutableStateOf(
            if (isPlay) context.getString(R.string.update_play, BuildConfig.VERSION_NAME)
            else context.getString(R.string.update_checking)
        )
    }
    var actionSub by remember {
        mutableStateOf(if (isPlay) "Managed by Google Play" else "Checking GitHub Releases…")
    }

    fun runCheck() {
        if (isPlay || busy) return
        busy = true
        statusText = context.getString(R.string.update_checking)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { UpdateChecker.check(context, force = true) } }
            busy = false
            result.onSuccess { info ->
                val hasNew = if (info.versionCode > 0) info.versionCode > BuildConfig.VERSION_CODE
                else UpdateChecker.isNewer(info.versionName)
                if (hasNew) {
                    found = info
                    statusText = context.getString(R.string.update_available, info.versionName, BuildConfig.VERSION_NAME)
                    actionSub = "Tap OK to download APK"
                } else {
                    found = null
                    statusText = context.getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME)
                    actionSub = "Tap OK to check again"
                }
            }.onFailure {
                statusText = context.getString(R.string.update_error, it.message ?: "failed")
                actionSub = "Tap OK to retry"
            }
        }
    }

    LaunchedEffect(Unit) { if (!isPlay) runCheck() }

    TwoPane(title = stringResource(R.string.menu_software_update), body = null) {
        SettingsRow(
            icon = R.drawable.ic_info,
            label = stringResource(R.string.fact_version),
            value = "v${BuildConfig.VERSION_NAME} · ${UpdateChecker.sourceLabel(context)}",
            onClick = {},
        )
        SettingsRow(
            icon = R.drawable.ic_update,
            label = stringResource(R.string.menu_software_update),
            value = statusText,
            onClick = {},
        )
        val ready = found
        SettingsRow(
            icon = R.drawable.ic_update,
            label = if (ready != null) "Download & install v${ready.versionName}" else "Check for updates",
            value = actionSub,
            onClick = {
                if (isPlay || busy) return@SettingsRow
                if (ready != null && ready.apkUrl.isNotBlank()) {
                    busy = true
                    actionSub = context.getString(R.string.update_downloading, ready.versionName, 0)
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching {
                                UpdateChecker.downloadAndInstall(context, ready.apkUrl) { pct ->
                                    androidx.core.content.ContextCompat.getMainExecutor(context).execute {
                                        actionSub = context.getString(R.string.update_downloading, ready.versionName, pct)
                                    }
                                }
                            }
                        }
                        busy = false
                        actionSub = res.fold(
                            onSuccess = { launched ->
                                context.getString(if (launched) R.string.update_installing else R.string.update_permission)
                            },
                            onFailure = { context.getString(R.string.update_error, it.message ?: "failed") },
                        )
                    }
                } else {
                    runCheck()
                }
            },
            modifier = Modifier.focusRequester(first),
        )
        if (ready != null && ready.notes.isNotBlank()) {
            PanelDivider()
            DocSection(
                "What's new in v${ready.versionName}",
                ready.notes.replace("### ", "").replace("- ", "• "),
            )
        }
    }
}

@Composable
private fun AboutAppPage() {
    val context = LocalContext.current
    val first = rememberInitialFocus()
    TwoPane(title = stringResource(R.string.app_name), body = "v${BuildConfig.VERSION_NAME}") {
        SettingsRow(
            icon = R.drawable.ic_info,
            label = stringResource(R.string.fact_version),
            value = BuildConfig.VERSION_NAME,
            onClick = {},
            modifier = Modifier.focusRequester(first),
        )
        SettingsRow(icon = R.drawable.ic_code, label = stringResource(R.string.fact_build), value = BuildConfig.VERSION_CODE.toString(), onClick = {})
        SettingsRow(icon = R.drawable.ic_description, label = stringResource(R.string.fact_package), value = context.packageName, onClick = {})
        SettingsRow(icon = R.drawable.ic_update, label = stringResource(R.string.fact_source), value = UpdateChecker.sourceLabel(context), onClick = {})
        SettingsRow(icon = R.drawable.ic_person, label = stringResource(R.string.fact_maker), value = stringResource(R.string.fact_maker_value), onClick = {})
        PanelDivider()
        DocSection(stringResource(R.string.what_it_does_heading), stringResource(R.string.what_it_does_body))
    }
}

@Composable
private fun AboutDeveloperPage() {
    val first = rememberInitialFocus()
    TwoPane(title = stringResource(R.string.about_dev_title), body = stringResource(R.string.about_dev_desc)) {
        SettingsRow(
            icon = R.drawable.ic_person,
            label = stringResource(R.string.dev_heading),
            value = "P. Jaiprakash",
            onClick = {},
            modifier = Modifier.focusRequester(first),
        )
        PanelDivider()
        DocSection(stringResource(R.string.dev_heading), stringResource(R.string.dev_body))
    }
}

@Composable
private fun LegalDocPage(title: String, sections: List<Pair<String, String>>) {
    val first = rememberInitialFocus()
    TwoPane(title = title, body = null) {
        sections.forEachIndexed { index, (heading, body) ->
            if (index == 0) {
                Box(Modifier.focusRequester(first)) { DocSection(heading, body) }
            } else {
                DocSection(heading, body)
            }
        }
    }
}

/** Finds ONVIF cameras via WS-Discovery + /24 subnet sweep, with one-tap Add All. */
@Composable
private fun DiscoveryScreen(
    existingCameras: List<Camera>,
    onFound: (Camera) -> Unit,
    onAddAll: (List<Camera>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<OnvifDevice>?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var subnet by remember { mutableStateOf(Onvif.defaultSubnetPrefix()) }
    var forceSubnet by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var username by remember { mutableStateOf(BuildConfig.ONVIF_USER) }
    var password by remember { mutableStateOf(BuildConfig.ONVIF_PASSWORD) }

    val existingHosts = remember(existingCameras) {
        existingCameras.mapNotNull { RtspAddress.parse(it.url)?.host }.toSet()
    }

    LaunchedEffect(round, forceSubnet, subnet) {
        status = null
        error = null
        devices = null
        val multi = if (forceSubnet) emptyList() else withContext(Dispatchers.IO) {
            runCatching { Onvif.discover(context) }.getOrDefault(emptyList())
        }
        val merged = LinkedHashMap<String, OnvifDevice>()
        multi.forEach { merged[it.host] = it }
        if (forceSubnet || multi.isEmpty()) {
            status = context.getString(R.string.scanning_subnet, subnet)
            val swept = withContext(Dispatchers.IO) {
                runCatching { Onvif.discoverSubnet(context, subnet) }.getOrDefault(emptyList())
            }
            swept.forEach { merged.putIfAbsent(it.host, it) }
            status = null
        }
        devices = merged.values.sortedBy { Onvif.ipKey(it.host) }
    }

    fun buildCamera(device: OnvifDevice, details: OnvifDetails): Camera {
        val main = details.streams.first().url
        val displayName = listOf(details.manufacturer, details.model)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { device.name }
        return Camera(
            name = "$displayName ${device.host.substringAfterLast('.')}",
            url = main,
            subUrl = details.streams.lighterThan(main)?.url.orEmpty(),
            streams = details.streams,
            manufacturer = details.manufacturer,
            model = details.model,
            firmware = details.firmware,
            serial = details.serial,
            hardwareId = details.hardwareId,
            ptz = details.ptz,
            profileG = details.profileG,
            snapshotUrl = details.snapshotUrl,
            onvifUrl = device.serviceUrl,
        )
    }

    fun connect(device: OnvifDevice) {
        error = null
        status = context.getString(R.string.querying, device.host)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Onvif.inspect(device, username, password) } }
            status = null
            result.onSuccess { details -> onFound(buildCamera(device, details)) }
                .onFailure {
                    val reason = (it as? OnvifException)?.let { e -> context.getString(e.messageId, *e.args) }
                        ?: it.message ?: context.getString(R.string.failed)
                    error = "${device.host}: $reason"
                }
        }
    }

    fun connectAll(targets: List<OnvifDevice>) {
        error = null
        status = context.getString(R.string.adding_cameras, targets.size)
        scope.launch {
            val results = withContext(Dispatchers.IO) {
                targets.map { dev ->
                    async {
                        runCatching { Onvif.inspect(dev, username, password) }
                            .getOrNull()?.let { buildCamera(dev, it) }
                    }
                }.awaitAll().filterNotNull()
            }
            status = null
            if (results.isEmpty()) {
                error = context.getString(R.string.wrong_login)
            } else {
                onAddAll(results)
            }
        }
    }

    val again = rememberInitialFocus()
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(devices) { if (!devices.isNullOrEmpty()) runCatching { firstFocus.requestFocus() } }

    TwoPane(title = stringResource(R.string.search_network), body = null) {
        val list = devices
        when {
            list == null -> PlaceholderRow(R.drawable.ic_search, status ?: stringResource(R.string.searching))
            list.isEmpty() -> InfoText(stringResource(R.string.none_found))
            else -> {
                val newDevices = list.filter { it.host !in existingHosts }
                if (newDevices.size > 1) {
                    SettingsRow(
                        icon = R.drawable.ic_add,
                        label = stringResource(R.string.add_all_found, newDevices.size),
                        value = stringResource(R.string.add_all_sub),
                        modifier = Modifier.focusRequester(firstFocus),
                        onClick = {
                            promptText(context, context.getString(R.string.username_for, "${newDevices.size} cams"), username, uri = true) { user ->
                                username = user
                                promptText(context, context.getString(R.string.password_for, "${newDevices.size} cams"), password, uri = true) { pass ->
                                    password = pass
                                    connectAll(newDevices)
                                }
                            }
                        },
                    )
                    PanelDivider()
                }
                list.forEachIndexed { i, device ->
                    val added = device.host in existingHosts
                    val subtitle = buildString {
                        append(device.host)
                        if (added) append(" · ").append(context.getString(R.string.already_added))
                        else if (device.openPorts.isNotEmpty()) append(" · ").append(device.openPorts.joinToString(", "))
                    }
                    SettingsRow(
                        icon = R.drawable.ic_videocam,
                        label = device.name,
                        value = subtitle,
                        statusDotColor = if (added) Tones.liveGreen else null,
                        modifier = if (newDevices.size <= 1 && i == 0) Modifier.focusRequester(firstFocus) else Modifier,
                        onClick = {
                            promptText(context, context.getString(R.string.username_for, device.host), username, uri = true) { user ->
                                username = user
                                promptText(context, context.getString(R.string.password_for, device.host), password, uri = true) { pass ->
                                    password = pass
                                    connect(device)
                                }
                            }
                        },
                    )
                }
            }
        }
        if (devices != null) status?.let { InfoText(it) }
        error?.let { ErrorNote(it) }
        PanelDivider()
        SettingsRow(
            icon = R.drawable.ic_search,
            label = stringResource(R.string.search_again),
            value = null,
            onClick = { forceSubnet = false; round++ },
            modifier = Modifier.focusRequester(again),
        )
        SettingsRow(
            icon = R.drawable.ic_search,
            label = stringResource(R.string.scan_subnet),
            value = subnet,
            onClick = {
                promptText(context, context.getString(R.string.prompt_subnet), subnet, uri = true) { entered ->
                    val clean = entered.trim().removeSuffix(".")
                    if (Onvif.isPrivatePrefix(clean)) {
                        subnet = clean
                        forceSubnet = true
                        round++
                    } else {
                        error = "Invalid private /24 prefix: $entered"
                    }
                }
            },
        )
    }
}

@Composable
private fun CameraForm(
    camera: Camera,
    cameras: List<Camera>,
    isNew: Boolean,
    onEdit: (Camera) -> Unit,
    onMove: (Int) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = rememberInitialFocus()
    val valid = camera.name.isNotBlank() && Regex("rtsps?://.+").matches(camera.url)
    val latest by rememberUpdatedState(camera)
    var finding by remember { mutableStateOf(false) }
    var findStatus by remember { mutableStateOf<String?>(null) }
    var findError by remember { mutableStateOf<String?>(null) }

    fun typeMain() = promptText(context, context.getString(R.string.prompt_url), camera.url.ifBlank { "rtsp://" }, uri = true) { onEdit(latest.copy(url = it)) }
    fun typeSub() = promptText(context, context.getString(R.string.prompt_sub), camera.subUrl.ifBlank { "rtsp://" }, uri = true) { onEdit(latest.copy(subUrl = if (it == "rtsp://") "" else it)) }

    fun findStreams() {
        val url = camera.url
        val host = RtspAddress.parse(url)?.host ?: return
        finding = true
        findError = null
        findStatus = context.getString(R.string.finding_streams, host)
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { StreamFinder.find(url) } }
            finding = false
            result.onSuccess { streams ->
                val now = latest
                if (now.url != url) {
                    findStatus = null
                    return@onSuccess
                }
                val sub = now.subUrl.ifBlank { streams.lighterThan(url)?.url.orEmpty() }
                findStatus = context.getString(R.string.streams_found, streams.size)
                onEdit(now.copy(streams = streams, subUrl = sub))
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) return@onFailure
                findStatus = null
                val reason = (it as? OnvifException)?.let { e -> context.getString(e.messageId, *e.args) }
                    ?: it.message ?: context.getString(R.string.failed)
                findError = "$host: $reason"
            }
        }
    }

    val index = cameras.indexOfFirst { it.id == camera.id }
    TwoPane(
        title = stringResource(if (isNew) R.string.new_camera else R.string.edit_camera),
        body = camera.detailSummary.ifBlank { null },
    ) {
        FieldRow(
            label = stringResource(R.string.field_name),
            value = camera.name.ifBlank { stringResource(R.string.name_placeholder) },
            placeholder = camera.name.isBlank(),
            modifier = Modifier.focusRequester(focus),
            onClick = { promptText(context, context.getString(R.string.field_name), camera.name, uri = false) { onEdit(camera.copy(name = it)) } },
        )
        val options = camera.streams
        FieldRow(
            label = stringResource(R.string.field_url),
            choice = options.isNotEmpty(),
            value = streamText(context, options, camera.url).ifBlank { stringResource(R.string.url_placeholder) },
            placeholder = camera.url.isBlank(),
            onClick = {
                if (options.isEmpty()) typeMain()
                else chooseOne(
                    context,
                    title = context.getString(R.string.prompt_url),
                    items = options.map { describeStream(context, it) } + context.getString(R.string.stream_type_address),
                    checked = options.indexOfFirst { it.url == camera.url },
                ) { i -> if (i < options.size) onEdit(latest.copy(url = options[i].url)) else typeMain() }
            },
        )
        FieldRow(
            label = stringResource(R.string.field_sub),
            choice = options.isNotEmpty(),
            value = streamText(context, options, camera.subUrl).ifBlank { stringResource(R.string.sub_placeholder) },
            placeholder = camera.subUrl.isBlank(),
            onClick = {
                if (options.isEmpty()) typeSub()
                else chooseOne(
                    context,
                    title = context.getString(R.string.prompt_sub),
                    items = listOf(context.getString(R.string.stream_none)) +
                        options.map { describeStream(context, it) } +
                        context.getString(R.string.stream_type_address),
                    checked = if (camera.subUrl.isBlank()) 0 else options.indexOfFirst { it.url == camera.subUrl }.let { if (it < 0) -1 else it + 1 },
                ) { i ->
                    when {
                        i == 0 -> onEdit(latest.copy(subUrl = ""))
                        i <= options.size -> onEdit(latest.copy(subUrl = options[i - 1].url))
                        else -> typeSub()
                    }
                }
            },
        )
        if (options.isEmpty() && Regex("rtsps?://.+").matches(camera.url)) {
            SettingsRow(
                icon = R.drawable.ic_search,
                label = stringResource(R.string.find_streams),
                value = stringResource(R.string.find_streams_body),
                onClick = { if (!finding) findStreams() },
            )
        }
        findStatus?.let { InfoText(it) }
        findError?.let { ErrorNote(it) }

        if (!isNew && index >= 0 && cameras.size > 1) {
            PanelDivider()
            if (index > 0) SettingsRow(icon = R.drawable.ic_chevron_left, label = stringResource(R.string.move_up), value = null, onClick = { onMove(-1) })
            if (index < cameras.lastIndex) SettingsRow(icon = R.drawable.ic_chevron_right, label = stringResource(R.string.move_down), value = null, onClick = { onMove(1) })
        }

        PanelDivider()
        if (!valid) InfoText(stringResource(R.string.form_incomplete))
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PrimaryPill(onClick = onSave, enabled = valid) { ButtonText(stringResource(R.string.save)) }
            PillButton(onClick = onCancel) { ButtonText(stringResource(R.string.cancel)) }
        }
        if (!isNew) {
            var armed by remember { mutableStateOf(false) }
            Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                PillButton(
                    onClick = { if (armed) onDelete() else armed = true },
                    destructive = true,
                    modifier = Modifier.onFocusChanged { if (!it.isFocused) armed = false },
                ) {
                    IconLabel(R.drawable.ic_delete, stringResource(if (armed) R.string.delete_confirm else R.string.delete))
                }
            }
        }
    }
}

private fun streamText(context: Context, options: List<StreamOption>, url: String): String =
    options.firstOrNull { it.url == url }?.let { describeStream(context, it) } ?: maskPassword(url)

private fun describeStream(context: Context, option: StreamOption): String {
    val path = RtspAddress.parse(option.url)?.rest?.removePrefix("/")?.ifEmpty { "/" } ?: maskPassword(option.url)
    return listOfNotNull(
        if (option.area > 0) "${option.width} × ${option.height}" else null,
        option.encoding.takeIf { it.isNotBlank() },
        option.fps.takeIf { it > 0 }?.let { "${it}fps" },
        path,
        if (option.label == StreamOption.DETECTED) context.getString(R.string.stream_detected) else null,
    ).joinToString(" · ")
}

private fun chooseOne(context: Context, title: String, items: List<String>, checked: Int, onChoose: (Int) -> Unit) {
    val dialog = AlertDialog.Builder(context, R.style.ThemeOverlay_Camerinha_Dialog_List)
        .setTitle(title)
        .setSingleChoiceItems(items.toTypedArray(), checked) { d, which ->
            d.dismiss()
            onChoose(which)
        }
        .setNegativeButton(R.string.cancel, null)
        .create()
    dialog.show()
    if (checked >= 0) dialog.listView?.setSelection(checked)
}

private fun promptText(context: Context, title: String, initial: String, uri: Boolean, onResult: (String) -> Unit) {
    val builder = AlertDialog.Builder(context, R.style.ThemeOverlay_Camerinha_Dialog)
    val themed = builder.context
    val density = themed.resources.displayMetrics.density
    fun px(dp: Int) = (dp * density).toInt()
    val input = EditText(themed).apply {
        setText(initial)
        setSelection(initial.length)
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or
            (if (uri) InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        imeOptions = EditorInfo.IME_ACTION_DONE
        background = themed.getDrawable(R.drawable.field_background)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
    }
    val frame = FrameLayout(themed).apply {
        setPadding(px(24), px(12), px(24), px(4))
        addView(input, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val dialog = builder
        .setTitle(title)
        .setView(frame)
        .setPositiveButton(android.R.string.ok) { _, _ -> onResult(input.text.toString().trim()) }
        .setNegativeButton(R.string.cancel, null)
        .create()
    input.setOnEditorActionListener { _, actionId, _ ->
        if (actionId == EditorInfo.IME_ACTION_DONE) {
            onResult(input.text.toString().trim())
            dialog.dismiss()
            true
        } else false
    }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    dialog.show()
    input.requestFocus()
}
