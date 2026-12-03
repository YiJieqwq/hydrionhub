package io.hydrion.hub.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.provider.ChatModelPicker
import io.hydrion.hub.provider.ChatModelBrowsePage
import io.hydrion.hub.provider.ChatModelPickerBack
import io.hydrion.hub.provider.ChatModelPickerState
import io.hydrion.hub.provider.ChatPickerEasing
import io.hydrion.hub.provider.ConfigureSheet
import io.hydrion.hub.provider.route
import io.hydrion.hub.provider.chatTriggerLabel
import io.hydrion.hub.provider.chatSpeedControls
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.ProviderSettings
import io.hydrion.hub.ui.chrome.Header
import io.hydrion.hub.ui.chrome.ConversationTimelinePage
import io.hydrion.hub.ui.chrome.ContextRequestTimeline
import io.hydrion.hub.ui.chrome.ContextUsageDetails
import io.hydrion.hub.ui.chrome.ContextWindowPanel
import io.hydrion.hub.ui.chrome.ThreadOverview
import io.hydrion.hub.ui.composer.PanelWindow
import io.hydrion.hub.ui.composer.WorkspaceEnvironmentDetails
import io.hydrion.hub.ui.settings.ContainerSettings
import io.hydrion.hub.ui.chrome.ContextWindowOverlay
import io.hydrion.hub.ui.chrome.ContextPreviewPanel
import io.hydrion.hub.ui.chrome.ContextWindowState
import io.hydrion.hub.ui.chrome.contextWindowInput
import io.hydrion.hub.ui.chrome.conversationEnvironmentName
import io.hydrion.hub.ui.chrome.contextUsage
import io.hydrion.hub.ui.chrome.contextTurnIndex
import io.hydrion.hub.ui.chrome.visibleHistoryEstimate
import io.hydrion.hub.model.isActive
import io.hydrion.hub.ui.composer.ChatToolsPage
import io.hydrion.hub.ui.composer.ComposerActionsPage
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.interaction.MutableInteractionSource
import io.hydrion.hub.ui.composer.composerAssistantName
import io.hydrion.hub.ui.composer.HubComposer
import io.hydrion.hub.ui.composer.rememberToolsPageState
import io.hydrion.hub.ui.composer.ModelEditorComposerBridge
import io.hydrion.hub.ui.composer.ModelEditorComposerSnapshot
import io.hydrion.hub.ui.composer.ModelEditorInput
import io.hydrion.hub.ui.messages.ProvideMessageStyle
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.containsVisibleBody
import io.hydrion.hub.ui.messages.MessageList
import io.hydrion.hub.ui.messages.matchingMessages
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.ui.sidebar.DrawerActions
import io.hydrion.hub.ui.sidebar.DrawerHit
import io.hydrion.hub.ui.sidebar.ConversationDrawer
import io.hydrion.hub.ui.sidebar.WorkspaceDrawer
import io.hydrion.hub.ui.theme.HydrionTheme
import io.hydrion.hub.ui.theme.HubStyle
import io.hydrion.hub.ui.theme.ProviderTheme
import io.hydrion.hub.ui.theme.forChatText
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

internal data class ConversationFind(
    val open: Boolean = false,
    val query: String = "",
    val messageId: String? = null,
    // Reopening the same result must scroll again even when its message and query are unchanged.
    val jump: Long = 0,
) : java.io.Serializable {
    fun matchIndex(matches: List<String>): Int = messageId?.let(matches::indexOf) ?: 0

    fun openHit(conversation: Conversation, hit: DrawerHit): ConversationFind {
        if (conversation.id != hit.id) return this
        val needle = hit.needle ?: return ConversationFind()
        val message = conversation.messages.find { it.id == hit.messageId } ?: return ConversationFind()
        return if (message.containsVisibleBody(needle)) ConversationFind(true, needle, message.id, jump + 1) else ConversationFind()
    }
}

