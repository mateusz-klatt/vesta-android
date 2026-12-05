package ie.klatt.vesta

import androidx.camera.core.ImageProxy
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Test

class HestiaQrAnalyzerTest {
    private var closed = 0

    @Test
    fun reportsOnlyTheFirstDecodedValueAndReleasesEveryFrame() {
        val decoded = ArrayDeque(listOf(null, "", "hestia-login:https://hestia.example#fixture", "second"))
        val payloads = mutableListOf<String>()
        val analyzer = HestiaQrAnalyzer({ _, onDecoded -> onDecoded(decoded.removeFirst()) }) { payloads += it }

        repeat(4) { analyzer.analyze(frame()) }

        assertEquals(listOf("hestia-login:https://hestia.example#fixture"), payloads)
        assertEquals(4, closed)
    }

    @Test
    fun skipsDecodingOnceFinished() {
        var reads = 0
        val analyzer = HestiaQrAnalyzer({ _, onDecoded ->
            reads++
            onDecoded("fixture")
        }) {}

        analyzer.analyze(frame())
        analyzer.analyze(frame())
        analyzer.analyze(frame())

        assertEquals(1, reads)
        assertEquals(3, closed)
    }

    private fun frame(): ImageProxy = Proxy.newProxyInstance(
        ImageProxy::class.java.classLoader,
        arrayOf(ImageProxy::class.java),
    ) { _, method, _ ->
        check(method.name == "close") { "Only close is expected, got ${method.name}" }
        closed++
        null
    } as ImageProxy
}
