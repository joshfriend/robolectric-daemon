package com.fueledbycaffeine.robolectricdaemon.functionaltest

import com.fueledbycaffeine.robolectricdaemon.DaemonContract
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.DaemonProject
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.DaemonProject.Companion.PRODUCTION
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.DaemonProject.Companion.STATE
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.DaemonProject.Companion.production
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.build
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.buildAndFail
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.configurationCacheReused
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.file
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.workerPids
import com.fueledbycaffeine.robolectricdaemon.functionaltest.fixtures.write
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource

class JUnitPlatformEngineFunctionalTest {
  private val test = ":lib:testDebugUnitTest"

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = ["6.1.3"])
  fun `Develocity predictive selection runs tests on warm workers`(junitVersion: String?) {
    val project = DaemonProject().build()
    val settings = project.file("settings.gradle")
    settings.writeText(
      settings
        .readText()
        .replace(
          "plugins {",
          "plugins {\n  id 'com.gradle.develocity' version '4.6.1'",
        )
    )
    settings.appendText(
      """

      develocity {
        server = 'https://127.0.0.1:1'
        buildScan { publishing.onlyIf { false } }
      }
      """
        .trimIndent()
    )
    val junitDependencies =
      if (junitVersion == null) ""
      else
        """
        dependencies {
          testImplementation platform('org.junit:junit-bom:$junitVersion')
          testRuntimeOnly 'org.junit.vintage:junit-vintage-engine'
          testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
        }
        """
          .trimIndent()
    project
      .file("lib/build.gradle")
      .appendText(
        """

        $junitDependencies
        def pts = providers.gradleProperty('pts').map { it.toBoolean() }.orElse(true)
        tasks.withType(Test).configureEach {
          useJUnit()
          develocity.predictiveTestSelection.enabled = pts
        }
        """
          .trimIndent()
      )
    try {
      val first = project.build(test, "--rerun")
      assertWithMessage(first.output).that(first.output).contains("2 tests, 0 failed")
      assertThat(first.workerPids).isNotEmpty()
      assertThat(
          project
            .file("lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.SandboxTest.xml")
            .readText()
        )
        .contains("failures=\"0\"")
      val cached = project.build(test, "--rerun")
      assertThat(cached.configurationCacheReused).isTrue()
      assertWithMessage(cached.output).that(cached.output).contains("2 tests, 0 failed")
      assertThat(cached.workerPids).isEqualTo(first.workerPids)
      val filtered = project.build(test, "--rerun", "--tests", "*SandboxTest")
      assertWithMessage(filtered.output).that(filtered.output).contains("1 tests, 0 failed")
      assertThat(filtered.workerPids).isEqualTo(first.workerPids)
      val enabled = project.build(test, "--rerun", "-Ppts=false")
      assertWithMessage(enabled.output).that(enabled.output).contains("2 tests, 0 failed")
      assertThat(enabled.workerPids).isNotEmpty()
    } finally {
      project.build(":lib:stopRobolectricDaemon")
    }
  }

  @Test
  fun `no matching tests do not start workers`() {
    val project = DaemonProject().build()
    try {
      val missing = project.buildAndFail(test, "--tests", "com.example.lib.ExampleTest.missing")
      assertThat(missing.output).contains("No tests found for given includes")
      assertThat(missing.workerPids).isEmpty()
      assertThat(project.file("$STATE/jars").exists()).isFalse()
      assertThat(project.file("$STATE/worker-1").exists()).isFalse()
    } finally {
      project.build(":lib:stopRobolectricDaemon")
    }
  }

  @Test
  fun `build script and command line filters select remote tests`() {
    val project = DaemonProject().build()
    project
      .file("lib/src/test/kotlin/com/example/lib/SelectedTest.kt")
      .writeText(
        """
        package com.example.lib

        import org.junit.Test
        import org.junit.Assert.fail

        class SelectedTest {
          @Test fun included() {}
          @Test fun alsoIncluded() {}
          @Test fun excluded() { fail("excluded test ran") }
        }
        """
          .trimIndent()
      )
    project
      .file("lib/build.gradle")
      .appendText(
        """

        tasks.withType(Test).configureEach {
          filter {
            includeTestsMatching '*SelectedTest'
            excludeTestsMatching '*SelectedTest.excluded'
          }
        }
        """
          .trimIndent()
      )
    try {
      val filtered = project.build(test)
      assertWithMessage(filtered.output).that(filtered.output).contains("2 tests, 0 failed")
      val selected = project.build(test, "--tests", "*SelectedTest.included")
      assertWithMessage(selected.output).that(selected.output).contains("1 tests, 0 failed")
    } finally {
      project.build(":lib:stopRobolectricDaemon")
    }
  }

  @Test
  fun `engine preserves parameterized tests skips lifecycle failures and local fallback`() {
    val project = DaemonProject().build()
    project
      .file("lib/src/test/kotlin/com/example/lib/EngineTest.kt")
      .writeText(
        """
        package com.example.lib

        import org.junit.AfterClass
        import org.junit.BeforeClass
        import org.junit.Assert.assertTrue
        import org.junit.Assert.fail
        import org.junit.Assume.assumeTrue
        import org.junit.Ignore
        import org.junit.Test
        import org.junit.runner.RunWith
        import org.junit.runner.Description
        import org.junit.runner.Runner
        import org.junit.runner.notification.RunNotifier
        import org.junit.runners.Parameterized
        import org.junit.runners.Suite

        class LegacyEngineTest : junit.framework.TestCase() {
          fun testLegacy() { assertTrue(true) }
        }

        @RunWith(Parameterized::class)
        class ParameterizedBridgeTest(private val value: Int) {
          @Test fun value() {
            println("remote-value-" + value)
            assertTrue(value > 0)
          }
          @Test fun assumption() { assumeTrue(false) }
          @Ignore @Test fun ignored() { fail("must not run") }
          companion object {
            @JvmStatic @Parameterized.Parameters(name = "{index}: value*{0}")
            fun parameters() = listOf(arrayOf(1), arrayOf(2))
          }
        }

        @Ignore
        class IgnoredBridgeTest {
          @Test fun ignoredClass() { fail("must not run") }
        }

        class BeforeClassBridgeTest {
          @Test fun body() { fail("must not run") }
          companion object {
            @JvmStatic @BeforeClass fun before() { fail("remote-before-class") }
          }
        }

        @RunWith(DynamicBridgeRunner::class)
        class DynamicBridgeTest

        class DynamicBridgeRunner(private val type: Class<*>) : Runner() {
          private val declared = Description.createTestDescription(type, "declared")
          private val description = Description.createSuiteDescription(type).apply { addChild(declared) }
          override fun getDescription() = description
          override fun run(notifier: RunNotifier) {
            for (test in listOf(declared, Description.createTestDescription(type, "runtime"))) {
              notifier.fireTestStarted(test)
              notifier.fireTestFinished(test)
            }
          }
        }

        @RunWith(DuplicateBridgeRunner::class)
        class DuplicateBridgeTest

        class DuplicateBridgeRunner(type: Class<*>) : Runner() {
          private val tests = listOf(
            Description.createTestDescription(type.name, "same", "first"),
            Description.createTestDescription(type.name, "same", "second")
          )
          private val description = Description.createSuiteDescription(type).apply { tests.forEach(::addChild) }
          override fun getDescription() = description
          override fun run(notifier: RunNotifier) {
            tests.forEach {
              notifier.fireTestStarted(it)
              notifier.fireTestFinished(it)
            }
          }
        }

        class LifecycleBridgeTest {
          @Test fun body() {}
          companion object {
            @JvmStatic @AfterClass fun after() { fail("remote-after-class") }
          }

          object SuiteState { var before = false }

          @RunWith(Suite::class)
          @Suite.SuiteClasses(SuiteChildBridgeTest::class)
          class SuiteBridgeTest {
            companion object {
              @JvmStatic @BeforeClass fun before() { SuiteState.before = true }
              @JvmStatic @AfterClass fun after() { SuiteState.before = false }
            }
          }

          class SuiteChildBridgeTest {
            @Test fun runsInsideSuite() { assertTrue(SuiteState.before) }
          }

          @RunWith(UnfilterableBridgeRunner::class)
          class CustomRunnerBridgeTest

          class UnfilterableBridgeRunner(type: Class<*>) : Runner() {
            private val description = Description.createTestDescription(type, "custom")
            override fun getDescription() = description
            override fun run(notifier: RunNotifier) {
              notifier.fireTestStarted(description)
              println("custom-runner")
              notifier.fireTestFinished(description)
            }
          }
        }
        """
          .trimIndent()
      )
    try {
      val legacy = project.build(test, "--tests", "*LegacyEngineTest")
      assertWithMessage(legacy.output).that(legacy.output).contains("1 tests, 0 failed")
      val parameterized = project.build(test, "--tests", "*ParameterizedBridgeTest")
      assertWithMessage(parameterized.output).that(parameterized.output).contains("remote-value-1")
      val report =
        project.file(
          "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.ParameterizedBridgeTest.xml"
        )
      assertThat(report.readText()).contains("tests=\"6\"")
      assertThat(report.readText()).contains("skipped=\"4\"")
      assertThat(report.readText()).contains("value[0: value*1]")
      val filtered = project.build(test, "--tests", "*ParameterizedBridgeTest.value")
      assertWithMessage(filtered.output).that(filtered.output).contains("2 tests, 0 failed")
      assertThat(report.readText()).contains("tests=\"2\"")
      val suite = project.build(test, "--tests", "*SuiteBridgeTest")
      assertWithMessage(suite.output).that(suite.output).contains("1 tests, 0 failed")
      val custom = project.build(test, "--tests", "*CustomRunnerBridgeTest")
      assertWithMessage(custom.output).that(custom.output).contains("1 tests, 0 failed")
      assertWithMessage(custom.output).that(custom.output).contains("custom-runner")

      val dynamic = project.build(test, "--tests", "*DynamicBridgeTest")
      assertWithMessage(dynamic.output).that(dynamic.output).contains("2 tests, 0 failed")
      val dynamicReport =
        project
          .file(
            "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.DynamicBridgeTest.xml"
          )
          .readText()
      assertThat(dynamicReport).contains("tests=\"2\"")
      assertThat(dynamicReport).contains("runtime")
      val duplicates = project.build(test, "--tests", "*DuplicateBridgeTest")
      assertWithMessage(duplicates.output).that(duplicates.output).contains("2 tests, 0 failed")
      assertThat(
          project
            .file(
              "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.DuplicateBridgeTest.xml"
            )
            .readText()
        )
        .contains("tests=\"2\"")

      val ignored = project.build(test, "--tests", "*IgnoredBridgeTest")
      assertWithMessage(ignored.output).that(ignored.output).doesNotContain("must not run")
      assertThat(
          project
            .file(
              "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.IgnoredBridgeTest.xml"
            )
            .readText()
        )
        .contains("skipped=\"1\"")

      val lifecycle = project.buildAndFail(test, "--tests", "*LifecycleBridgeTest")
      assertWithMessage(lifecycle.output).that(lifecycle.output).contains("FAILED")
      assertThat(
          project
            .file(
              "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.LifecycleBridgeTest.xml"
            )
            .readText()
        )
        .contains("remote-after-class")

      val before = project.buildAndFail(test, "--tests", "*BeforeClassBridgeTest")
      assertThat(before.output).doesNotContain("must not run")
      assertThat(
          project
            .file(
              "lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.BeforeClassBridgeTest.xml"
            )
            .readText()
        )
        .contains("remote-before-class")

      project
        .file("lib/build.gradle")
        .appendText("\ntasks.withType(Test).configureEach { ignoreFailures = true }\n")
      project.build(test, "--tests", "*LifecycleBridgeTest")
      project
        .file("lib/build.gradle")
        .appendText("\ntasks.withType(Test).configureEach { forkEvery = 1 }\n")
      val local = project.build(test, "--tests", "*ExampleTest")
      assertWithMessage(local.output).that(local.output).doesNotContain("Robolectric worker:")
    } finally {
      project.build(":lib:stopRobolectricDaemon")
    }
  }

  @Test
  fun `available workers drain the queue within one project epoch`() {
    val project = DaemonProject().build()
    project
      .file("lib/src/test/kotlin/com/example/lib/QueueTest.kt")
      .writeText(
        """
        package com.example.lib

        import java.io.File
        import org.junit.Assert.assertEquals
        import org.junit.Assert.assertNull
        import org.junit.Assert.assertTrue
        import org.junit.Test

        object QueueState {
          var pid: Long? = null

          fun await(name: String) {
            val file = File("build/" + name)
            val deadline = System.nanoTime() + 20_000_000_000L
            while (!file.exists() && System.nanoTime() < deadline) {
              Thread.sleep(20)
            }
            assertTrue("Timed out waiting for " + name, file.exists())
          }
        }

        class AQueueTest {
          @Test(timeout = 30_000)
          fun waitsForQueuedClass() {
            assertNull(QueueState.pid)
            File("build/queue-started").writeText("started")
            QueueState.await("queue-completed")
          }
        }

        class BQueueTest {
          @Test
          fun setsProjectState() {
            assertNull(QueueState.pid)
            QueueState.pid = ProcessHandle.current().pid()
          }
        }

        class CQueueTest {
          @Test(timeout = 30_000)
          fun runsOnAvailableWorker() {
            QueueState.await("queue-started")
            assertEquals(ProcessHandle.current().pid(), QueueState.pid)
            File("build/queue-completed").writeText("completed")
          }

          class Nested {
            @Test
            fun staysWithTopLevelClass() {
              assertEquals(ProcessHandle.current().pid(), QueueState.pid)
            }
          }
        }
        """
          .trimIndent()
      )
    try {
      // Equal unknown durations would pre-partition A+C together, stranding C behind A.
      val cold = project.build(test, "-Pforks=2", "--tests", "*QueueTest*")
      assertWithMessage(cold.output).that(cold.output).contains("4 tests, 0 failed")
      assertThat(cold.workerPids).hasSize(2)
      assertThat(cold.output).contains("request=1 base=1 epoch=1 reload=full(new-worker)")
      assertThat(Regex("request=1 base=1 epoch=1").findAll(cold.output).count()).isEqualTo(2)

      project.file("lib/build/queue-started").delete()
      project.file("lib/build/queue-completed").delete()
      // Stale, equal timings must not strand C on the blocked worker on a warm run either.
      project
        .file("$STATE/${DaemonContract.DURATIONS_FILE}")
        .writeText(
          """
          com.example.lib.AQueueTest=100
          com.example.lib.BQueueTest=100
          com.example.lib.CQueueTest=100
          """
            .trimIndent()
        )
      project.write(PRODUCTION, production(1, member = "val queueRevision = 2"))
      val warm = project.build(test, "-Pforks=2", "--tests", "*QueueTest*")
      assertWithMessage(warm.output).that(warm.output).contains("4 tests, 0 failed")
      assertThat(warm.workerPids).isEqualTo(cold.workerPids)
      assertThat(warm.output).contains("request=2 base=1 epoch=2 reload=project")
      assertThat(Regex("request=2 base=1 epoch=2").findAll(warm.output).count()).isEqualTo(2)
      for (name in listOf("AQueueTest", "BQueueTest", "CQueueTest", "CQueueTest${'$'}Nested")) {
        val report =
          project.file("lib/build/test-results/testDebugUnitTest/TEST-com.example.lib.$name.xml")
        assertThat(report.readText()).contains("tests=\"1\"")
      }
    } finally {
      project.build(":lib:stopRobolectricDaemon")
    }
  }
}