@Composable
fun HydrionApp() {
    HydrionTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground) {
            ProvideMessageStyle { Workspace(viewModel()) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Workspace(vm: HubViewModel) {
    val providers = vm.providers
    val state by vm.state.collectAsStateWithLifecycle()
    val load by vm.workspaceLoad.collectAsStateWithLifecycle()
    // Do not expose a temporary default chat while the previous assistant is being restored.
    if (load == WorkspaceLoad.Reading) return
    // Keep drawer motion in the workspace when the conversation's keyed content is replaced.
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val catalog by providers.catalog.collectAsStateWithLifecycle()
    val current = state.current
    val contextWindow = remember(current.id, current.mode) { ContextWindowState() }
    // For a direct return, keep the same keyed home and timeline pages next to each other.
    var directHome by key(current.id) { remember { mutableStateOf(false) } }
    val pager = key(current.id) { rememberPagerState { if (current.mode == Mode.Chat) 3 else 1 } }
    val pageAt: (Int) -> Int = if (directHome) ({ if (it == 0) 0 else 3 - it }) else ({ it })
    LaunchedEffect(pager, directHome) {
        if (directHome) {
            try {
                // Let the pager place the existing timeline beside home before starting the slide.
                withFrameNanos { }
                pager.animateScrollToPage(0)
            } finally { directHome = false }
        }
    }
    val threadViewport = remember(pager) { ThreadChatViewport(pager) }
    var infoPage by key(current.id) { rememberSaveable { mutableStateOf(ConversationInfoPage.Summary) } }
    val infoScroll = key(current.id) { rememberScrollState() }
    fun openThreadPage(destination: Int, atContextSummary: Boolean = false) {
        if (directHome) return
        contextWindow.open = false
        infoPage = ConversationInfoPage.Summary
        drawerScope.launch {
            pager.animateScrollToPage(destination)
            if (atContextSummary) infoScroll.scrollTo(0)
        }
    }
    val infoSearch = key(current.id, "info") { rememberThreadPageSearch() }
    val timelineSearch = key(current.id, "timeline") { rememberThreadPageSearch() }
    var environmentSettings by key(current.id) { rememberSaveable { mutableStateOf(false) } }
    fun pageBack() {
        if (pager.currentPage == 1 && infoPage != ConversationInfoPage.Summary) {
            infoPage = if (infoPage == ConversationInfoPage.Timeline) ConversationInfoPage.Usage else ConversationInfoPage.Summary
        } else drawerScope.launch { pager.animateScrollToPage((pager.currentPage - 1).coerceAtLeast(0)) }
    }
    val previewJumps = remember(current.id) { MutableSharedFlow<String>(extraBufferCapacity = 1) }
    val selection = remember(catalog, current.mode) { catalog.selection(current.mode) }
    val chatPicker = remember(current.id, current.mode) { ChatModelPickerState() }
    val toolsPage = if (current.mode == Mode.Chat) rememberToolsPageState(current.id) else null
    val toolsActive = toolsPage?.active == true
    val composerBridge = remember(current.id, current.mode) { ModelEditorComposerBridge() }
    val editTransition = remember { MutableTransitionState(false) }
    var editVisit by remember { mutableStateOf<ModelEditVisit?>(null) }
    val page = rememberTransition(editTransition, label = "Model configuration")
    val pageCover = page.animateFloat({ tween(ModelEditorMotionMillis, easing = ChatPickerEasing) },
        label = "Page travel and fade") { if (it) 1f else 0f }
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    val density = LocalDensity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val returning = editVisit != null && !editTransition.targetState
    val modelBrowse = rememberModelBrowseMotion(chatPicker, returning)
    val blockEditorFocus = editVisit != null && !returning
    var assistantEditor by rememberSaveable { mutableStateOf<String?>(null) }
    var editContextLimit by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var configure by rememberSaveable { mutableStateOf(false) }
    var find by key(current.id) { rememberSaveable { mutableStateOf(ConversationFind()) } }
    var drawerHit by remember { mutableStateOf<DrawerHit?>(null) }
    LaunchedEffect(current.id, drawerHit) {
        val hit = drawerHit ?: return@LaunchedEffect
        if (hit.id == current.id) {
            find = find.openHit(current, hit)
            drawerHit = null
        } else if (vm.state.value.current.id != hit.id) {
            drawerHit = null
        }
    }
    val hits = remember(find.query, current.messages) { matchingMessages(state, find.query) }
    val index = find.matchIndex(hits)
    var renameId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val sendScope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val timelines = rememberSaveableStateHolder()
    val drawerActions = remember(vm, timelines) {
        DrawerActions(vm::hasDrawerDraft, vm::setPinned, vm::moveConversations, vm::duplicateConversation,
            delete = { ids -> ids.forEach(timelines::removeState); vm.deleteConversations(ids) },
            vm::copyAssistant, vm::groupAssistant, vm::canRemoveAssistant, vm::removeEmptyAssistant, vm::setArchived)
    }
    val snackbar = remember { SnackbarHostState() }
    val notice by vm.notice.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        notice?.let { snackbar.showSnackbar(it); vm.clearNotice() }
    }

    fun closeDrawer() { drawerScope.launch { drawer.close() } }
    fun leaveDrawer(action: () -> Unit) {
        focus.clearFocus()
        // Switching modes can change the sheet width and replace its active drag anchors.
        drawerScope.launch {
            drawer.close()
            action()
        }
    }
    fun newChat() {
        focus.clearFocus()
        vm.newConversation()
    }
    val drawerOpening = drawer.isOpen || (current.mode == Mode.Chat && drawer.targetValue == DrawerValue.Open)
    val contextCovered = drawerOpening || environmentSettings || settings || toolsActive || chatPicker.page != null || editVisit != null ||
        assistantEditor != null || renameId != null || deleteId != null || configure
    LaunchedEffect(contextWindow, contextCovered) { if (contextCovered) contextWindow.open = false }
    BackHandler(enabled = !settings && (drawerOpening || find.open)) {
        if (drawerOpening) closeDrawer() else find = ConversationFind()
    }

    if (toolsPage != null && toolsActive && !settings) ChatModelPickerBack(toolsPage::close)

    if (settings) {
        // The settings screen owns back navigation between its nested editors.
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            ProviderTheme { ProviderSettings(providers, onBack = { settings = false }) }
        }
    } else {
        WorkspaceDrawer(
            mode = current.mode, drawer = drawer, onClose = ::closeDrawer, workspaceCovered = blockEditorFocus,
            gesturesEnabled = !toolsActive && !modelBrowse.active && pager.settledPage == 0,
            drawerContent = { width, visible ->
                ConversationDrawer(
                    width = width,
                    containerColor = when {
                        current.mode != Mode.Chat -> MaterialTheme.colorScheme.surfaceContainerLow
                        LocalMessageStyle.current.tone == MessageTone.Dark -> HubStyle.ChatDrawerBackground
                        else -> MaterialTheme.colorScheme.background
                    },
                    allHistory = { state.history }, drawerVisible = visible,
                    assistants = state.assistants, assistantId = current.assistantId, assistantsReady = load == WorkspaceLoad.Ready,
                    onSelectAssistant = { id -> leaveDrawer { vm.selectAssistant(id) } },
                    onRenameAssistant = vm::renameAssistant, currentId = current.id, onNew = { leaveDrawer(vm::newConversation) },
                    onOpen = { id -> leaveDrawer { vm.openConversation(id) } },
                    onSettings = { closeDrawer(); settings = true }, onAssistantSettings = { assistantEditor = it },
                    onRename = { renameId = it }, onPin = vm::togglePin, onDelete = { deleteId = it }, actions = drawerActions,
                    onHit = { hit -> leaveDrawer {
                        vm.openConversation(hit.id)
                        drawerHit = hit.takeIf { it.id == vm.state.value.current.id }
                    } }
                )
            }
        ) {
            val composerCatalog = catalog
            val selectedEntry = remember(composerCatalog, current.mode) { composerCatalog.selectedEntry(current.mode) }
            val assistant = state.assistants.find { it.id == current.assistantId }
            val contextMessages = vm.contextMessages(current)
            val turnIndex = remember(contextMessages) { contextTurnIndex(contextMessages) }
            val turn = turnIndex?.let(contextMessages::get)
            val meter = vm.inputReading(current.id, turn)
            val input = key(meter) { meter?.collectAsStateWithLifecycle()?.value }
            val reading = remember(current.mode, current.modelRoutes, selectedEntry, turn, input) {
                contextUsage(current, selectedEntry, turn, input)
            }
            val environmentName = if (state.modeLocked && current.mode == Mode.Chat && current.environmentId != null)
                key(vm.environments.revision.collectAsStateWithLifecycle().value) {
                    conversationEnvironmentName(current, vm.environments::getEnvironment)
                } else null
            val manageContext: (() -> Unit)? = if (assistant != null && load == WorkspaceLoad.Ready) ({
                contextWindow.open = false
                editContextLimit = true
                assistantEditor = assistant.id
            }) else null
            // Legacy IMEs can remove the entire inset between composition and layout.
            // Place the host using the same inset frame that determines the composer shape.
            val imeInsets = WindowInsets.ime
            val hostImeInsets = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
                WindowInsets(bottom = imeInsets.getBottom(LocalDensity.current)) else imeInsets
            val workspaceInput = if (chatPicker.page == ChatModelPickerState.Page.Controls)
                chatPicker.effortTouches.workspace(Modifier, chatPicker) else Modifier
            val detailBackActive = pager.settledPage > 0 && !contextCovered && !contextWindow.open && !find.open
            val search = when (pageAt(if (pager.currentPage != 0) pager.currentPage else pager.settledPage)) {
                1 -> infoSearch.takeIf { infoPage == ConversationInfoPage.Summary }
                2 -> timelineSearch
                else -> null
            }
            Box(
                Modifier.fillMaxSize().then(workspaceInput)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .contextWindowInput(contextWindow),
                contentAlignment = Alignment.TopCenter
            ) {
                val panelClock = when {
                    toolsActive -> toolsPage?.clock
                    modelBrowse.active -> modelBrowse.clock
                    else -> null
                }
                val covered = panelClock != null
                val allowSwipe = !contextCovered && !contextWindow.open && !find.open && !modelBrowse.active && !directHome
                ChatComposerLayers(
                    modifier = Modifier.fillMaxSize(),
                    panelEntryImePx = panelClock?.entryImeHeight, dockKey = chatPicker,
                    trackPickerAnchor = { editVisit == null && (chatPicker.page != null || modelBrowse.active || chatPicker.drawingBubble) },
                    picker = if (current.mode == Mode.Chat && !toolsActive) {
                        { ChatModelPicker(providers, chatPicker, chatOverride = current.modelRoutes?.get(Mode.Chat), suspended = editVisit != null, hideForReturn = returning,
                            modelBrowseProgress = { modelBrowse.progress }, modifier = Modifier.fillMaxSize().windowInsetsPadding(hostImeInsets)) }
                    } else null,
                    panelDismissLayer = if (covered) ({
                        val label = stringResource(R.string.chat_tools_back)
                        Spacer(Modifier.fillMaxSize().drawBehind {
                            val p = if (toolsActive) toolsPage?.progress ?: 0f else modelBrowse.progress
                            drawRect(Color.Black.copy(alpha = .45f * p))
                        }.testTag("composer-panel-dismiss").clickable(
                            interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = label
                        ) { if (toolsActive) toolsPage?.close() else chatPicker.dismiss() })
                    }) else null,
                    aboveComposer = if (current.mode == Mode.Chat && (state.modeLocked || pager.currentPage != 0) && !contextCovered) ({
                        ContextWindowOverlay(contextWindow, Modifier.fillMaxSize()) { scroll ->
                            ThreadOverview(current, state.composerAssistantName, environmentName, reading, scroll,
                                rename = { contextWindow.open = false; renameId = current.id },
                                manageEnvironment = if (load == WorkspaceLoad.Ready) ({
                                    contextWindow.open = false
                                    environmentSettings = true
                                }) else null, manageContext = manageContext)
                        }
                    }) else null,
                    composer = {
                        // Read navigation inside the editor slot. Replacing the slot as a page moves would
                        // detach the focused BasicTextField before its selection can be parked.
                        val awayFromChat by remember(pager) { derivedStateOf { pager.currentPage != 0 || pager.settledPage != 0 } }
                        val bottomBars = WindowInsets.safeDrawing
                        Column(Modifier.windowInsetsPadding(hostImeInsets).windowInsetsPadding(bottomBars.only(WindowInsetsSides.Bottom))) {
                            key(current.id) {
                                errors[current.id]?.let { detail -> ComposerError(detail) { vm.clearError(current.id) } }
                                // Keep the editor at the same composition position in both modes.
                                val chipLabel = catalog.chatTriggerLabel(
                                    selectedEntry.takeIf { current.mode == Mode.Chat }, selection.label, chatPicker.previewFor(selectedEntry?.route),
                                )
                                HubComposer(vm, state, chipLabel, selection.available,
                                    fast = remember(selectedEntry, selection.parameters) {
                                        selectedEntry?.let { (model, provider) ->
                                            model.chatSpeedControls(provider, selection.parameters).selected != null
                                        } == true
                                    },
                                    chatPicker = chatPicker.takeIf { current.mode == Mode.Chat },
                                    modelEditorBridge = composerBridge,
                                    chatTools = toolsPage,
                                    onFindInPage = { find = find.copy(open = true) },
                                    modelClock = modelBrowse.clock,
                                    panelContent = when {
                                        toolsPage != null && toolsActive && toolsPage.page == ComposerActionsPage.Tools -> ({
                                            ChatToolsPage(state.draft.search, state.draft.imageTool, vm::setSearch, vm::setImageTool, vm,
                                                selectedEntry?.second?.chatProtocol() == null,
                                                memoryOwnerId = assistant?.id?.takeIf { load == WorkspaceLoad.Ready },
                                                onInteractionContext = if (load == WorkspaceLoad.Ready) ({
                                                    toolsPage.close()
                                                    openThreadPage(1, atContextSummary = true)
                                                }) else null,
                                                modifier = Modifier.testTag("chat-tools-surface"), onBack = toolsPage::close)
                                        })
                                        modelBrowse.active -> ({
                                            ChatModelBrowsePage(providers, chatPicker, chatOverride = current.modelRoutes?.get(Mode.Chat),
                                                suspended = editVisit != null, hideForReturn = returning, settled = modelBrowse.interactive,
                                                onEditModel = edit@{ route, browse ->
                                                    val origin = vm.state.value
                                                    if (editVisit != null || origin.current.id != current.id) return@edit
                                                    val visibleBottom = view.height - ime.getBottom(density)
                                                    val dockTravel = (visibleBottom - (chatPicker.composerBounds?.top ?: visibleBottom)).coerceAtLeast(0)
                                                    val editor = composerBridge.captureAndDismiss() ?: return@edit
                                                    editVisit = ModelEditVisit(route, current.id, origin.draft, browse, editor, dockTravel.toFloat())
                                                    editTransition.targetState = true
                                                })
                                        })
                                        else -> null
                                    },
                                    pageSearch = search,
                                    pageSearchHint = if (search === infoSearch) R.string.thread_info_search_hint else R.string.timeline_search_hint,
                                    onSidePage = awayFromChat, returnToChat = { draft ->
                                        drawerScope.launch {
                                            if (threadViewport.returningToInput) return@launch
                                            threadViewport.returningToInput = true
                                            try {
                                                pager.animateScrollToPage(0)
                                                if (pager.settledPage == 0 && vm.state.value.current.id == current.id) {
                                                    composerBridge.restore(ModelEditorComposerSnapshot(draft, true, ModelEditorInput.Draft))
                                                    threadViewport.awaitEditor { ime.getBottom(density) > navigation.getBottom(density) }
                                                }
                                            } finally {
                                                threadViewport.returningToInput = false
                                            }
                                        }
                                    },
                                    allowImeReturn = !awayFromChat && !blockEditorFocus && !drawerOpening && !configure && !find.open &&
                                        renameId == null && deleteId == null && assistantEditor == null,
                                    onConfigure = { focus.clearFocus(); configure = true },
                                    onSend = { fromDictation ->
                                        // Dictation has already written the final transcript to the live draft.
                                        val submitted = vm.state.value
                                        if (submitted.current.id == current.id && submitted.current.mode == current.mode) {
                                            sendScope.launch {
                                                sendDraft(vm, providers, submitted, composerCatalog, fromDictation)
                                                    ?.let { vm.reportError(current.id, it) }
                                            }
                                        }
                                    })
                            }
                        }
                    },
                ) { timelineDock ->
                    Scaffold(
                        modifier = Modifier.fillMaxSize().behindToolsPage(covered)
                            .chatPageSwipe(pager, current.mode == Mode.Chat && allowSwipe),
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        topBar = {
                            Column {
                                Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                                    Header(
                                        mode = current.mode, locked = state.modeLocked, title = current.title, pinned = current.pinned,
                                        contextUsage = reading, contextWindow = contextWindow, page = pageAt(pager.currentPage),
                                        onPage = { openThreadPage(it) },
                                        environmentName = environmentName,
                                        onMode = vm::setMode, onNew = ::newChat,
                                        onDrawer = { focus.clearFocus(); drawerScope.launch { drawer.open() } },
                                        onRename = { renameId = current.id }, onPin = { vm.togglePin(current.id) },
                                        onFind = { find = find.copy(open = true) }, onDelete = { deleteId = current.id }
                                    )
                                }
                                if (find.open) FindBar(find.query, { find = find.copy(query = it, messageId = null) }, index, hits.size,
                                    previous = {
                                        if (hits.isNotEmpty()) find = find.copy(messageId = hits[if (index <= 0) hits.lastIndex else index - 1])
                                    },
                                    next = {
                                        if (hits.isNotEmpty()) find = find.copy(messageId = hits[(index + 1) % hits.size])
                                    },
                                    onClose = { find = ConversationFind(); focus.clearFocus() })
                            }
                        },
                        bottomBar = { Spacer(Modifier.height(timelineDock)) },
                        snackbarHost = { SnackbarHost(snackbar) }
                    ) { bars ->
                        ConversationPages(pager, allowSwipe, infoPage, bars, pageAt = pageAt, info = {
                            when (infoPage) {
                                ConversationInfoPage.Summary -> {
                                    val active = if (turnIndex != null && turn?.status?.isActive == true) current.messages[turnIndex] else null
                                    CompositionLocalProvider(LocalThreadPageSearch provides infoSearch.takeIf {
                                        pager.settledPage == 1 && !pager.isScrollInProgress
                                    }) {
                                        ContextWindowPanel(reading, visibleHistoryEstimate(contextMessages, active), manageContext,
                                            onUsage = { infoPage = ConversationInfoPage.Usage }, scroll = infoScroll) {
                                            HorizontalDivider(Modifier.padding(vertical = 12.dp))
                                            WorkspaceEnvironmentDetails(vm, management = true)
                                        }
                                    }
                                }
                                ConversationInfoPage.Usage -> ContextUsageDetails(reading, ::pageBack) { infoPage = ConversationInfoPage.Timeline }
                                ConversationInfoPage.Timeline -> ContextRequestTimeline(reading.timeline, ::pageBack)
                                ConversationInfoPage.Preview -> ContextPreviewPanel(contextMessages, current.versions, current.contextStart,
                                    assistant?.contextLimit, selectedEntry, turn?.status?.isActive == true, ::pageBack) { id ->
                                    drawerScope.launch {
                                        infoPage = ConversationInfoPage.Summary
                                        pager.animateScrollToPage(0)
                                        previewJumps.emit(id)
                                    }
                                }
                            }
                        }, timeline = { CompositionLocalProvider(LocalThreadPageSearch provides timelineSearch.takeIf {
                            pageAt(pager.settledPage) == 2 && !pager.isScrollInProgress
                        }) {
                            ConversationTimelinePage(current, assistant, vm)
                        } }) {
                            if (current.messages.isNotEmpty()) {
                                timelines.SaveableStateProvider(current.id) {
                                    val chatBars = if (current.mode == Mode.Chat) remember(threadViewport, bars) { threadViewport.padding(bars) } else bars
                                    MessageList(vm, state, find.query, hits.getOrNull(index), find.jump, floatingBars = chatBars,
                                        previewJumps = previewJumps,
                                        composerBoundsInWindow = { chatPicker.composerBounds.takeUnless { covered } })
                                }
                            } else if (current.mode == Mode.Image && !state.modeLocked &&
                                state.draft.text.isBlank() && state.draft.attachments.isEmpty()) {
                                RecentImageConversations(
                                    history = state.history,
                                    onOpen = { id -> focus.clearFocus(); vm.openConversation(id) },
                                    modifier = Modifier.fillMaxSize().padding(bars)
                                )
                            }
                        }
                    }
                }
                // Side pages leave the first Back to the IME. If Back reaches the activity
                // while the IME is still visible, finish dismissing it without navigating.
                val imeVisible = WindowInsets.isImeVisible
                BackHandler(enabled = detailBackActive) {
                    if (imeVisible || ime.getBottom(density) > navigation.getBottom(density)) {
                        keyboard?.hide()
                        focus.clearFocus()
                    } else if (!directHome) {
                        if (pager.currentPage == 2) {
                            directHome = true
                            pager.requestScrollToPage(1)
                        } else pageBack()
                    }
                }
            }
        }
    }

    editVisit?.let { visit ->
        var earlyBack by remember(visit) { mutableStateOf(false) }
        fun startReturn() {
            keyboard?.hide()
            focus.clearFocus(force = true)
            vm.restoreModelPickerDraft(visit.conversationId, visit.draft)
            editTransition.targetState = false
        }
        ModelEditorOverlay(providers, visit, returning, pageCover,
            composerBounds = { chatPicker.composerBounds }) {
            if (editTransition.targetState) {
                if (editTransition.isIdle) startReturn() else earlyBack = true
            }
        }
        if (earlyBack) LaunchedEffect(visit) {
            // A second back during entry queues one return after the configuration fully covers the source.
            snapshotFlow { editTransition.isIdle }.first { it }
            if (editTransition.targetState) startReturn()
            earlyBack = false
        }
        LaunchedEffect(visit, editTransition.targetState, current.id) {
            if (editTransition.targetState) return@LaunchedEffect
            // A return to another live conversation installs its picker/bridge on the next composition.
            if (current.id != visit.conversationId && vm.state.value.current.id == visit.conversationId) return@LaunchedEffect
            if (current.id == visit.conversationId) {
                chatPicker.restoreBrowsing(visit.browse)
                composerBridge.restore(visit.editor.copy(imeVisible = false, focusedInput = null))
                snapshotFlow { editTransition.isIdle && chatPicker.pendingBrowseRestore == null }.first { it }
            } else snapshotFlow { editTransition.isIdle }.first { it }
            editVisit = null
        }
    }

    if (environmentSettings) PanelWindow({ environmentSettings = false }) { ContainerSettings(vm) { environmentSettings = false } }
    if (configure) ConfigureSheet(providers, current.mode) { configure = false }
    fun titleFor(id: String) = if (id == current.id) current.title else state.history.firstOrNull { it.id == id }?.title.orEmpty()
    assistantEditor?.let { id ->
        io.hydrion.hub.ui.settings.AssistantDetail(vm, id, openAtContextLimit = editContextLimit) {
            assistantEditor = null
            editContextLimit = false
        }
    }
    renameId?.let { id ->
        var value by rememberSaveable(id) { mutableStateOf(titleFor(id)) }
        // Let Material size the content without a second, platform-controlled wrap-content width.
        AlertDialog(onDismissRequest = { renameId = null }, properties = DialogProperties(usePlatformDefaultWidth = false),
            title = { Text(stringResource(R.string.drawer_rename)) }, text = {
            OutlinedTextField(value, { value = it }, label = { Text(stringResource(R.string.drawer_title)) }, singleLine = true)
        }, confirmButton = {
            TextButton(onClick = { vm.rename(id, value.trim()); renameId = null }, enabled = value.isNotBlank()) { Text(stringResource(R.string.settings_save)) }
        }, dismissButton = { TextButton(onClick = { renameId = null }) { Text(stringResource(R.string.settings_cancel)) } })
    }
    deleteId?.let { id ->
        AlertDialog(onDismissRequest = { deleteId = null }, title = { Text(stringResource(R.string.drawer_delete)) },
            text = { Text(stringResource(R.string.drawer_delete_one, titleFor(id))) },
            confirmButton = { TextButton(onClick = { timelines.removeState(id); vm.deleteConversation(id); deleteId = null }) {
                Text(stringResource(R.string.drawer_delete), color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton(onClick = { deleteId = null }) { Text(stringResource(R.string.settings_cancel)) } })
    }
}

@Composable
private fun ComposerError(detail: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("composer-error"),
        shape = MaterialTheme.shapes.medium, color = Color(0xFF9C1724), contentColor = Color.White
    ) {
        Row(Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("消息发送失败", style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = { clipboard.setText(AnnotatedString(detail)) }) {
                Icon(Icons.Outlined.ContentCopy, "复制错误", Modifier.size(18.dp))
            }
            IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "关闭错误提示", Modifier.size(18.dp)) }
        }
    }
}

