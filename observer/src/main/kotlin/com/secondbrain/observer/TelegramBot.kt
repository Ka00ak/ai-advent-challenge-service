package com.secondbrain.observer

import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

class TelegramBot(
    private val client: TelegramClient,
    private val allowedChatIds: Set<String>,
    private val onMessage: suspend (chatId: String, text: String) -> String,
) {
    @Volatile
    private var running = true
    private var offset = 0L
    private var worker: Thread? = null

    fun start() {
        if (!client.configured) {
            println("[telegram] TELEGRAM_BOT_TOKEN не задан — бот вопросов отключён (отчёты идут в лог).")
            return
        }
        if (allowedChatIds.isEmpty()) {
            println("[telegram] TELEGRAM_CHAT_ID/TELEGRAM_ALLOWED_CHAT_IDS не заданы — входящие вопросы игнорируются.")
            return
        }
        worker = thread(isDaemon = true, name = "telegram-bot") {
            println("[telegram] polling started, allowed chats=${allowedChatIds.joinToString(",")}")
            while (running) {
                try {
                    val updates = runBlocking { client.getUpdates(offset, 25) }
                    for (update in updates) {
                        offset = maxOf(offset, update.updateId + 1)
                        if (update.chatId !in allowedChatIds) {
                            println("[telegram] ignore message from unauthorized chat=${update.chatId}")
                            continue
                        }
                        val reply = runCatching {
                            runBlocking { onMessage(update.chatId, update.text) }
                        }.getOrElse {
                            System.err.println("[telegram] handler error: ${it.message}")
                            "Ошибка обработки запроса: ${it.message}"
                        }
                        if (reply.isNotBlank()) {
                            runCatching { runBlocking { client.sendMessage(update.chatId, reply) } }
                                .onFailure { System.err.println("[telegram] reply failed: ${it.message}") }
                        }
                    }
                } catch (e: Exception) {
                    if (running) {
                        System.err.println("[telegram] polling error: ${e.message}")
                        runCatching { Thread.sleep(2000) }
                    }
                }
            }
        }
    }

    fun stop() {
        running = false
        worker?.interrupt()
    }
}
