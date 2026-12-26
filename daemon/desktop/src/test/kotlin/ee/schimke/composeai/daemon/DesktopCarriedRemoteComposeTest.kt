package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.InteractiveInputKind
import ee.schimke.composeai.daemon.protocol.InteractiveInputParams
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import ee.schimke.composeai.daemon.protocol.RecordingScriptEvent
import ee.schimke.composeai.daemon.protocol.RemoteComposeChange
import ee.schimke.composeai.daemon.protocol.RemoteComposeOverride
import ee.schimke.composeai.daemon.protocol.RemoteComposePlayerKind
import ee.schimke.composeai.daemon.protocol.RemoteNamedValue
import ee.schimke.composeai.daemon.protocol.UiMode
import java.awt.image.BufferedImage
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A Remote Compose document carried on `overrides.remoteCompose.documentBase64`, played on the
 * **desktop** daemon by the real CMP player (`cmp-jvm`, rc-players' `rc-player-compose`) — on the
 * one-shot render, a held interactive (`stream/start`) session and a recording.
 *
 * Runs only in `:daemon:desktop:carriedRemoteComposeTest`, whose classpath has the player (and the
 * Compose Multiplatform line it needs); the default `test` task covers the player-absent half in
 * [DesktopCarriedRemoteComposeAbsentTest].
 *
 * The document is the remote-m3 catalog's `Stepper` (`stepper__ideal__default__compact`, from
 * rc-players' own jvmTest fixtures): a level rail between an increase and a decrease button, its
 * value a mutable remote float each button changes. A tap that reaches the player moves the rail,
 * and the move has to outlive the document's per-frame re-declaration of the value.
 */
val DesktopCarriedRemoteComposeTest by testSuite {
  testFixture {
    object {
        val tempFolder: File = createTempDirectory().toFile()

        lateinit var host: DesktopHost

        fun startHost() {
          System.setProperty(
            DesktopHost.RECORDINGS_DIR_PROP,
            tempFolder.resolve("recordings").apply { mkdirs() }.absolutePath,
          )
          host =
            DesktopHost(
              engine = RenderEngine(outputDir = tempFolder.resolve("renders").apply { mkdirs() }),
              previewSpecResolver = { previewId ->
                if (previewId == CATALOG_PREVIEW_ID) {
                  RenderSpec(
                    className = "ee.schimke.composeai.daemon.RedFixturePreviewsKt",
                    functionName = "RedSquare",
                    widthPx = SIZE_PX,
                    heightPx = SIZE_PX,
                    density = 1.0f,
                    outputBaseName = "carried-catalog",
                  )
                } else null
              },
            )
          host.start()
        }

        fun stopHost() {
          host.shutdown()
          System.clearProperty(DesktopHost.RECORDINGS_DIR_PROP)
        }

        fun oneShot(previewId: String, overrides: PreviewOverrides): BufferedImage {
          val result =
            host.submit(
              RenderRequest.Render(
                target = RenderTarget.Preview(previewId = previewId, overrides = overrides),
              ),
              timeoutMs = 60_000,
            )
          return decode(
            File(checkNotNull(result.artifact.pathOrNull()) { "no PNG for $previewId" }),
          )
        }
      }
      .apply { startHost() }
  }
    .closeWith {
      stopHost()
      tempFolder.deleteRecursively()
    }
    .asContextForEach {
      test("advertises the carried document lanes when the player is present") {
        assertTrue(CarriedRemoteCompose.isAvailable())
        assertTrue("remoteCompose" in host.supportedOverrides)
        assertTrue(CarriedRemoteCompose.LIVE_CAPABILITY in host.supportedOverrides)
      }

      test("one shot render plays the carried document for an unknown id") {
        val image = oneShot("com.example.NotInTheManifestKt.Nothing", carried())
        assertEquals(SIZE_PX, image.width, "framed by the override width")
        assertEquals(SIZE_PX, image.height, "framed by the override height")
        assertDrawn("the carried document is drawn", image)
        // The same bytes on the same frame are the same pixels: the document's clock is frame time,
        // not the host's wall clock, so a one-shot render is deterministic.
        assertSamePixels(
          "a one-shot carried render is deterministic",
          image,
          oneShot("com.example.NotInTheManifestKt.Nothing", carried()),
        )
      }

      test("ui mode reaches the players theme") {
        // The player resolves its default `RcPlayerTheme.System` through `isSystemInDarkTheme()`,
        // which
        // on desktop reads the `LocalSystemTheme` the engine sets from `uiMode`; the stepper's
        // colours
        // come from the document's light / dark theme sections.
        val light = oneShot("com.example.Themed", carried().copy(uiMode = UiMode.LIGHT))
        val dark = oneShot("com.example.Themed", carried().copy(uiMode = UiMode.DARK))
        assertDrawn("dark", dark)
        assertDiffers("uiMode changes the carried document's theme", light, dark)
      }

      test("a borrowed catalog preview plays the carried document not itself") {
        // Control first: the id alone draws the red fixture, so the assertion below is not a render
        // that would have been non-red regardless.
        val control = oneShot(CATALOG_PREVIEW_ID, PreviewOverrides(widthPx = SIZE_PX))
        assertTrue(redShare(control) >= 0.95, "the catalog preview draws itself")
        val carried = oneShot(CATALOG_PREVIEW_ID, carried())
        assertTrue(
          redShare(carried) < 0.05,
          "the carried document replaces the catalog preview (red share ${redShare(carried)})",
        )
        assertDrawn("the carried document is drawn", carried)
      }

      test("held session plays the carried document and takes a tap") {
        val session =
          host.acquireInteractiveSession(
            previewId = "com.example.NotInTheManifestKt.Live",
            classLoader = LOADER,
            overrides = carried(),
          )
        try {
          val atRest = frame(session)
          assertEquals(SIZE_PX, atRest.width)
          assertDrawn("the held session draws the carried document", atRest)
          session.dispatch(
            InteractiveInputParams(
              frameStreamId = "irrelevant-on-host-side",
              kind = InteractiveInputKind.CLICK,
              pixelX = SIZE_PX / 2,
              // The increase button, where rc-players' own stepper click test presses it.
              pixelY = (SIZE_PX * 0.12f).toInt(),
            ),
          )
          // Let the press settle and the value animate before comparing.
          Thread.sleep(400)
          val tapped = frame(session)
          assertDiffers("a tap reaches the carried document", atRest, tapped)
          Thread.sleep(400)
          assertDiffers("the tapped value survives later frames", atRest, frame(session))
        } finally {
          session.close()
        }
      }

      test("recording plays the carried document") {
        val recording =
          host.acquireRecordingSession(
            previewId = "com.example.NotInTheManifestKt.Recorded",
            recordingId = "carried-recording",
            classLoader = LOADER,
            fps = 10,
            scale = 1.0f,
            overrides = carried(),
          )
        try {
          recording.postScript(
            listOf(
              RecordingScriptEvent(
                tMs = 100L,
                kind = "input.click",
                pixelX = SIZE_PX / 2,
                pixelY = (SIZE_PX * 0.12f).toInt(),
              ),
              RecordingScriptEvent(tMs = 900L, kind = "recording.probe"),
            ),
          )
          val result = recording.stop()
          assertEquals(SIZE_PX, result.frameWidthPx)
          assertEquals(SIZE_PX, result.frameHeightPx)
          val first = decode(File(result.framesDir, "frame-00000.png"))
          val last = decode(File(result.framesDir, "frame-%05d.png".format(result.frameCount - 1)))
          assertDrawn("a recording plays the carried document", first)
          assertDiffers("the scripted tap reaches the recorded document", first, last)
        } finally {
          recording.close()
        }
      }

      test("refuses what it cannot draw and keeps rendering") {
        val viewPlayer = carried { it.playerId = "androidx-view" }
        expectRefusal<IllegalArgumentException>("an AndroidX player id") {
          oneShot("com.example.Unknown", viewPlayer)
        }
        expectRefusal<IllegalArgumentException>("the AndroidX player enum") {
          oneShot("com.example.Unknown", carried { it.player = RemoteComposePlayerKind.VIEW })
        }
        expectRefusal<IllegalArgumentException>("bytes that are not base64") {
          oneShot("com.example.Unknown", carried { it.documentBase64 = "not base64 !!" })
        }
        expectRefusal<IllegalArgumentException>("a held session for a player it does not have") {
          host
            .acquireInteractiveSession("com.example.Unknown", LOADER, overrides = viewPlayer)
            .close()
        }
        // Both spellings of the one player it has are accepted.
        assertDrawn(
          "rcplayer-jvm",
          oneShot("com.example.Unknown", carried { it.playerId = "rcplayer-jvm" }),
        )
        // And nothing above wedged the host or a later plain render.
        assertTrue(
          redShare(oneShot(CATALOG_PREVIEW_ID, PreviewOverrides(widthPx = SIZE_PX))) >= 0.95,
        )
      }

      test("dwf preview manifest session honours clock and live named value overrides") {
        val manifestDir = tempFolder.resolve("dwf-manifest").apply { mkdirs() }
        manifestDir
          .resolve("dwf-renders/dwf__sample.rc")
          .apply { parentFile.mkdirs() }
          .writeBytes(DWF_SAMPLE)
        val manifestFile = manifestDir.resolve("previews.json")
        manifestFile.writeText(
          """
          {
            "previews": [
              {
                "id": "dwf__sample",
                "functionName": "sample_dwf_watchface",
                "className": "",
                "params": {
                  "device": "id:wearos_large_round",
                  "widthDp": 450,
                  "heightDp": 450,
                  "density": 1.0,
                  "showBackground": false,
                  "dwfAssetPath": "raw/sample_dwf_watchface.xml"
                },
                "captures": [
                  { "renderOutput": "dwf-renders/dwf__sample.png" }
                ]
              }
            ]
          }
          """
            .trimIndent(),
        )

        val router =
          PreviewManifestRouter(
            PreviewManifestRouter.loadManifest(manifestFile),
            engine =
              RenderEngine(outputDir = tempFolder.resolve("dwf-renders-out").apply { mkdirs() }),
            manifestDir = manifestDir,
          )
        router.start()
        try {
          val defaultClock =
            decode(
              File(
                router
                  .submit(RenderRequest.Render(target = RenderTarget.Preview("dwf__sample")))
                  .artifact
                  .pathOrNull()!!,
              ),
            )
          assertEquals(450, defaultClock.width)
          assertDrawn("DWF one-shot renders at default 10:10:30 UTC", defaultClock)

          // 2026-11-18T03:45:00Z moves the watch hands and digital readout.
          val shiftedClock =
            decode(
              File(
                router
                  .submit(
                    RenderRequest.Render(
                      target =
                        RenderTarget.Preview(
                          previewId = "dwf__sample",
                          overrides = PreviewOverrides(clockEpochMillis = 1_763_437_500_000L),
                        ),
                    ),
                  )
                  .artifact
                  .pathOrNull()!!,
              ),
            )
          assertDrawn("DWF one-shot renders at overridden clock", shiftedClock)
          assertDiffers("clockEpochMillis moves the DWF watch face", defaultClock, shiftedClock)

          // Complication / ambient namedValues merge over the seeded DWF .rc document without
          // dropping
          // documentBase64 or playerId.
          val ambientOneShot =
            decode(
              File(
                router
                  .submit(
                    RenderRequest.Render(
                      target =
                        RenderTarget.Preview(
                          previewId = "dwf__sample",
                          overrides =
                            PreviewOverrides(
                              remoteCompose =
                                RemoteComposeOverride.Builder()
                                  .also {
                                    it.namedValues =
                                      mapOf("dwf.is_ambient" to RemoteNamedValue.BooleanValue(true))
                                  }
                                  .build(),
                            ),
                        ),
                    ),
                  )
                  .artifact
                  .pathOrNull()!!,
              ),
            )
          assertDrawn("DWF one-shot renders in ambient namedValue mode", ambientOneShot)
          assertDiffers("dwf.is_ambient changes the DWF watch face", defaultClock, ambientOneShot)

          val session =
            router.acquireInteractiveSession(previewId = "dwf__sample", classLoader = LOADER)
          try {
            val heldInitial = frame(session)
            assertDrawn("held DWF session renders without a preview class", heldInitial)
            assertTrue(
              session.dispatchRemoteComposeChange(
                RemoteComposeChange.NamedValue(
                  "dwf.is_ambient",
                  RemoteNamedValue.BooleanValue(true),
                ),
              ),
              "DesktopInteractiveSession accepts live namedValue updates for carried DWF scenes",
            )
            val heldAmbient = frame(session)
            assertDiffers(
              "live dispatchRemoteComposeChange updates the held DWF watch face",
              heldInitial,
              heldAmbient,
            )
          } finally {
            session.close()
          }
        } finally {
          router.shutdown()
        }
      }
    }
}

private const val CATALOG_PREVIEW_ID: String =
  "ee.schimke.composeai.daemon.RedFixturePreviewsKt.Red"

private const val SIZE_PX: Int = 400

private val LOADER: ClassLoader by lazy {
  object {}.javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
}

private val STEPPER: ByteArray by lazy {
  checkNotNull(
      DesktopCarriedRemoteComposeTest::class
        .java
        .getResourceAsStream("/rc-fixtures/Stepper-ideal-default-compact.rc"),
    ) {
      "missing Stepper fixture"
    }
    .use { it.readBytes() }
}

private val DWF_SAMPLE: ByteArray by lazy {
  checkNotNull(
      DesktopCarriedRemoteComposeTest::class
        .java
        .getResourceAsStream("/rc-fixtures/dwf-sample-watchface.rc"),
    ) {
      "missing DWF sample fixture"
    }
    .use { it.readBytes() }
}

private fun decode(file: File): BufferedImage =
  ImageIO.read(file) ?: error("could not decode $file")

/** Share of pixels within 8 per channel of `RedSquare`'s fill. */
private fun redShare(img: BufferedImage): Double {
  var hits = 0
  for (y in 0 until img.height) for (x in 0 until img.width) {
    val p = img.getRGB(x, y)
    if (
      abs(((p shr 16) and 0xFF) - 0xEF) <= 8 &&
        abs(((p shr 8) and 0xFF) - 0x53) <= 8 &&
        abs((p and 0xFF) - 0x50) <= 8
    ) {
      hits++
    }
  }
  return hits.toDouble() / (img.width * img.height)
}

/** At least 2% of the frame differs from its top-left (background) pixel. */
private fun assertDrawn(message: String, img: BufferedImage) {
  val background = img.getRGB(0, 0)
  var ink = 0
  for (y in 0 until img.height) for (x in 0 until img.width) {
    if (img.getRGB(x, y) != background) ink++
  }
  val pct = ink.toDouble() / (img.width * img.height)
  assertTrue(pct >= 0.02, "$message: only ${"%.2f".format(pct * 100)}% of the frame is ink")
}

private fun changedShare(a: BufferedImage, b: BufferedImage): Double {
  assertTrue(a.width == b.width && a.height == b.height, "frames differ in size")
  var changed = 0
  for (y in 0 until a.height) for (x in 0 until a.width) {
    if (a.getRGB(x, y) != b.getRGB(x, y)) changed++
  }
  return changed.toDouble() / (a.width * a.height)
}

/** At least 0.2% of the pixels differ between [a] and [b]. */
private fun assertDiffers(message: String, a: BufferedImage, b: BufferedImage) {
  val pct = changedShare(a, b)
  assertTrue(pct >= 0.002, "$message: only ${"%.3f".format(pct * 100)}% of pixels changed")
}

private fun assertSamePixels(message: String, a: BufferedImage, b: BufferedImage) {
  assertEquals(0.0, changedShare(a, b), 0.0, message)
}

private fun frame(session: InteractiveSession): BufferedImage =
  decode(File(session.render(requestId = RenderHost.nextRequestId()).artifact.pathOrNull()!!))

private fun carried(configure: (RemoteComposeOverride.Builder) -> Unit = {}): PreviewOverrides =
  PreviewOverrides(
    widthPx = SIZE_PX,
    heightPx = SIZE_PX,
    density = 1.0f,
    remoteCompose =
      RemoteComposeOverride.Builder()
        .also {
          it.documentBase64 = Base64.getEncoder().encodeToString(STEPPER)
          configure(it)
        }
        .build(),
  )

private inline fun <reified T : Throwable> expectRefusal(what: String, block: () -> Unit) {
  try {
    block()
    fail("$what must be refused")
  } catch (t: Throwable) {
    val cause = generateSequence(t) { it.cause }.firstOrNull { it is T }
    assertTrue(cause != null, "$what: expected ${T::class.simpleName}, got $t")
  }
}
