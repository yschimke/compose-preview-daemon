package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * B2.2 phase 2 — pins the daemon-side incremental rescan path.
 *
 * **Scan fixture.**
 * [`TestPreviewFixtures`][ee.schimke.composeai.daemon.fixtures.TestPreviewFixtures] carries two
 * `@TestPreview`-annotated methods on the test classpath. The `@TestPreview` annotation is the
 * daemon-test-only stand-in for `androidx.compose.ui.tooling.preview.Preview` — we can't depend on
 * the real Compose tooling artefact here without inverting
 * [LAYERING.md](../../../../../../docs/daemon/LAYERING.md). The tests construct
 * [IncrementalDiscovery] with `knownPreviewAnnotationFqns = setOf("...TestPreview")` so the scan
 * recognises it.
 */
val IncrementalDiscoveryTest by testSuite {
  testFixture {
    object {
      /** The `:daemon:core` test runtime classpath — what Gradle hands the JVM. */
      val testClasspath: List<Path> =
        System.getProperty("java.class.path")
          .split(File.pathSeparator)
          .filter { it.isNotBlank() }
          .map { Path.of(it) }

      val discovery =
        IncrementalDiscovery(
          classpath = testClasspath,
          knownPreviewAnnotationFqns = setOf(testPreviewFqn),
        )

      /** Packages the compiled `TestPreviewFixtures` classes off the test classpath into [jar]. */
      fun jarOfFixtureClasses(jar: Path, packagePath: String): Path =
        jarOfFixtureClasses(jar, packagePath, "TestPreviewFixtures")

      /** Packages the compiled fixture classes named with any of [prefixes] into [jar]. */
      fun jarOfFixtureClasses(jar: Path, packagePath: String, vararg prefixes: String): Path {
        val entries = fixtureClasses(packagePath, *prefixes)
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
          for (entry in entries) {
            out.putNextEntry(JarEntry("$packagePath/${entry.fileName}"))
            out.write(Files.readAllBytes(entry))
            out.closeEntry()
          }
        }
        return jar
      }

      fun copyFixtureClasses(dir: Path, packagePath: String, vararg prefixes: String) {
        Files.createDirectories(dir)
        for (entry in fixtureClasses(packagePath, *prefixes)) {
          Files.copy(entry, dir.resolve(entry.fileName.toString()))
        }
      }

      fun fixtureClasses(packagePath: String, vararg prefixes: String): List<Path> {
        val classesDir =
          testClasspath.firstOrNull { Files.isDirectory(it.resolve(packagePath)) }
            ?: error("fixture classes not found on the test classpath")
        val entries =
          Files.list(classesDir.resolve(packagePath)).use { stream ->
            stream
              .filter { file -> prefixes.any { file.fileName.toString().startsWith(it) } }
              .toList()
          }
        assertTrue(entries.isNotEmpty(), "expected compiled fixture classes in $classesDir")
        return entries
      }
    }
  }
    .asContextForEach {
      // -----------------------------------------------------------------------
      // DEFAULT_PREVIEW_ANNOTATION_FQNS
      // -----------------------------------------------------------------------
      /**
       * The mirrored set has to carry every `@Preview` the authoritative `:gradle-plugin` pass
       * reads, or the same file yields previews under Gradle and none in the editor. Asserted as
       * literals because `:daemon:core` cannot depend on `:gradle-plugin` — see the kdoc on the set
       * itself.
       */
      for (fqn in
        listOf(
          "androidx.compose.ui.tooling.preview.Preview",
          "androidx.compose.desktop.ui.tooling.preview.Preview",
          "org.jetbrains.compose.ui.tooling.preview.Preview",
        )) {
        test("default set carries the androidx, desktop and CMP Preview FQNs: $fqn") {
          assertTrue(
            fqn in IncrementalDiscovery.DEFAULT_PREVIEW_ANNOTATION_FQNS,
            "the mirrored default set must recognise $fqn",
          )
        }
      }

      // -----------------------------------------------------------------------
      // cheapPrefilter
      // -----------------------------------------------------------------------
      test("cheapPrefilter trips on text containing direct @Preview") {
        val file = Files.createTempFile("filter-direct", ".kt")
        Files.writeString(
          file,
          """
          package com.example

          @TestPreview
          fun Foo() {}
          """
            .trimIndent(),
        )
        try {
          assertTrue(discovery.cheapPrefilter(file, PreviewIndex.empty()))
        } finally {
          Files.deleteIfExists(file)
        }
      }

      test("cheapPrefilter trips on text containing fully-qualified @Preview") {
        val file = Files.createTempFile("filter-fqn", ".kt")
        Files.writeString(
          file,
          """
          package com.example

          @ee.schimke.composeai.daemon.fixtures.TestPreview
          fun Foo() {}
          """
            .trimIndent(),
        )
        try {
          assertTrue(discovery.cheapPrefilter(file, PreviewIndex.empty()))
        } finally {
          Files.deleteIfExists(file)
        }
      }

      test(
        "cheapPrefilter returns false on plain text with no preview annotation and no index hit",
      ) {
        val file = Files.createTempFile("filter-plain", ".kt")
        Files.writeString(
          file,
          """
          package com.example

          class Foo {
            fun bar() = 42
          }
          """
            .trimIndent(),
        )
        try {
          assertFalse(discovery.cheapPrefilter(file, PreviewIndex.empty()))
        } finally {
          Files.deleteIfExists(file)
        }
      }

      test("cheapPrefilter trips when file is currently in index even without text match") {
        val file = Files.createTempFile("filter-deleted-preview", ".kt")
        // A file that USED to have a preview, now doesn't (deletion case). The index still has the
        // preview anchored to this path; cheap pre-filter must still fire so the diff path can pick
        // up
        // the removal.
        Files.writeString(file, "// nothing to see here\n")
        val index =
          PreviewIndex.fromMap(
            path = null,
            byId =
              mapOf(
                "Foo" to
                  PreviewInfoDto(
                    id = "Foo",
                    className = "com.example.FooKt",
                    methodName = "Foo",
                    sourceFile = file.toString(),
                  ),
              ),
          )
        try {
          assertTrue(discovery.cheapPrefilter(file, index))
        } finally {
          Files.deleteIfExists(file)
        }
      }

      test("cheapPrefilter returns true on I-O failure (fail-safe)") {
        val nonExistent = Path.of("/nonexistent/probably-not-here-${System.nanoTime()}.kt")
        // I/O failure path → fail-safe true (so a transient read error can't drop a real edit).
        assertTrue(discovery.cheapPrefilter(nonExistent, PreviewIndex.empty()))
      }

      // -----------------------------------------------------------------------
      // scanForFile
      // -----------------------------------------------------------------------
      test("scanForFile happy path returns the two TestPreview methods on the fixture class") {
        // The compiled `.class` lives in this test JVM's classpath; its bytecode `SourceFile`
        // attribute is `TestPreview.kt`. We hand a synthetic absolute path with that basename so
        // the
        // scan's basename-match in collectPreviews trips.
        val syntheticKt = Path.of(System.getProperty("java.io.tmpdir"), "TestPreview.kt")
        val results = discovery.scanForFile(syntheticKt)
        assertNotNull(results)
        val ids = results.map { it.id }.toSet()
        assertTrue(
          ids.any { it.endsWith(".firstPreview_first") },
          "scan should pick up firstPreview; got $ids",
        )
        assertTrue(
          ids.any { it.endsWith(".secondPreview_alpha") },
          "scan should pick up secondPreview; got $ids",
        )
        val first = results.first { it.id.endsWith(".firstPreview_first") }
        assertEquals("ee.schimke.composeai.daemon.fixtures.TestPreviewFixtures", first.className)
        assertEquals("firstPreview", first.methodName)
        assertEquals("first", first.displayName)
      }

      test("scanForFile drops a function that combines @CaptureGutter with @ScrollingPreview") {
        // The authoritative pass (PreviewDiscovery) rejects that combination; the incremental scan
        // must
        // too, or a source edit re-adds the rejected preview to the index (issue #4467 / #4488
        // review).
        val syntheticKt = Path.of(System.getProperty("java.io.tmpdir"), "GutterScrollFixtures.kt")
        // Capture stderr so the rejection diagnostic (which the full pass emits as a warning) can
        // be
        // asserted — the incremental path must name the function it drops, not remove it silently.
        val savedErr = System.err
        val captured = java.io.ByteArrayOutputStream()
        val results =
          try {
            System.setErr(java.io.PrintStream(captured, true, "UTF-8"))
            discovery.scanForFile(syntheticKt)
          } finally {
            System.setErr(savedErr)
          }
        val diagnostics = captured.toString("UTF-8")
        val methods = results.map { it.methodName }.toSet()

        // Both contradictory combinations are dropped — the direct one and the one whose gutter is
        // hoisted onto a multi-preview annotation, which the guard's meta-closure walk has to
        // catch.
        assertFalse(
          "gutteredScrollingPreview" in methods,
          "the direct gutter+scroll combination must be skipped; got $methods",
        )
        assertFalse(
          "hoistedGutterScrollingPreview" in methods,
          "the hoisted gutter+scroll combination must be skipped; got $methods",
        )
        // Either annotation on its own still surfaces.
        assertTrue("gutterOnlyPreview" in methods, "gutter-only must survive; got $methods")
        assertTrue("scrollOnlyPreview" in methods, "scroll-only must survive; got $methods")
        // An all-zero gutter is equivalent to no annotation, so scroll + zero-gutter is NOT the
        // forbidden combination — it must survive, matching the authoritative pass rather than
        // being
        // dropped on the annotation's bare presence.
        assertTrue(
          "zeroGutterScrollingPreview" in methods,
          "zero-gutter + scroll must survive; got $methods",
        )
        // The drop is announced, not silent: the diagnostic names the rejected function(s).
        assertTrue(
          "gutteredScrollingPreview" in diagnostics &&
            "@CaptureGutter cannot be combined with @ScrollingPreview" in diagnostics,
          "rejection must be reported to stderr; got: $diagnostics",
        )
      }

      test("scanForFile returns emptySet when no class on classpath sources to the saved file") {
        val syntheticKt = Path.of(System.getProperty("java.io.tmpdir"), "DefinitelyNotAFixture.kt")
        val results = discovery.scanForFile(syntheticKt)
        assertEquals(emptySet<PreviewInfoDto>(), results)
      }

      test("scanForFile returns emptySet on a synthetic broken classpath without throwing") {
        val brokenDiscovery =
          IncrementalDiscovery(
            classpath = listOf(Path.of("/nonexistent/path-${System.nanoTime()}")),
            knownPreviewAnnotationFqns = setOf(testPreviewFqn),
          )
        val syntheticKt = Path.of(System.getProperty("java.io.tmpdir"), "TestPreview.kt")
        val results = brokenDiscovery.scanForFile(syntheticKt)
        assertEquals(emptySet<PreviewInfoDto>(), results)
      }

      test("scoped scan keeps dependency jars but excludes other class directories") {
        val root = Files.createTempDirectory("incremental-roots")
        try {
          val target = Files.createDirectories(root.resolve("target/com/example"))
          val targetRoot = target.parent.parent
          val other = Files.createDirectories(root.resolve("other/com/example"))
          val otherRoot = other.parent.parent
          val dependencyJar = Files.createFile(root.resolve("annotations.jar"))
          val source = root.resolve("project/src/main/kotlin/com/example/Preview.kt")
          Files.createDirectories(source.parent)

          val scoped =
            IncrementalDiscovery(
              classpath = listOf(targetRoot, otherRoot, dependencyJar),
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
            )

          assertEquals(listOf(targetRoot, dependencyJar), scoped.scanRootsForFile(source))
        } finally {
          root.toFile().deleteRecursively()
        }
      }

      test("scoped scan does not return previews sourced from a dependency jar") {
        // The dependency JARs are retained so annotation metadata resolves, but a JAR class
        // compiled
        // from the same source basename as the edited file must not be reported under that file:
        // two
        // modules both having a `Previews.kt` is ordinary, and emitting the foreign previews
        // pollutes
        // the incremental index after a save (#4499 review).
        val root = Files.createTempDirectory("incremental-dep-jar")
        try {
          val packagePath = "ee/schimke/composeai/daemon/fixtures"
          // The module's own class output: it holds the package directory (so the source →
          // classpath
          // heuristic resolves to it) but none of the fixture classes.
          val targetRoot = root.resolve("target")
          Files.createDirectories(targetRoot.resolve(packagePath))
          // The dependency: the compiled fixture classes, whose bytecode `SourceFile` is
          // `TestPreview.kt` — the same basename as the file being scanned.
          val dependencyJar = jarOfFixtureClasses(root.resolve("dependency.jar"), packagePath)
          val source = root.resolve("project/src/main/kotlin/$packagePath/TestPreview.kt")
          Files.createDirectories(source.parent)

          val scoped =
            IncrementalDiscovery(
              classpath = listOf(targetRoot, dependencyJar),
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
            )

          assertEquals(listOf(targetRoot, dependencyJar), scoped.scanRootsForFile(source))
          assertEquals(emptySet<PreviewInfoDto>(), scoped.scanForFile(source))
        } finally {
          root.toFile().deleteRecursively()
        }
      }

      test("scoped scan resolves dependency jar annotations once and reuses them") {
        // A preview may use a multi-preview annotation that lives in a dependency JAR, here one
        // that
        // also hoists a `@CaptureGutter`. The scoped scan reads only the module's own classes, so
        // the
        // JAR annotations must still resolve, and later saves must not reopen the JARs to do it.
        val root = Files.createTempDirectory("incremental-jar-annotations")
        try {
          val packagePath = "ee/schimke/composeai/daemon/fixtures"
          val targetRoot = root.resolve("target")
          copyFixtureClasses(
            targetRoot.resolve(packagePath),
            packagePath,
            "GutterScrollFixtures.class",
          )
          val dependencyJar =
            jarOfFixtureClasses(
              root.resolve("annotations.jar"),
              packagePath,
              "HoistedGutterTestPreview",
              "TestPreview.class",
            )
          val source = root.resolve("project/src/main/kotlin/$packagePath/GutterScrollFixtures.kt")
          Files.createDirectories(source.parent)
          val scoped =
            IncrementalDiscovery(
              classpath = listOf(targetRoot, dependencyJar),
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
            )

          val first = scoped.scanForFile(source).map { it.id }.toSet()
          val fixture = "ee.schimke.composeai.daemon.fixtures.GutterScrollFixtures"
          assertTrue(
            "$fixture.hoistedGutterOnlyPreview_hoisted" in first,
            "the JAR's multi-preview must expand; got $first",
          )
          assertFalse(
            first.any { it.startsWith("$fixture.hoistedGutterScrollingPreview") },
            "the JAR-hoisted gutter + scroll combination must be skipped; got $first",
          )

          Files.delete(dependencyJar)
          assertEquals(first, scoped.scanForFile(source).map { it.id }.toSet())
        } finally {
          root.toFile().deleteRecursively()
        }
      }

      test(
        "unmapped file does not fall back to scanning dependency jars or return foreign previews",
      ) {
        // Regression for #525: when a library module file is saved, a dependent module's daemon
        // cannot
        // map it to one of its own class dirs (the library is on the classpath as a JAR). Falling
        // back
        // to scanning the whole classpath caused OOMs and injected the library's previews into the
        // dependent module's index.
        val root = Files.createTempDirectory("incremental-no-jar-fallback")
        try {
          val libPackage = "ee/schimke/composeai/daemon/fixtures"
          val appClasses = root.resolve("app-classes")
          Files.createDirectories(appClasses.resolve("com/example/app"))
          val libJar = jarOfFixtureClasses(root.resolve("lib.jar"), libPackage)
          val libSource = root.resolve("lib/src/main/kotlin/$libPackage/TestPreview.kt")
          Files.createDirectories(libSource.parent)

          val scoped =
            IncrementalDiscovery(
              classpath = listOf(appClasses, libJar),
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
            )

          assertEquals(null, scoped.classpathElementForFile(libSource))
          // Fallback must inspect only the module's class directories, never dependency JARs.
          assertEquals(listOf(appClasses), scoped.scanRootsForFile(libSource))
          assertEquals(emptySet<PreviewInfoDto>(), scoped.scanForFile(libSource))

          // A classpath with only JARs (no module class dirs) must also return empty without
          // scanning.
          val jarOnly =
            IncrementalDiscovery(
              classpath = listOf(libJar),
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
            )
          assertEquals(emptyList<Path>(), jarOnly.scanRootsForFile(libSource))
          assertEquals(emptySet<PreviewInfoDto>(), jarOnly.scanForFile(libSource))
        } finally {
          root.toFile().deleteRecursively()
        }
      }

      test("sourceDirs skips files outside the module before reading or scanning") {
        val root = Files.createTempDirectory("incremental-source-dirs")
        try {
          val appSrc = Files.createDirectories(root.resolve("app/src/main/kotlin"))
          val libSrc = Files.createDirectories(root.resolve("lib/src/main/kotlin"))
          val appFile = appSrc.resolve("TestPreview.kt")
          val libFile = libSrc.resolve("TestPreview.kt")
          Files.writeString(appFile, "@TestPreview\nfun AppPreview() {}\n")
          Files.writeString(libFile, "@TestPreview\nfun LibPreview() {}\n")

          val scoped =
            IncrementalDiscovery(
              classpath = testClasspath,
              knownPreviewAnnotationFqns = setOf(testPreviewFqn),
              sourceDirs = listOf(appSrc),
            )
          val index =
            PreviewIndex.fromMap(
              path = null,
              byId =
                mapOf(
                  "AppPreview" to
                    PreviewInfoDto(
                      id = "AppPreview",
                      className = "com.example.TestPreviewKt",
                      methodName = "AppPreview",
                      sourceFile = "src/main/kotlin/TestPreview.kt",
                    ),
                ),
            )

          assertFalse(scoped.ownsSourceFile(libFile))
          assertFalse(scoped.cheapPrefilter(libFile, index))
          assertEquals(emptyList<Path>(), scoped.scanRootsForFile(libFile))
          assertEquals(emptySet<PreviewInfoDto>(), scoped.scanForFile(libFile))

          assertTrue(scoped.ownsSourceFile(appFile))
          assertTrue(scoped.cheapPrefilter(appFile, PreviewIndex.empty()))
          assertTrue(scoped.scanForFile(appFile).isNotEmpty())
        } finally {
          root.toFile().deleteRecursively()
        }
      }
    }
}

private val testPreviewFqn = "ee.schimke.composeai.daemon.fixtures.TestPreview"
