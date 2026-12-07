package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals

/** Command forms taken from recorded agent transcripts. */
class AgentCheckerUseTest {

    private fun count(command: String) = AgentCheckerUse.count(command, "checkerPass").let { it.helperRuns to it.byHandRuns }

    @Test
    fun `helper runs are counted however they are wrapped`() {
        assertEquals(1 to 0, count("./run-checker.sh"))
        assertEquals(1 to 0, count("cd /workspace && ./run-checker.sh 2>&1 | tee /tmp/c1.log | grep -E 'error:|BUILD' | tail -80"))
        assertEquals(1 to 0, count("bash run-checker.sh > /tmp/out.txt 2>&1; echo \"EXIT=$?\""))
        assertEquals(1 to 0, count("PATH=/tmp/bin:\$PATH ORG_GRADLE_PROJECT_zig.executable=/usr/bin/true ./run-checker.sh"))
        assertEquals(1 to 0, count("cd /workspace && env 'ORG_GRADLE_PROJECT_zig.executable=/tmp/zig' PATH=/tmp/b:\$PATH ./run-checker.sh"))
        assertEquals(2 to 0, count("timeout 600 ./run-checker.sh\n./run-checker.sh"))
    }

    @Test
    fun `by-hand runs are Gradle invocations of the checker task`() {
        assertEquals(0 to 1, count("export CF_PROCESSOR=x CF_AQUALS=\"a,b\"; ./gradlew checkerPass --init-script /harness/checker.init.gradle 2>&1 | tail"))
        assertEquals(0 to 1, count("CF_AQUALS='a;b' \\\n  ./gradlew \\\n  :core:checkerPass --offline"))
        assertEquals(0 to 1, count("bash -c \"cd /workspace && ./gradlew --offline :checkerPass\""))
        assertEquals(0 to 1, count("( timeout -k 5 900 /workspace/gradlew checkerPass )"))
        assertEquals(1 to 1, count("./run-checker.sh || ./gradlew checkerPass"))
    }

    @Test
    fun `reading or searching the helper is not running it`() {
        assertEquals(0 to 0, count("cat run-checker.sh; ls .agent-libs"))
        assertEquals(0 to 0, count("grep -n 'gradlew.*checkerPass' run-checker.sh"))
        assertEquals(0 to 0, count("./run-compile.sh && ./gradlew compileJava"))
        assertEquals(0 to 0, count("echo \"do not run ./gradlew checkerPass\""))
        assertEquals(0 to 0, count("./gradlew help --task checkerPassOther"))
    }
}
