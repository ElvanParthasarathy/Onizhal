package dev.andreyneto.camerinha

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.util.TypedValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native-Views controller for all Onizhal Settings pages inside [SettingsPanelView]:
 * - Zero divider lines (matches Iyal TV Home).
 * - Inline Language picker page with checkmarks & live in-place switching (no popup AlertDialog).
 * - Iyal TV row order: Cameras -> Add camera -> Remote shortcut -> App language -> Software update -> About.
 * - Directional swap animations (forward slides left, Back slides right).
 */
class SettingsController(
    private val activity: Activity,
    private val panel: SettingsPanelView,
    private val getCameras: () -> List<Camera>,
    private val setCameras: (List<Camera>) -> Unit,
    private val getGridAudio: () -> Boolean,
    private val setGridAudio: (Boolean) -> Unit,
    private val onExit: () -> Unit,
    private val onLanguageChanged: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lastFocus = HashMap<String, String>()
    private var route: Route = Route.Root
    private var exitOnBack = false
    private var discovered: List<OnvifDevice> = emptyList()
    private var subnet: String = Onvif.defaultSubnetPrefix()
    private var username: String = BuildConfig.ONVIF_USER
    private var password: String = BuildConfig.ONVIF_PASSWORD
    private var cachedUpdate: UpdateInfo? = null
    private var tileIndex = 0

    sealed interface Route {
        data object Root : Route
        data object Audio : Route
        data object ShortcutKey : Route
        data object Cameras : Route
        data object AddCamera : Route
        data object Discovery : Route
        data object Language : Route
        data class EditCamera(val camera: Camera, val returnTo: Route) : Route
        data object AboutHub : Route
        data object AboutApp : Route
        data object AboutDeveloper : Route
        data object Update : Route
        data object Privacy : Route
        data object Terms : Route
        data object Licences : Route
    }

    init {
        panel.onBack = { goBack() }
        Shortcut.onChanged = { if (route == Route.ShortcutKey) render(animate = false, forward = false) }
    }

    fun start(startAtDiscovery: Boolean = false, startNewCamera: Boolean = false) {
        when {
            startAtDiscovery -> { exitOnBack = true; route = Route.Discovery }
            startNewCamera -> { exitOnBack = true; route = Route.EditCamera(Camera(name = "", url = ""), Route.Root) }
            else -> { exitOnBack = false; route = Route.Root }
        }
        render(animate = false, forward = true)
    }

    fun dispose() {
        Shortcut.learning = false
        Shortcut.onChanged = null
        scope.cancel()
    }

    private fun navigate(next: Route, fromPage: String? = null, forward: Boolean = true) {
        if (fromPage != null) panel.focusedRowKey()?.let { lastFocus[fromPage] = it }
        route = next
        render(animate = true, forward = forward)
    }

    private fun goBack() {
        if (Shortcut.learning) {
            Shortcut.learning = false
            if (route == Route.ShortcutKey) { render(animate = false, forward = false); return }
        }
        when (val r = route) {
            Route.Root -> onExit()
            Route.Cameras, Route.AddCamera -> if (exitOnBack) onExit() else navigate(Route.Root, forward = false)
            Route.Audio, Route.ShortcutKey, Route.Language, Route.AboutHub, Route.Update -> navigate(Route.Root, forward = false)
            Route.Discovery -> if (exitOnBack) onExit() else navigate(Route.AddCamera, forward = false)
            is Route.EditCamera -> if (exitOnBack) onExit() else navigate(r.returnTo, forward = false)
            Route.AboutApp, Route.AboutDeveloper, Route.Privacy, Route.Terms, Route.Licences ->
                navigate(Route.AboutHub, forward = false)
        }
    }

    private fun render(animate: Boolean, forward: Boolean) {
        when (val r = route) {
            Route.Root -> showRoot()
            Route.Audio -> showAudio(animate, forward)
            Route.ShortcutKey -> showShortcut(animate, forward)
            Route.Cameras -> showCameras(animate, forward)
            Route.AddCamera -> showAddCamera(animate, forward)
            Route.Discovery -> showDiscovery(forceSubnet = false, animate = animate, forward = forward)
            Route.Language -> showLanguage(animate, forward)
            is Route.EditCamera -> showEdit(r.camera, r.returnTo, animate, forward)
            Route.AboutHub -> showAboutHub(animate, forward)
            Route.AboutApp -> showAboutApp(animate, forward)
            Route.AboutDeveloper -> showAboutDeveloper(animate, forward)
            Route.Update -> showUpdate(animate, forward)
            Route.Privacy -> showDoc(
                R.string.privacy_title, R.drawable.ic_shield,
                listOf(
                    R.string.privacy_local_h to R.string.privacy_local_b,
                    R.string.privacy_ads_h to R.string.privacy_ads_b,
                    R.string.privacy_updates_h to R.string.privacy_updates_b,
                ), animate, forward,
            )
            Route.Terms -> showDoc(
                R.string.terms_title, R.drawable.ic_description,
                listOf(
                    R.string.terms_use_h to R.string.terms_use_b,
                    R.string.terms_warranty_h to R.string.terms_warranty_b,
                ), animate, forward,
            )
            Route.Licences -> showDoc(
                R.string.oss_label, R.drawable.ic_code,
                listOf(
                    R.string.licences_cam_h to R.string.licences_cam_b,
                    R.string.licences_rtsp_h to R.string.licences_rtsp_b,
                    R.string.licences_core_h to R.string.licences_core_b,
                ), animate, forward,
            )
        }
    }

    private fun s(id: Int, vararg args: Any): String =
        if (args.isEmpty()) activity.getString(id) else activity.getString(id, *args)

    private fun showRoot() {
        val tiles = listOf(
            SettingsTile(R.string.menu_cameras, R.drawable.ic_videocam, Route.Cameras),
            SettingsTile(R.string.menu_add_camera, R.drawable.ic_add, Route.AddCamera),
            SettingsTile(R.string.grid_audio_label, R.drawable.ic_tile_audio, Route.Audio),
            SettingsTile(R.string.shortcut_label, R.drawable.ic_tile_remote_control, Route.ShortcutKey),
            SettingsTile(R.string.language_label, R.drawable.ic_tile_globe, Route.Language),
            SettingsTile(R.string.menu_software_update, R.drawable.ic_tile_update, Route.Update),
            SettingsTile(R.string.menu_about, R.drawable.ic_tile_about, Route.AboutHub),
        )
        panel.showTiles(tiles, tileIndex) { index ->
            tileIndex = index
            navigate(tiles[index].route)
        }
    }

    private fun showAudio(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.grid_audio_label), R.drawable.ic_tile_audio,
            s(R.string.detail_grid_audio), animate, forward)
        val gridAudioOn = getGridAudio()
        val gridAudioRowRef = arrayOfNulls<android.view.View>(1)
        gridAudioRowRef[0] = panel.addRow(
            title = s(R.string.grid_audio_label),
            subtitle = s(if (gridAudioOn) R.string.toggle_on else R.string.toggle_off),
            detailText = s(R.string.detail_grid_audio),
            checked = gridAudioOn,
        ) {
            val next = !getGridAudio()
            setGridAudio(next)
            gridAudioRowRef[0]?.let { row ->
                panel.updateRowText(
                    row,
                    s(R.string.grid_audio_label),
                    s(if (next) R.string.toggle_on else R.string.toggle_off),
                    s(R.string.detail_grid_audio),
                    checked = next,
                )
            }
        }
        panel.focusRowIndex(0)
    }

    private fun showShortcut(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.shortcut_label), R.drawable.ic_tile_remote_control,
            s(R.string.shortcut_service_description), animate, forward)
        val shortcutSub = when {
            !Shortcut.connected -> s(R.string.shortcut_unavailable)
            Shortcut.learning -> s(R.string.shortcut_learning)
            Shortcut.keyCode == 0 -> s(R.string.shortcut_unset)
            else -> s(R.string.shortcut_set, KeyEvent.keyCodeToString(Shortcut.keyCode).removePrefix("KEYCODE_"))
        }

        panel.addRow(
            title = s(R.string.shortcut_label),
            subtitle = shortcutSub,
            detailText = s(R.string.shortcut_service_description),
        ) {
            if (Shortcut.connected) {
                Shortcut.learning = !Shortcut.learning
                render(animate = false, forward = true)
            }
        }
        panel.focusRowIndex(0)
    }

    /** Inline language selector matching Iyal TV Home (no AlertDialog popup, live in-place switch!). */
    private fun showLanguage(animate: Boolean, forward: Boolean) {
        val current = LocaleHelper.get(activity)
        val codes = listOf("", "en", "ta")
        fun labels() = listOf(s(R.string.language_system), "English", "தமிழ்")
        fun subs() = listOf(s(R.string.language_sub_system), s(R.string.language_sub_english), s(R.string.language_sub_tamil))
        fun summary(code: String): String {
            val idx = codes.indexOf(code).coerceAtLeast(0)
            return "${s(R.string.detail_language)}\n\n${labels()[idx]}"
        }

        panel.clearAndSetPage(s(R.string.language_label), R.drawable.ic_language, summary(current), animate, forward)
        val rowViews = codes.mapIndexed { idx, code ->
            panel.addRow(
                title = labels()[idx],
                subtitle = subs()[idx],
                detailText = summary(current),
                checked = code == current,
            ) {
                if (code == LocaleHelper.get(activity)) return@addRow
                onLanguageChanged(code)
                // Update panel strings & checkmarks live in place without flashing/closing Settings!
                panel.refreshLocale(s(R.string.language_label), summary(code))
                val newLabels = labels()
                val newSubs = subs()
                val sum = summary(code)
                panel.rowViews().forEachIndexed { rIdx, v ->
                    if (rIdx < codes.size) {
                        panel.updateRowText(v, newLabels[rIdx], newSubs[rIdx], sum, checked = codes[rIdx] == code)
                    }
                }
            }.also { panel.tagRowKey(it, code.ifEmpty { "system" }) }
        }
        val activeIdx = codes.indexOf(current).coerceAtLeast(0)
        if (activeIdx in rowViews.indices) panel.focusRowByKey(codes[activeIdx].ifEmpty { "system" })
        else panel.focusRowIndex(0)
    }

    private fun showCameras(animate: Boolean, forward: Boolean) {
        val cameras = getCameras()
        panel.clearAndSetPage(s(R.string.menu_cameras), R.drawable.ic_videocam, s(R.string.detail_cameras), animate, forward)
        panel.tagRowKey(
            panel.addRow(
                title = s(R.string.menu_add_camera),
                subtitle = null,
                detailText = s(R.string.discovery_body),
                showChevron = true,
            ) { navigate(Route.AddCamera, "cameras") },
            "add",
        )
        if (cameras.isEmpty()) {
            panel.addNote(s(R.string.cameras_none))
        } else {
            cameras.forEach { cam ->
                val host = RtspAddress.parse(cam.url)?.host.orEmpty()
                val sub = listOfNotNull(
                    host.ifBlank { null },
                    cam.model.ifBlank { null },
                    if (cam.ptz) "PTZ" else null,
                ).joinToString(" · ").ifBlank { maskPassword(cam.url) }
                val detail = buildString {
                    append(cam.name)
                    if (cam.detailSummary.isNotBlank()) append("\n").append(cam.detailSummary)
                    append("\n\n").append(s(R.string.field_url)).append(":\n").append(maskPassword(cam.url))
                    if (cam.gridUrl != cam.url) {
                        append("\n\n").append(s(R.string.field_sub)).append(":\n").append(maskPassword(cam.gridUrl))
                    }
                }
                panel.tagRowKey(
                    panel.addRow(
                        title = cam.name,
                        subtitle = sub,
                        detailText = detail,
                        showChevron = true,
                        statusDotColor = 0xFF32D74B.toInt(),
                    ) { navigate(Route.EditCamera(cam, Route.Cameras), "cameras") },
                    cam.id,
                )
            }
        }
        panel.focusRowByKey(lastFocus["cameras"])
    }

    private fun showAddCamera(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.menu_add_camera), R.drawable.ic_add, s(R.string.discovery_body), animate, forward)
        panel.tagRowKey(
            panel.addRow(
                title = s(R.string.search_network),
                subtitle = s(R.string.add_all_sub),
                detailText = s(R.string.discovery_body),
                showChevron = true,
            ) { navigate(Route.Discovery, "add_cam") },
            "search",
        )
        panel.tagRowKey(
            panel.addRow(
                title = s(R.string.add_manually),
                subtitle = s(R.string.rtsp_address),
                detailText = s(R.string.detail_add_manual),
                showChevron = true,
            ) { navigate(Route.EditCamera(Camera(name = "", url = ""), Route.AddCamera), "add_cam") },
            "manual",
        )
        panel.focusRowByKey(lastFocus["add_cam"])
    }

    private fun showDiscovery(forceSubnet: Boolean, animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.search_network), R.drawable.ic_search, s(R.string.scanning_subnet, subnet), animate, forward)
        panel.addNote(s(R.string.searching))
        val activeRoute = route
        scope.launch {
            val merged = LinkedHashMap<String, OnvifDevice>()
            if (!forceSubnet) {
                val multi = withContext(Dispatchers.IO) {
                    runCatching { Onvif.discover(activity) }.getOrDefault(emptyList())
                }
                multi.forEach { merged[it.host] = it }
                if (merged.isNotEmpty() && route === activeRoute) {
                    discovered = merged.values.sortedBy { Onvif.ipKey(it.host) }
                    renderDiscoveryList(scanning = true, error = null)
                }
            }
            val swept = withContext(Dispatchers.IO) {
                runCatching { Onvif.discoverSubnet(activity, subnet) }.getOrDefault(emptyList())
            }
            swept.forEach { merged.putIfAbsent(it.host, it) }
            if (route === activeRoute) {
                discovered = merged.values.sortedBy { Onvif.ipKey(it.host) }
                renderDiscoveryList(scanning = false, error = null)
            }
        }
    }

    private fun renderDiscoveryList(scanning: Boolean, error: String?, keepFocusKey: String? = null) {
        val prevKey = keepFocusKey ?: panel.focusedRowKey()
        val existingHosts = getCameras().mapNotNull { RtspAddress.parse(it.url)?.host }.toSet()
        val list = discovered
        panel.clearAndSetPage(s(R.string.search_network), R.drawable.ic_search, s(R.string.discovery_body), animate = false, forward = true)
        if (list.isEmpty()) {
            panel.addNote(if (scanning) s(R.string.scanning_subnet, subnet) else s(R.string.none_found))
        } else {
            val newDevices = list.filter { it.host !in existingHosts }
            if (newDevices.size > 1) {
                panel.tagRowKey(
                    panel.addRow(
                        title = s(R.string.add_all_found, newDevices.size),
                        subtitle = s(R.string.add_all_sub),
                        detailText = s(R.string.discovery_body),
                    ) {
                        promptCredentials("${newDevices.size} cams") { u, p ->
                            username = u; password = p
                            scope.launch {
                                renderDiscoveryList(scanning = true, error = null)
                                val added = withContext(Dispatchers.IO) {
                                    newDevices.map { dev ->
                                        async {
                                            runCatching { Onvif.inspect(dev, u, p) }.getOrNull()?.let { buildCamera(dev, it) }
                                        }
                                    }.awaitAll().filterNotNull()
                                }
                                if (added.isEmpty()) {
                                    renderDiscoveryList(scanning = false, error = s(R.string.wrong_login))
                                } else {
                                    val cur = getCameras()
                                    val curHosts = cur.mapNotNull { RtspAddress.parse(it.url)?.host }.toSet()
                                    setCameras(cur + added.filter { RtspAddress.parse(it.url)?.host !in curHosts })
                                    exitOnBack = false
                                    navigate(Route.Cameras)
                                }
                            }
                        }
                    },
                    "add_all",
                )
            }
            list.forEach { dev ->
                val added = dev.host in existingHosts
                val sub = buildString {
                    append(dev.host)
                    if (added) append(" · ").append(s(R.string.already_added))
                    else if (dev.openPorts.isNotEmpty()) append(" · ").append(dev.openPorts.joinToString(", "))
                }
                panel.tagRowKey(
                    panel.addRow(
                        title = dev.name,
                        subtitle = sub,
                        detailText = if (added) "${dev.name}\n${s(R.string.already_added)}" else "${dev.name}\n${dev.host}",
                        statusDotColor = if (added) 0xFF32D74B.toInt() else null,
                    ) {
                        promptCredentials(dev.host) { u, p ->
                            username = u; password = p
                            scope.launch {
                                renderDiscoveryList(scanning = true, error = null)
                                val res = withContext(Dispatchers.IO) { runCatching { Onvif.inspect(dev, u, p) } }
                                res.onSuccess { details ->
                                    exitOnBack = false
                                    navigate(Route.EditCamera(buildCamera(dev, details), Route.Cameras))
                                }.onFailure { err ->
                                    val msg = (err as? OnvifException)?.let { s(it.messageId, *it.args) }
                                        ?: err.message ?: s(R.string.failed)
                                    renderDiscoveryList(scanning = false, error = "${dev.host}: $msg")
                                }
                            }
                        }
                    },
                    dev.host,
                )
            }
        }
        if (scanning) panel.addNote(s(R.string.scanning_subnet, subnet))
        if (!error.isNullOrBlank()) panel.addNote(error, isError = true)
        panel.tagRowKey(
            panel.addRow(s(R.string.search_again), detailText = s(R.string.discovery_body)) {
                showDiscovery(forceSubnet = false, animate = false, forward = true)
            },
            "again",
        )
        panel.tagRowKey(
            panel.addRow(s(R.string.scan_subnet), subnet, detailText = s(R.string.prompt_subnet)) {
                promptText(s(R.string.prompt_subnet), subnet, uri = true) { entered ->
                    val clean = entered.trim().removeSuffix(".")
                    if (Onvif.isPrivatePrefix(clean)) {
                        subnet = clean
                        showDiscovery(forceSubnet = true, animate = false, forward = true)
                    } else {
                        renderDiscoveryList(scanning = false, error = "Invalid private /24 prefix: $entered")
                    }
                }
            },
            "subnet",
        )
        panel.focusRowByKey(prevKey)
    }

    private fun buildCamera(device: OnvifDevice, details: OnvifDetails): Camera {
        val main = details.streams.first().url
        val name = listOf(details.manufacturer, details.model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { device.name }
        return Camera(
            name = "$name ${device.host.substringAfterLast('.')}",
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

    private fun showEdit(initial: Camera, returnTo: Route, animate: Boolean, forward: Boolean) {
        var draft = initial
        val isNew = getCameras().none { it.id == initial.id }
        var armedDelete = false

        fun repaint(focusKey: String? = null, doAnim: Boolean = false) {
            val cameras = getCameras()
            val idx = cameras.indexOfFirst { it.id == draft.id }
            val valid = draft.name.isNotBlank() && Regex("rtsps?://.+").matches(draft.url)
            val summary = buildString {
                if (draft.detailSummary.isNotBlank()) append(draft.detailSummary).append("\n\n")
                append(s(R.string.field_url)).append(":\n").append(maskPassword(draft.url).ifBlank { s(R.string.url_placeholder) })
                if (draft.subUrl.isNotBlank() || draft.gridUrl != draft.url) {
                    append("\n\n").append(s(R.string.field_sub)).append(":\n").append(maskPassword(draft.gridUrl))
                }
            }
            panel.clearAndSetPage(
                s(if (isNew) R.string.new_camera else R.string.edit_camera),
                R.drawable.ic_edit,
                summary,
                animate = doAnim,
                forward = forward,
            )
            panel.tagRowKey(
                panel.addRow(
                    title = s(R.string.field_name),
                    subtitle = draft.name.ifBlank { s(R.string.name_placeholder) },
                    detailText = summary,
                ) {
                    promptText(s(R.string.field_name), draft.name, uri = false) {
                        draft = draft.copy(name = it); repaint("name")
                    }
                },
                "name",
            )
            panel.tagRowKey(
                panel.addRow(
                    title = s(R.string.field_url),
                    subtitle = maskPassword(draft.url).ifBlank { s(R.string.url_placeholder) },
                    detailText = summary,
                ) {
                    promptText(s(R.string.prompt_url), draft.url.ifBlank { "rtsp://" }, uri = true) {
                        draft = draft.copy(url = it); repaint("url")
                    }
                },
                "url",
            )
            panel.tagRowKey(
                panel.addRow(
                    title = s(R.string.field_sub),
                    subtitle = maskPassword(draft.subUrl).ifBlank { s(R.string.sub_placeholder) },
                    detailText = s(R.string.find_streams_body),
                ) {
                    promptText(s(R.string.prompt_sub), draft.subUrl.ifBlank { "rtsp://" }, uri = true) {
                        draft = draft.copy(subUrl = if (it == "rtsp://") "" else it); repaint("sub")
                    }
                },
                "sub",
            )
            if (!isNew && idx >= 0 && cameras.size > 1) {
                if (idx > 0) panel.addRow(s(R.string.move_up), detailText = summary) {
                    val list = cameras.toMutableList()
                    val item = list.removeAt(idx)
                    list.add(idx - 1, item)
                    setCameras(list)
                    repaint("name")
                }
                if (idx < cameras.lastIndex) panel.addRow(s(R.string.move_down), detailText = summary) {
                    val list = cameras.toMutableList()
                    val item = list.removeAt(idx)
                    list.add(idx + 1, item)
                    setCameras(list)
                    repaint("name")
                }
            }
            if (!valid) panel.addNote(s(R.string.form_incomplete))
            panel.tagRowKey(
                panel.addRow(s(R.string.save), detailText = if (valid) summary else s(R.string.form_incomplete)) {
                    if (!valid) return@addRow
                    val cur = getCameras()
                    setCameras(if (isNew) cur + draft else cur.map { if (it.id == draft.id) draft else it })
                    exitOnBack = false
                    navigate(Route.Cameras, forward = false)
                },
                "save",
            )
            panel.tagRowKey(
                panel.addRow(s(R.string.cancel), detailText = summary) {
                    if (exitOnBack) onExit() else navigate(returnTo, forward = false)
                },
                "cancel",
            )
            if (!isNew) {
                panel.tagRowKey(
                    panel.addRow(s(if (armedDelete) R.string.delete_confirm else R.string.delete), detailText = summary) {
                        if (!armedDelete) { armedDelete = true; repaint("delete") }
                        else {
                            setCameras(getCameras().filterNot { it.id == draft.id })
                            exitOnBack = false
                            navigate(Route.Cameras, forward = false)
                        }
                    },
                    "delete",
                )
            }
            panel.focusRowByKey(focusKey ?: "name")
        }

        repaint("name", doAnim = animate)
    }

    private fun showAboutHub(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.menu_about), R.drawable.ic_info, "Onizhal v${BuildConfig.VERSION_NAME}", animate, forward)
        panel.tagRowKey(
            panel.addRow(s(R.string.about_app_title), s(R.string.about_app_desc), s(R.string.what_it_does_body), showChevron = true) {
                navigate(Route.AboutApp, "about")
            },
            "app",
        )
        panel.tagRowKey(
            panel.addRow(s(R.string.about_dev_title), s(R.string.about_dev_desc), s(R.string.dev_body), showChevron = true) {
                navigate(Route.AboutDeveloper, "about")
            },
            "dev",
        )
        panel.tagRowKey(
            panel.addRow(s(R.string.privacy_title), s(R.string.privacy_desc), s(R.string.privacy_local_b), showChevron = true) {
                navigate(Route.Privacy, "about")
            },
            "privacy",
        )
        panel.tagRowKey(
            panel.addRow(s(R.string.terms_title), s(R.string.terms_desc), s(R.string.terms_use_b), showChevron = true) {
                navigate(Route.Terms, "about")
            },
            "terms",
        )
        panel.tagRowKey(
            panel.addRow(s(R.string.oss_label), s(R.string.oss_value), s(R.string.licences_cam_b), showChevron = true) {
                navigate(Route.Licences, "about")
            },
            "oss",
        )
        panel.focusRowByKey(lastFocus["about"])
    }

    private fun showAboutApp(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.app_name), R.drawable.ic_info, s(R.string.what_it_does_body), animate, forward)
        panel.addRow(s(R.string.fact_version), BuildConfig.VERSION_NAME, s(R.string.what_it_does_body)) {}
        panel.addRow(s(R.string.fact_build), BuildConfig.VERSION_CODE.toString(), s(R.string.what_it_does_body)) {}
        panel.addRow(s(R.string.fact_package), activity.packageName, s(R.string.what_it_does_body)) {}
        panel.addRow(s(R.string.fact_source), UpdateChecker.sourceLabel(activity), s(R.string.what_it_does_body)) {}
        panel.addRow(s(R.string.fact_maker), s(R.string.fact_maker_value), s(R.string.dev_body)) {}
        panel.focusRowIndex(0)
    }

    private fun showAboutDeveloper(animate: Boolean, forward: Boolean) {
        panel.clearAndSetPage(s(R.string.about_dev_title), R.drawable.ic_person, s(R.string.dev_body), animate, forward)
        panel.addRow(s(R.string.dev_heading), "P. Jaiprakash", detailText = s(R.string.dev_body)) {}
        panel.focusRowIndex(0)
    }

    private fun showUpdate(animate: Boolean, forward: Boolean) {
        val isPlay = UpdateChecker.isPlayStoreChannel(activity)
        fun renderState(status: String, actionLabel: String, actionSub: String, ready: UpdateInfo?, doAnim: Boolean = false) {
            val detailText = ready?.notes?.takeIf { it.isNotBlank() }?.replace("### ", "")?.replace("- ", "• ") ?: status
            panel.clearAndSetPage(s(R.string.menu_software_update), R.drawable.ic_update, detailText, animate = doAnim, forward = forward)
            panel.addRow(s(R.string.fact_version), "v${BuildConfig.VERSION_NAME} · ${UpdateChecker.sourceLabel(activity)}", detailText) {}
            panel.addRow(s(R.string.menu_software_update), status, detailText) {}
            panel.tagRowKey(
                panel.addRow(actionLabel, actionSub, detailText) {
                    if (isPlay) return@addRow
                    if (ready != null && ready.apkUrl.isNotBlank()) {
                        renderState(status, actionLabel, s(R.string.update_downloading, ready.versionName, 0), ready)
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { UpdateChecker.downloadAndInstall(activity, ready.apkUrl) { } }
                            }
                            val msg = res.fold(
                                onSuccess = { ok -> s(if (ok) R.string.update_installing else R.string.update_permission) },
                                onFailure = { s(R.string.update_error, it.message ?: "failed") },
                            )
                            renderState(status, actionLabel, msg, ready)
                        }
                    } else {
                        checkNow(::renderState)
                    }
                },
                "action",
            )
            panel.focusRowByKey("action")
        }
        if (isPlay) {
            renderState(s(R.string.update_play, BuildConfig.VERSION_NAME), s(R.string.menu_software_update), "Managed by Google Play", null, animate)
        } else {
            renderState(s(R.string.update_checking), s(R.string.update_label), "Checking GitHub Releases…", cachedUpdate?.takeIf { isUpdateNewer(it) }, animate)
            checkNow(::renderState)
        }
    }

    private fun checkNow(renderState: (String, String, String, UpdateInfo?, Boolean) -> Unit) {
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { UpdateChecker.check(activity, force = true) } }
            if (route != Route.Update) return@launch
            res.onSuccess { info ->
                cachedUpdate = info
                if (isUpdateNewer(info)) {
                    renderState(s(R.string.update_available, info.versionName, BuildConfig.VERSION_NAME), "Download & install v${info.versionName}", "Tap OK to download APK", info, false)
                } else {
                    renderState(s(R.string.update_up_to_date, BuildConfig.VERSION_NAME), s(R.string.update_label), "Tap OK to check again", null, false)
                }
            }.onFailure { err ->
                renderState(s(R.string.update_error, err.message ?: "failed"), s(R.string.update_label), "Tap OK to retry", null, false)
            }
        }
    }

    private fun showDoc(titleId: Int, iconRes: Int, sections: List<Pair<Int, Int>>, animate: Boolean, forward: Boolean) {
        val fullBody = sections.joinToString("\n\n") { (h, b) -> "${s(h)}\n${s(b)}" }
        panel.clearAndSetPage(s(titleId), iconRes, fullBody, animate, forward)
        sections.forEach { (h, b) ->
            panel.addRow(s(h), null, "${s(h)}\n\n${s(b)}") {}
        }
        panel.focusRowIndex(0)
    }

    private fun isUpdateNewer(info: UpdateInfo): Boolean =
        if (info.versionCode > 0) info.versionCode > BuildConfig.VERSION_CODE else UpdateChecker.isNewer(info.versionName)

    private fun promptCredentials(targetLabel: String, onDone: (String, String) -> Unit) {
        promptText(s(R.string.username_for, targetLabel), username, uri = true) { u ->
            promptText(s(R.string.password_for, targetLabel), password, uri = true) { p ->
                onDone(u, p)
            }
        }
    }

    private fun promptText(title: String, initial: String, uri: Boolean, onResult: (String) -> Unit) {
        val builder = AlertDialog.Builder(activity, R.style.ThemeOverlay_Camerinha_Dialog)
        val themed = builder.context
        val d = themed.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val input = EditText(themed).apply {
            setText(initial)
            setSelection(initial.length)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or (if (uri) InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_TEXT_FLAG_CAP_WORDS)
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
                onResult(input.text.toString().trim()); dialog.dismiss(); true
            } else false
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        input.requestFocus()
    }
}
