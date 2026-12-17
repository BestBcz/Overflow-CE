package top.mrxiaom.overflow.internal.utils

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import net.mamoe.mirai.utils.*
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass

@Suppress("INVISIBLE_MEMBER")
internal fun MiraiLogger.subLogger(name: String): MiraiLogger {
    return net.mamoe.mirai.internal.utils.subLoggerImpl(this, name)
}
internal fun MiraiLogger.asCoroutineExceptionHandler(
    priority: SimpleLogger.LogPriority = SimpleLogger.LogPriority.ERROR,
): CoroutineExceptionHandler {
    return CoroutineExceptionHandler { context, e ->
        call(
            priority,
            context[CoroutineName]?.let { "Exception in coroutine '${it.name}'." } ?: "Exception in unnamed coroutine.",
            e
        )
    }
}

internal fun getCurrentDate() = LocalDate.now().toString()

/** 仅用于日志输出。告警必须绕过失败的输出目标，且不包含原消息或异常中的敏感信息。 */
internal class LogFailureGuard(private val warn: (String) -> Unit = System.err::println) {
    private var lastWarning: Long? = null

    fun write(block: () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            report(e)
        } catch (e: SecurityException) {
            report(e)
        }
    }

    @Synchronized
    private fun report(e: Exception) {
        val now = System.nanoTime()
        if (lastWarning?.let { now - it < TimeUnit.MINUTES.toNanos(1) } == true) return
        lastWarning = now
        val message = "日志写入失败 (${e.javaClass.simpleName})，下一条将再次尝试。此告警每分钟最多一次。"
        try {
            warn(message)
        } catch (_: IOException) {
            System.err.println(message)
        } catch (_: SecurityException) {
            System.err.println(message)
        }
    }
}

private val doNothing: (priority: SimpleLogger.LogPriority, message: String?, e: Throwable?) -> Unit =
    { _: SimpleLogger.LogPriority, _: String?, _: Throwable? -> error("stub") }

/**
 * 将日志写入('append')到特定文件夹中的文件. 每日日志独立保存.
 *
 * @see PlatformLogger 查看格式信息
 */
internal class LoggerInFolder @JvmOverloads constructor(
    requester: KClass<*>,
    identity: String,
    private val directory: File = File(identity),
    /**
     * 保留日志文件多长时间. 毫秒数
     */
    private val retain: Long = 1.weeksToMillis,
    private val today: () -> String = ::getCurrentDate
) : SimpleLogger("", doNothing) {
    private val inner = MiraiLogger.Factory.create(requester, identity)
    private val guard = LogFailureGuard(inner::warning)

    private fun checkOutdated() {
        val current = currentTimeMillis()
        directory.walk().filter(File::isFile).filter { current - it.lastModified() > retain }.forEach {
            it.delete()
        }
    }

    private var date = today()
    private var delegate = WithFileLogger(inner, File(directory, "$date.log"), guard)

    @Synchronized
    private fun currentLogger(): WithFileLogger {
        val now = today()
        if (date != now) {
            date = now
            delegate = WithFileLogger(inner, File(directory, "$date.log"), guard)
            guard.write { checkOutdated() }
        }
        return delegate
    }

    override val logger: (priority: LogPriority, message: String?, e: Throwable?) -> Unit =
        { priority: LogPriority, message: String?, e: Throwable? ->
            currentLogger().call(priority, message, e)
        }
}

/**
 * 将日志写入('append')到特定文件.
 *
 * @see PlatformLogger 查看格式信息
 */
internal class WithFileLogger(
    val logger: MiraiLogger,
    file: File,
    guard: LogFailureGuard = LogFailureGuard(logger::warning)
) : MiraiLogger, PlatformLogger(logger.identity, {
    synchronized(logger) {
        // appendText 自行创建文件。每次重新打开，解除占用或恢复目录后即可继续写入。
        guard.write {
            file.parentFile?.let { parent -> if (!parent.isDirectory) parent.mkdirs() }
            file.appendText(it + "\n")
        }
    }
}, false) {
    // Implementation notes v2.5.0:
    // Extending `PlatformLogger` for binary compatibility for JVM target only.
    // See actual declaration in androidMain for a better impl (implements `MiraiLogger` only)

    public constructor(logger: MiraiLogger) : this(logger, File("${logger.identity}-${getCurrentDate()}.log"))

    override fun debug0(message: String?) {
        logger.debug(message)
        super.debug0(message)
    }

    override fun error0(message: String?) {
        logger.error(message)
        super.error0(message)
    }

    override fun info0(message: String?) {
        logger.info(message)
        super.info0(message)
    }

    override fun verbose0(message: String?) {
        logger.verbose(message)
        super.verbose0(message)
    }

    override fun warning0(message: String?) {
        logger.warning(message)
        super.warning0(message)
    }
}
