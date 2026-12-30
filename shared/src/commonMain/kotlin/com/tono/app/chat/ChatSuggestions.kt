package com.tono.app.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.tono.app.core.platform.getTimeZoneId
import com.tono.app.resources.Res
import com.tono.app.resources.chat_suggest_image
import com.tono.app.resources.chat_suggest_ph_chords
import com.tono.app.resources.chat_suggest_ph_chords_prompt
import com.tono.app.resources.chat_suggest_ph_lyrics
import com.tono.app.resources.chat_suggest_ph_lyrics_prompt
import com.tono.app.resources.chat_suggest_ph_polish
import com.tono.app.resources.chat_suggest_ph_polish_prompt
import com.tono.app.resources.chat_suggest_what_can_you_do
import com.tono.app.resources.chat_suggest_what_can_you_do_prompt
import org.jetbrains.compose.resources.stringResource
import wang.harlon.chatbase.ui.ChatSuggestion
import wang.harlon.chatbase.ui.ChatSuggestionAction

/**
 * 欢迎页的建议动作。菲律宾用户多半冲着写歌来（tono 在菲律宾语里是「曲调」），先给他们写歌的入口；
 * 实验背景与读数方法见 TonoChatProjects 的 `菲律宾写歌实验.md`。
 *
 * 按时区认人而不是语言：当地手机的系统语言基本都是英语。
 * 这三个只把开头填进输入框，歌词或主题由用户补上再发送：直接发送会白花一次额度换来一句「把歌词发给我」。
 * 读数靠服务端 chat_logs 里的提问以这里的 prompt 开头，改 prompt 要同步改那份文档里的 SQL。
 */
@Composable
fun chatSuggestions(): List<ChatSuggestion> {
    val philippines = remember { getTimeZoneId() == "Asia/Manila" }
    val general = ChatSuggestion(
        label = stringResource(Res.string.chat_suggest_what_can_you_do),
        prompt = stringResource(Res.string.chat_suggest_what_can_you_do_prompt),
    )
    val image = ChatSuggestion(stringResource(Res.string.chat_suggest_image), action = ChatSuggestionAction.ATTACH_IMAGE)
    if (!philippines) return listOf(image, general)
    return listOf(
        ChatSuggestion(stringResource(Res.string.chat_suggest_ph_chords), stringResource(Res.string.chat_suggest_ph_chords_prompt) + "\n", action = ChatSuggestionAction.FILL_INPUT),
        ChatSuggestion(stringResource(Res.string.chat_suggest_ph_lyrics), stringResource(Res.string.chat_suggest_ph_lyrics_prompt) + " ", action = ChatSuggestionAction.FILL_INPUT),
        ChatSuggestion(stringResource(Res.string.chat_suggest_ph_polish), stringResource(Res.string.chat_suggest_ph_polish_prompt) + "\n", action = ChatSuggestionAction.FILL_INPUT),
        image,
        general,
    )
}
