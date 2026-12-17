package cn.evolvefield.onebot.client.connection

import cn.evolvefield.onebot.client.config.BotConfig
import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.client.handler.ActionHandler
import cn.evolvefield.onebot.client.handler.EventHolder
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import net.mamoe.mirai.event.events.BotOfflineEvent
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.slf4j.Logger
import java.net.URI

/**
 * Project: onebot-client
 * Author: cnlimiter
 * Date: 2023/4/4 2:20
 * Description:
 */
internal class WSClient(
    override val scope: CoroutineScope,
    private val config: BotConfig,
    uri: URI,
    override val logger: Logger,
    override val actionHandler: ActionHandler,
    private val retryTimes: Int = 5,
    private val retryWaitMills: Long = 5000L,
    private val retryRestMills: Long = 60000L,
    header: Map<String, String> = mapOf(),
) : WebSocketClient(uri, header), IAdapter {
    internal var botConsumer: suspend (Bot) -> Unit = {}
    override val eventMutex = Mutex()
    override val eventsHolder: MutableMap<Long, MutableList<EventHolder>> = mutableMapOf()
    private val lifecycle = Any()
    private val connectDef = CompletableDeferred<Boolean>()
    private var retryJob: Job? = null
    private var retryCount = 0
    private var closeHandled = false
    @Volatile private var stopped = false
    private val resetting = ThreadLocal<Boolean>()
    @Volatile private var loginBot: Bot? = null
    private var parentHandle: DisposableHandle? = null

    init {
        connectionLostTimeout = Math.max(0, config.heartbeatCheckSeconds)
        @OptIn(InternalCoroutinesApi::class)
        parentHandle = (config.parentJob ?: scope.coroutineContext[Job])?.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { close() }
    }

    suspend fun createBot(): Bot {
        val bot = Bot(this, this, config, actionHandler)
        botConsumer.invoke(bot)
        loginBot = bot
        return bot
    }

    suspend fun connectSuspend(): Boolean {
        connect()
        return try {
            connectDef.await()
        } catch (e: CancellationException) {
            close()
            throw e
        }
    }

    override fun onOpen(handshakedata: ServerHandshake) {
        if (stopped) {
            super.close()
            return
        }
        retryCount = 0
        logGuard.write { logger.info("▌ 已连接到服务器 ┈━═☆") }
        connectDef.complete(true)
    }

    override fun connect() {
        synchronized(lifecycle) {
            if (stopped || !scope.isActive || config.parentJob?.isActive == false) {
                connectDef.complete(false)
                return
            }
            closeHandled = false
            super.connect()
        }
    }

    private fun stopRetry() {
        synchronized(lifecycle) {
            stopped = true
            retryJob?.cancel()
        }
        parentHandle?.dispose()
        connectDef.complete(false)
    }

    override fun close() {
        // Java-WebSocket 1.5.7 在 reconnect -> reset -> closeBlocking 内也调用 close()。
        // 只有该线程的内部清理不代表用户停止，其他线程仍可在重置期间取消。
        if (resetting.get() != true) stopRetry()
        super.close()
    }

    override fun close(code: Int) {
        stopRetry()
        super.close(code)
    }

    override fun close(code: Int, message: String?) {
        stopRetry()
        super.close(code, message)
    }

    override fun onMessage(message: String) = onReceiveMessage(message)

    override fun onClose(code: Int, reason: String, remote: Boolean) {
        synchronized(lifecycle) {
            if (closeHandled) return
            closeHandled = true
        }
        actionHandler.onDisconnect(this)
        try {
            logGuard.write {
                logger.info(
                    "▌ 服务器连接因 {} 已关闭 (关闭码: {})",
                    reason.ifEmpty { "未知原因" },
                    CloseCode.valueOf(code) ?: code
                )
            }
        } finally {
            if (!stopped) retry()
            else loginBot?.eventDispatcher {
                broadcastAsync(BotOfflineEvent.Active(it, null))
            }
        }
    }

    private fun retry() {
        if (retryTimes < 1 || retryWaitMills < 0) {
            logGuard.write { logger.warn("连接失败，未开启自动重连，放弃连接") }
            stopRetry()
            loginBot?.eventDispatcher {
                broadcastAsync(BotOfflineEvent.Dropped(it, null))
            }
            return
        }
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (retryCount < retryTimes) {
                retryCount++
                val seconds = String.format("%.1f", retryWaitMills / 1000.0F)
                logGuard.write { logger.warn("等待 $seconds 秒后重连 (第 $retryCount/$retryTimes 次)") }
                delay(retryWaitMills)
            } else {
                retryCount = 0
                if (retryRestMills < 0) {
                    logGuard.write { logger.warn("重连次数耗尽... 放弃重试") }
                    stopRetry()
                    return@launch
                }
                val seconds = String.format("%.1f", retryRestMills / 1000.0F)
                logGuard.write { logger.warn("重连次数耗尽... 休息 $seconds 秒后重试") }
                delay(retryRestMills)
            }
            ensureActive()
            logGuard.write { logger.info("正在重连...") }
            ensureActive()
            resetting.set(true)
            try {
                reconnect()
            } finally {
                resetting.remove()
            }
        }
        synchronized(lifecycle) {
            if (stopped) job.cancel() else {
                retryJob = job
                job.start()
            }
        }
    }

    override fun onError(ex: Exception) {
        logGuard.write { logger.error("▌ 出现错误 {} 或未连接 ┈━═☆", ex.localizedMessage) }
    }

    companion object {
        suspend fun createAndConnect(
            scope: CoroutineScope,
            config: BotConfig,
            uri: URI,
            logger: Logger,
            actionHandler: ActionHandler,
            retryTimes: Int,
            retryWaitMills: Long,
            retryRestMills: Long,
            header: Map<String, String> = mapOf()
        ): WSClient? {
            val ws =
                WSClient(scope, config, uri, logger, actionHandler, retryTimes, retryWaitMills, retryRestMills, header)
            return ws.takeIf { ws.connectSuspend() }
        }

        fun create(
            scope: CoroutineScope,
            config: BotConfig,
            uri: URI,
            logger: Logger,
            actionHandler: ActionHandler,
            retryTimes: Int,
            retryWaitMills: Long,
            retryRestMills: Long,
            header: Map<String, String> = mapOf()
        ): WSClient {
            return WSClient(
                scope,
                config,
                uri,
                logger,
                actionHandler,
                retryTimes,
                retryWaitMills,
                retryRestMills,
                header
            )
        }
    }
}
