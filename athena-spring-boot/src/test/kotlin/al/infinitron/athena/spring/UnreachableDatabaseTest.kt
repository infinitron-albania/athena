package al.infinitron.athena.spring

import al.infinitron.athena.report.ReportingWorker
import al.infinitron.athena.spring.testapp.TestApp
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.Test
import kotlin.test.assertNotNull

/** ATHENA's database is down: requests must behave exactly as before, and the worker must say what is wrong. */
@SpringBootTest(
    classes = [TestApp::class],
    properties = [
        "athena.mode=enforce",
        "athena.datasource.url=jdbc:postgresql://127.0.0.1:1/nothing",
        "athena.datasource.username=nobody",
        "athena.datasource.password=nothing",
    ],
)
class UnreachableDatabaseTest : FilterTestSupport() {

    @Autowired lateinit var worker: ReportingWorker

    @Test
    fun `requests still answer when athena's database is unreachable`() {
        repeat(3) { login("203.0.113.50").andExpect { status { isOk() } } }
        repeat(27) { login("203.0.113.50").andExpect { status { isTooManyRequests() } } }
        repeat(2) { things("gina").andExpect { status { isOk() } } }

        worker.flushNow()
        assertNotNull(worker.health().lastError)

        login("203.0.113.51").andExpect { status { isOk() } }
    }
}