@Composable
private fun RecentImageConversations(
    history: List<Conversation>, onOpen: (String) -> Unit, modifier: Modifier
) {
    val recent = remember(history) {
        history.asSequence().filter { it.mode == Mode.Image && !it.archived }.take(3).toList()
    }
    BoxWithConstraints(modifier, contentAlignment = Alignment.BottomCenter) {
        val count = (maxHeight.value / 46f).toInt().coerceIn(0, recent.size)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            recent.take(count).forEach { conversation ->
                Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = "打开会话") { onOpen(conversation.id) }
                    .heightIn(min = 46.dp).padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.Image,
                        contentDescription = null, modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(conversation.title, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun FindBar(query: String, onQuery: (String) -> Unit, index: Int, count: Int,
                    previous: () -> Unit, next: () -> Unit, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.large)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedTextField(query, onQuery, Modifier.weight(1f).testTag("chat-find-editor"),
            textStyle = LocalTextStyle.current.forChatText(), singleLine = true,
            placeholder = { Text(stringResource(R.string.chat_find_in_page), style = LocalTextStyle.current.forChatText()) })
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (query.isNotBlank()) Text(if (count == 0) "0/0" else "${index + 1}/$count",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                IconButton(previous, enabled = count > 1, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.ExpandLess, "上一处") }
                IconButton(next, enabled = count > 1, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.ExpandMore, "下一处") }
            }
        }
        IconButton(onClose, Modifier.size(38.dp)) { Icon(Icons.Outlined.Close, "关闭查找") }
    }
}
