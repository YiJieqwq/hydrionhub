package io.hydrion.hub.ui.chrome

import androidx.compose.runtime.Composable
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.timeline.preview.ChatTimelinePage
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.LocalAssistant

@Composable
internal fun ConversationTimelinePage(chat: Conversation, assistant: LocalAssistant?, vm: HubViewModel) {
    ChatTimelinePage(requireNotNull(vm.threadStore), chat.id)
}
