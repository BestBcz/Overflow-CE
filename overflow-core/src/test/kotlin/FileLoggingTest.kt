import net.mamoe.mirai.utils.SimpleLogger
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import top.mrxiaom.overflow.internal.utils.LogFailureGuard
import top.mrxiaom.overflow.internal.utils.LoggerInFolder
import top.mrxiaom.overflow.internal.utils.WithFileLogger
import top.mrxiaom.overflow.internal.utils.getCurrentDate
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileLoggingTest {
    @TempDir
    lateinit var dir: File
    private val console = mutableListOf<String?>()
    private val inner = SimpleLogger("test") { _, message, _ -> console.add(message) }

    @Test
    fun unavailableDirectoryAtStartup() {
        val folder = dir.resolve("logs")
        folder.writeText("occupied")
        val logger = LoggerInFolder(javaClass.kotlin, "Bot.test", folder)
        logger.info("first")
        assertEquals("occupied", folder.readText())
        assertTrue(folder.delete())
        logger.info("recovered")
        assertTrue(folder.resolve("${getCurrentDate()}.log").readText().contains("recovered"))
    }

    @Test
    fun appendFailureWarnsOnceAndNextLineRecovers() {
        val file = dir.resolve("bot.log")
        val logger = WithFileLogger(inner, file)
        logger.info("before")
        assertTrue(file.readText().contains("before"))
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        repeat(20) { logger.info("message-$it") }
        assertEquals(22, console.size) // "before", 20 messages and a single warning
        repeat(20) { i -> assertEquals(1, console.count { it == "message-$i" }) }
        assertTrue(file.delete())
        logger.info("after")
        assertTrue(file.readText().contains("after"))
        assertFalse(file.readText().contains("message-"))
    }

    @Test
    fun rotationKeepsRecentLogsAndRecoversAfterBlockedDayChange() {
        var date = "2026-11-17"
        val logger = LoggerInFolder(javaClass.kotlin, "Bot.test", dir, today = { date })
        logger.info("previous")
        val old = dir.resolve("expired.log")
        old.writeText("expired")
        assertTrue(old.setLastModified(1L))
        val previous = dir.resolve("$date.log")
        date = "2026-12-17"
        val current = dir.resolve("$date.log")
        assertTrue(current.mkdir())
        logger.info("blocked")
        assertFalse(old.exists())
        assertTrue(previous.readText().contains("previous"))
        assertFalse(previous.readText().contains("blocked"))
        assertTrue(current.delete())
        logger.info("recovered")
        assertTrue(current.readText().contains("recovered"))
    }

    @Test
    fun guardOnlyHandlesFileAccessErrors() {
        val guard = LogFailureGuard { console.add(it) }
        guard.write { throw SecurityException("restricted") }
        assertEquals(1, console.size)
        assertFailsWith<CancellationException> { guard.write { throw CancellationException() } }
        assertFailsWith<IllegalStateException> { guard.write { error("bug") } }
        assertFailsWith<AssertionError> { guard.write { throw AssertionError() } }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun windowsSharingViolation() {
        val file = dir.resolve("locked.log")
        val logger = WithFileLogger(inner, file)
        logger.info("first")
        Files.newByteChannel(file.toPath(), StandardOpenOption.READ,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE).use {
            logger.info("locked")
        }
        logger.info("restored")
        assertEquals(1, console.count { it == "locked" })
        assertFalse(file.readText().contains("locked"))
        assertTrue(file.readText().contains("restored"))
    }
}
