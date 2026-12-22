package cn.evolvefield.onebot.client.connection

import cn.evolvefield.onebot.client.config.BotConfig
import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.client.handler.ActionHandler
import cn.evolvefield.onebot.client.handler.EventHolder
import cn.evolvefield.onebot.sdk.util.nullableString
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import net.mamoe.mirai.event.events.BotOfflineEvent
import org.java_websocket.WebSocket
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.framing.Framedata
import org.java_websocket.handshake.ServerHandshake
import org.slf4j.Logger
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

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
) : WebSocketClient(uri, Draft_6455(), header, config.handshakeTimeoutMillis), IAdapter {
    internal var botConsumer: suspend (Bot) -> Unit = {}
    override val eventMutex = Mutex()
    override val eventsHolder: MutableMap<Long, MutableList<EventHolder>> = mutableMapOf()
    private val lifecycle = Any()
    private val connectDef = CompletableDeferred<Boolean>()
    private val resetting = ThreadLocal<Boolean>()
    private var parentHandle: DisposableHandle? = null
    private var watchdog: Job? = null
    private var retryJob: Job? = null
    private var pending: RetryPlan? = null
    private var retryCount = 0
    private var reconnects = 0L
    private var closeHandled = false
    private var manual = false
    private var phase = ConnectionPhase.CONNECTING
    private var handshakeStarted = 0L
    private var pongDeadlineBase = 0L
    private var responseDeadlineBase = 0L
    private var probe: LoginCheck? = null
    private var probeRetried = false
    private var checkEcho = 0L
    private var lastResponse: Long? = null
    private var lastClose: String? = null
    private var lastClosedAt: Long? = null
    @Volatile private var lastSent: Long? = null
    @Volatile private var lastReceived: Long? = null
    @Volatile private var lastPong: Long? = null
    @Volatile private var stopped = false
    @Volatile private var verification: LoginCheck? = null
    @Volatile private var loginBot: Bot? = null

    init {
        connectionLostTimeout = config.heartbeatCheckSeconds.coerceAtLeast(0)
        @OptIn(InternalCoroutinesApi::class)
        parentHandle = (config.parentJob ?: scope.coroutineContext[Job])?.invokeOnCompletion(
            onCancelling = true,
            invokeImmediately = true,
        ) { close() }
    }

    fun status(): ConnectionStatus = synchronized(lifecycle) {
        ConnectionStatus(phase, loginBot?.id?.takeIf { it > 0 }, reconnects, retryCount, retryTimes,
            pending?.remainingMillis(), config.heartbeatCheckSeconds, lastSent, lastReceived, lastResponse, lastPong,
            lastClose, lastClosedAt)
    }

    suspend fun createBot(): Bot {
        val bot = Bot(this, this, config, actionHandler)
        try {
            botConsumer.invoke(bot)
            loginBot = bot
            return bot
        } finally {
            // 初始化失败时没有 Bot 接管连接，必须一起结束巡检。
            if (loginBot !== bot) close()
        }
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

    override fun connect() {
        synchronized(lifecycle) {
            if (stopped || !scope.isActive || config.parentJob?.isActive == false) {
                stopRetry()
                return
            }
            closeHandled = false
            phase = ConnectionPhase.CONNECTING
            handshakeStarted = System.nanoTime()
            super.connect()
            if (watchdog == null) {
                activeClients.add(this)
                watchdog = scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(500)
                        checkHealth()
                    }
                }
            }
        }
    }

    override fun onOpen(handshakedata: ServerHandshake) {
        val session = connection
        val check = synchronized(lifecycle) {
            if (stopped || closeHandled) return@synchronized null
            pongDeadlineBase = System.nanoTime()
            val account = loginBot?.id ?: 0L
            if (account > 0) {
                phase = ConnectionPhase.VERIFYING
                LoginCheck(account, --checkEcho).also { verification = it }
            } else null
        }
        if (stopped) {
            super.close()
        } else if (check != null) {
            sendCheck(session, check)
        } else {
            markOnline(null)
        }
    }

    private fun sendCheck(session: WebSocket, check: LoginCheck) {
        try {
            session.send(check.request)
            lastSent = System.currentTimeMillis()
        } catch (_: WebsocketNotConnectedException) {
            session.closeConnection(1006, "登录核验发送失败")
        }
    }

    private fun markOnline(check: LoginCheck?) {
        synchronized(lifecycle) {
            if (stopped || closeHandled || verification !== check) return
            phase = ConnectionPhase.ONLINE
            responseDeadlineBase = System.nanoTime()
            if (check != null) lastResponse = System.currentTimeMillis()
            retryCount = 0
            verification = null
        }
        logGuard.write { logger.info(if (check == null) "▌ 已连接到服务器 ┈━═☆" else "▌ 重连成功，OneBot 登录账号核验通过") }
        connectDef.complete(true)
        check?.replay { if (isOpen) onReceiveMessage(it, this) }
    }

    // 物理连接成功后仍须核验原账号，避免把业务请求发送到其他 Bot。
    override fun isOpen(): Boolean = super.isOpen() && synchronized(lifecycle) { phase == ConnectionPhase.ONLINE }

    override fun send(text: String) {
        val session = connection
        if (!isOpen) throw WebsocketNotConnectedException()
        session.send(text)
        lastSent = System.currentTimeMillis()
    }

    override fun send(bytes: ByteArray) {
        val session = connection
        if (!isOpen) throw WebsocketNotConnectedException()
        session.send(bytes)
        lastSent = System.currentTimeMillis()
    }

    override fun onMessage(message: String) {
        lastReceived = System.currentTimeMillis()
        val check = verification
        if (check == null) {
            if (isOpen) onReceiveMessage(message, this)
            return
        }
        when (check.receive(message)) {
            LoginCheck.Result.WAIT -> return
            LoginCheck.Result.VERIFIED -> markOnline(check)
            LoginCheck.Result.REJECTED -> connection.closeConnection(1006, "登录核验失败")
            LoginCheck.Result.OVERFLOW -> connection.closeConnection(1006, "登录核验期间事件过多")
        }
    }

    override fun onActionResponse(json: JsonObject, source: WebSocket) {
        val result = synchronized(lifecycle) {
            val echo = json.nullableString("echo")?.toLongOrNull()
            val match = probe?.response(json) ?: LoginCheck.Result.WAIT
            // 迟到的探测回执不能确认新一轮探测，也不能误投递给业务 action。
            if (match == LoginCheck.Result.WAIT && echo != null && echo < 0) return
            if (echo != null && match != LoginCheck.Result.REJECTED) {
                lastResponse = System.currentTimeMillis()
                responseDeadlineBase = System.nanoTime()
            }
            if (match == LoginCheck.Result.VERIFIED) {
                probe = null
                probeRetried = false
            }
            match
        }
        when (result) {
            LoginCheck.Result.REJECTED -> connection.closeConnection(1006, "登录核验失败")
            LoginCheck.Result.WAIT -> super.onActionResponse(json, source)
            else -> Unit
        }
    }

    override fun onWebsocketPong(conn: WebSocket, frame: Framedata) {
        synchronized(lifecycle) {
            if (conn !== connection || closeHandled) return
            pongDeadlineBase = System.nanoTime()
            lastPong = System.currentTimeMillis()
        }
    }

    // 正常 Ping/Pong 由 Java-WebSocket 处理。独立巡检也覆盖尚未握手、核验超时和重试任务中断。
    private fun checkHealth() {
        val session: WebSocket
        val reason: String?
        var nextProbe: LoginCheck? = null
        synchronized(lifecycle) {
            if (stopped) return
            val plan = pending
            if (plan != null) {
                if (retryJob?.isActive != true) schedule(plan, phase == ConnectionPhase.RESTING)
                return
            }
            if (closeHandled) return
            session = connection
            val now = System.nanoTime()
            fun elapsed(start: Long) = TimeUnit.NANOSECONDS.toMillis(now - start)
            val check = verification
            val activeProbe = probe
            val account = loginBot?.id ?: 0L
            reason = when {
                phase == ConnectionPhase.CONNECTING && elapsed(handshakeStarted) >= config.handshakeTimeoutMillis ->
                    "WebSocket 握手超时"
                check != null && elapsed(check.started) >= config.loginTimeoutMillis -> "登录核验超时"
                phase != ConnectionPhase.ONLINE || config.heartbeatCheckSeconds <= 0 -> return
                elapsed(pongDeadlineBase) >= 3000L * config.heartbeatCheckSeconds -> "Pong 超时"
                account <= 0 -> return
                activeProbe != null && elapsed(activeProbe.started) < config.loginTimeoutMillis -> return
                activeProbe != null && responseDeadlineBase - activeProbe.started > 0 -> {
                    // 探测无回执，但正常请求已经获得了回应。
                    probe = null
                    probeRetried = false
                    return
                }
                activeProbe != null && probeRetried -> "OneBot 连续两次未响应"
                activeProbe != null || elapsed(responseDeadlineBase) >= 3000L * config.heartbeatCheckSeconds -> {
                    // 只探测只读接口，不重发用户请求。等待期间业务消息仍正常收发。
                    probeRetried = activeProbe != null
                    nextProbe = LoginCheck(account, --checkEcho)
                    probe = nextProbe
                    null
                }
                else -> return
            }
        }
        // 只关闭本次检查对应的底层连接，避免旧的超时事件误关新连接。
        if (reason != null) {
            session.closeConnection(1006, reason)
        } else {
            nextProbe?.let { sendCheck(session, it) }
        }
    }

    private fun stopRetry() {
        synchronized(lifecycle) {
            stopped = true
            phase = ConnectionPhase.STOPPED
            pending = null
            verification = null
            probe = null
            retryJob?.cancel()
            watchdog?.cancel()
            activeClients.remove(this)
        }
        parentHandle?.dispose()
        connectDef.complete(false)
    }

    override fun close() {
        // Java-WebSocket 1.5.7 在 reconnect -> reset -> closeBlocking 内也调用 close()。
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

    /** 手动重连也走同一个调度入口，不在命令线程中阻塞握手。 */
    fun requestReconnect(): Boolean {
        val session = synchronized(lifecycle) {
            if (stopped || manual) return false
            if (pending != null) {
                schedule(RetryPlan(0, "手动重连"))
                return true
            }
            if (closeHandled || phase != ConnectionPhase.ONLINE) return false
            manual = true
            connection
        }
        session.closeConnection(1006, "手动重连")
        return true
    }

    override fun onClose(code: Int, reason: String, remote: Boolean) {
        val description = when {
            stopped -> "主动关闭"
            remote -> "对端关闭"
            reason.contains("did not respond with a pong") -> "Pong 超时"
            reason in localReasons -> reason
            else -> "连接中断"
        } + " (${CloseCode.valueOf(code)?.name ?: code})"
        synchronized(lifecycle) {
            if (closeHandled) return
            closeHandled = true
            probe = null
            probeRetried = false
            verification = null
            lastClose = description
            lastClosedAt = System.currentTimeMillis()
        }
        actionHandler.onDisconnect(this)
        try {
            logGuard.write { logger.info("▌ 服务器连接已关闭，{}，关闭码 {}", description, code) }
        } finally {
            if (stopped) loginBot?.eventDispatcher {
                broadcastAsync(BotOfflineEvent.Active(it, null))
            } else retry()
        }
    }

    private fun retry() {
        synchronized(lifecycle) {
            if (stopped) return
            if (manual) {
                manual = false
                schedule(RetryPlan(0, "手动重连"))
                return
            }
            if (retryTimes < 1 || retryWaitMills < 0) {
                logGuard.write { logger.warn("连接失败，未开启自动重连，放弃连接") }
            } else if (retryCount < retryTimes) {
                retryCount++
                val wait = retryDelayMillis(retryWaitMills, config.retryMaxWaitMills, retryCount)
                val seconds = String.format("%.1f", wait / 1000.0)
                schedule(RetryPlan(wait, "等待 $seconds 秒后重连 (第 $retryCount/$retryTimes 次)"))
                return
            } else if (retryRestMills >= 0) {
                retryCount = 0
                val seconds = String.format("%.1f", retryRestMills / 1000.0)
                schedule(RetryPlan(retryRestMills, "重连次数耗尽... 休息 $seconds 秒后重试"), resting = true)
                return
            } else {
                logGuard.write { logger.warn("重连次数耗尽... 放弃重试") }
            }
        }
        stopRetry()
        loginBot?.eventDispatcher { broadcastAsync(BotOfflineEvent.Dropped(it, null)) }
    }

    // 在 lifecycle 锁内调度。巡检接管时复用原计划的截止时间和次数。
    private fun schedule(plan: RetryPlan, resting: Boolean = false) {
        pending = plan
        phase = if (resting) ConnectionPhase.RESTING else ConnectionPhase.WAITING
        retryJob?.cancel()
        retryJob = scope.launch(Dispatchers.IO) {
            logGuard.write { logger.warn(plan.description) }
            delay(plan.remainingMillis().coerceAtLeast(0))
            ensureActive()
            logGuard.write { logger.info("正在重连...") }
            synchronized(lifecycle) {
                if (stopped || pending !== plan || !isActive) return@launch
                pending = null
                reconnects++
            }
            resetting.set(true)
            try {
                reconnect()
            } catch (e: IllegalStateException) {
                onError(e)
                retry()
            } finally {
                resetting.remove()
            }
        }
    }

    override fun onError(ex: Exception) {
        logGuard.write { logger.error("▌ WebSocket 错误 {}", ex.javaClass.simpleName) }
    }

    companion object {
        private val localReasons = setOf(
            "手动重连", "WebSocket 握手超时", "登录核验超时", "登录核验失败",
            "登录核验期间事件过多", "登录核验发送失败", "Pong 超时", "OneBot 连续两次未响应"
        )
        private val activeClients = ConcurrentHashMap.newKeySet<WSClient>()
        fun activeStatuses(): List<ConnectionStatus> = activeClients.map { it.status() }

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
