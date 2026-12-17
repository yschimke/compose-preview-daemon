@file:Suppress("RestrictedApiAndroidX")

package ee.schimke.composeai.daemon.remotecompose.androidx.capture

import android.content.Context
import androidx.compose.remote.creation.compose.capture.RemoteCreationDisplayInfo
import androidx.compose.remote.creation.compose.capture.RemoteDensity
import androidx.compose.remote.creation.compose.capture.captureSingleRemoteDocument
import androidx.compose.remote.creation.compose.capture.toRemoteProfile
import androidx.compose.remote.creation.compose.layout.RemoteComposable
import androidx.compose.remote.creation.compose.layout.RemoteLayoutDirection
import androidx.compose.remote.creation.profile.Profile
import androidx.compose.runtime.Composable
import ee.schimke.composeai.daemon.RemoteCaptureDensity
import ee.schimke.composeai.daemon.remotecompose.RemoteComposeLinkageException
import ee.schimke.composeai.data.remotecompose.RemoteComposeLinkage
import ee.schimke.composeai.data.remotecompose.RemoteComposeLinkageReport

/**
 * The connector's one call into `remote-creation-compose`'s capture: [content] recorded as a Remote
 * Compose document. Kept in its own package for the same reason each player backend is —
 * [AndroidxRemoteCapture.requireLinked] checks this package's bytecode against the consumer's
 * creation library before the first capture, so a moved API is refused by name rather than failing
 * as a `NoSuchMethodError` inside the composition.
 *
 * [fontScale] is load-bearing: `RemoteCreationDisplayInfo`'s own `fontScale` defaults to `1f`, not
 * to the host's, so omitting it bakes `fontScale = 1` whatever the render spec asked for.
 */
internal suspend fun captureAndroidxRemoteDocument(
  context: Context,
  widthPixels: Int,
  heightPixels: Int,
  densityDpi: Int,
  fontScale: Float,
  captureDensity: RemoteCaptureDensity,
  profile: Profile,
  content: @Composable @RemoteComposable () -> Unit,
): ByteArray {
  // Capture in `Legacy` density behavior — the library's own default, and the only value that
  // describes what `remote-creation-compose` actually writes. It is reached by leaving
  // `densityBehavior` defaulted (see [remoteCreationDisplayInfo]) rather than by naming it, because
  // alpha25 turned `RemoteDensityBehavior` into a value class and so changed the factory's JVM
  // signature under every caller.
  //
  // `RemoteDensityBehavior.Legacy` is what both `RemoteCreationDisplayInfo` overloads default to,
  // and what `CoreDocument.DEFAULT_DENSITY_BEHAVIOR` is. Its kdoc — "Values are interpreted as
  // pixels" — accurately describes the document the creation library produces. Passing it is
  // therefore not a workaround; it undoes an override that asserted something untrue about our own
  // capture.
  //
  // The header is a single global flag, but the document it describes is MIXED, and the creation
  // library's choice does not follow the flag — a document captured under `Dp` and one captured
  // under `Pixels` are byte-identical. What it writes is fixed:
  //
  //   padding / spacedBy gaps / border width / clip radii   PIXELS (`RemoteDp.toPx()` at capture)
  //   heightIn / widthIn                                    DP     (relies on core to scale)
  //   height / width                                        EXACT_DP, self-describing
  //
  // And remote-core applies a DIFFERENT density predicate per op:
  //
  //   PaddingModifierOperation          updateVariables  scales when behavior == DP
  //   RoundedClipRectModifierOperation  paint            scales when behavior == DP
  //   DimensionInModifierOperation      updateVariables  scales when behavior != PIXELS
  //   DimensionModifierOperation        —                never; branches on EXACT / EXACT_DP
  //
  // So no non-default flag is right for every op, and `Legacy` is right for all of them *as the
  // library writes them*: padding and clip radii are left alone (already px) and `heightIn` is
  // scaled (it is dp). `Dp` — what this used to declare — asserts that padding is dp, so core
  // multiplied already-scaled pixels a second time. That is one bug, and it surfaced three times:
  // the outlined card's border (wear-m3-catalog#89), the compact button's height (#90), and
  // `RemoteButtonGroup`'s 4dp gap rendering at 8dp.
  //
  // What this costs: `Legacy` is safe and correct today, but it is the legacy track, and its own
  // kdoc concedes that "historically some layout properties might have behaved differently" — the
  // `!= PIXELS` predicate above is one of those. The forward-looking value is `Dp`, and it stays
  // unusable until the creation library honours it. Tracked in #4735.
  //
  // The comment this replaces rejected `Legacy` because "Material3 button/card fills and the
  // circular-progress indicator come out ~1/density too small". That description was wrong —
  // measured across the 57-sticker `remote-catalog` sheet, `Legacy` renders 56 byte-identical to
  // `Dp` and fixes the 57th. The symptom behind it was a player-side bug, not a serialisation one.
  //
  // `DOC_DENSITY_AT_GENERATION` is still stamped below: the alpha writer records DOC_WIDTH/HEIGHT
  // in px and the behavior but not the density value, and the player needs it to resolve the
  // dp-typed dimensions.
  //
  // None of the above changes under `RemoteCaptureDensity.HOST`. That setting picks what the
  // conversions are written *as* — a constant, or an expression over `FLOAT_DENSITY` — while
  // `densityBehavior` declares how the player should *interpret* what it finds. A `RemoteDp.toPx()`
  // that used to emit the number 24 emits an expression evaluating to 24 at the capture density;
  // it is still the pixel-typed payload `Legacy` describes, so the per-op predicates above still
  // land the same way. What does change is that the value is no longer knowable without running
  // the graph — see `RemoteDensitySelection` for who that matters to.
  val displayInfo = remoteCreationDisplayInfo(widthPixels, heightPixels, densityDpi, fontScale)
  // Which `RemoteDensity` the capture converts dp and sp through, and therefore whether
  // the document that comes out can answer a `?fontScale=` request at all.
  //
  //   FIXED  `from(displayInfo)` folds `density` and `fontScale` into literal
  //          `RemoteFloat` constants. Nothing downstream can move them.
  //   HOST   `RemoteDensity.Host` binds density to `RemoteContext.FLOAT_DENSITY` and font
  //          scale to `Rc.System.FONT_SIZE / 14 / density`; both resolve at paint time
  //          from the variables every player already writes.
  //
  // The property is Kotlin-cased `Host`, not `HOST` — it is a companion `val` on
  // `RemoteDensity`, not an enum constant, and the capital is the whole name.
  //
  // `RemoteDensitySelection` explains why this is a per-build setting defaulting to
  // FIXED rather than a straight fix: HOST also defers *density*, so it changes what a
  // captured `.rc` means about geometry, not only about text.
  val remoteDensity =
    when (captureDensity) {
      RemoteCaptureDensity.HOST -> RemoteDensity.Host
      RemoteCaptureDensity.FIXED -> remoteDensityFrom(displayInfo)
    }
  return captureSingleRemoteDocument(
      context,
      displayInfo,
      remoteDensity,
      RemoteLayoutDirection.Ltr,
      profile = profile.toRemoteProfile(),
      content = content,
    )
    .bytes
}

/**
 * `RemoteDensity.from(displayInfo)`, whichever way the consumer's `remote-creation-compose`
 * declares it: a member of `RemoteDensity.Companion`, or (newer lines) a top-level extension on it
 * compiled into a file class — `RemoteDensityKt` through alpha23, `RemoteCreationDisplayInfoKt` on
 * androidx-main (alpha24), where `RemoteDensity` itself moved to `remote-creation-expression` and
 * the extension stayed behind (as `internal`, which leaves its JVM name and signature unchanged). A
 * direct call binds to one of these at compile time, so on another line
 * [AndroidxRemoteCapture.requireLinked] refused every capture by name and, past it, the call was a
 * `NoSuchMethodError` (compose-preview-daemon#341). Resolved reflectively instead, which also
 * leaves no constant-pool reference to any form for the linkage check to trip on.
 */
internal fun remoteDensityFrom(displayInfo: RemoteCreationDisplayInfo): RemoteDensity {
  val companion: Any = RemoteDensity.Companion
  val displayInfoType = RemoteCreationDisplayInfo::class.java
  val member =
    try {
      companion.javaClass.getMethod("from", displayInfoType)
    } catch (_: NoSuchMethodException) {
      null
    }
  if (member != null) return member.invoke(companion, displayInfo) as RemoteDensity
  val loader = RemoteDensity::class.java.classLoader
  val extension =
    REMOTE_DENSITY_FILE_CLASSES.firstNotNullOfOrNull { fileClass ->
      try {
        Class.forName(fileClass, false, loader)
          .getMethod("from", companion.javaClass, displayInfoType)
      } catch (_: ClassNotFoundException) {
        null
      } catch (_: NoSuchMethodException) {
        null
      }
    }
      ?: throw NoSuchMethodException(
        "RemoteDensity.Companion.from(RemoteCreationDisplayInfo) is neither a member nor in " +
          REMOTE_DENSITY_FILE_CLASSES.joinToString(" or "),
      )
  return extension.invoke(null, companion, displayInfo) as RemoteDensity
}

/**
 * The file classes `remote-creation-compose` has compiled `RemoteDensity.Companion.from` into,
 * oldest line first: `RemoteDensityKt` (through alpha23), `RemoteCreationDisplayInfoKt`
 * (androidx-main, alpha24).
 */
private val REMOTE_DENSITY_FILE_CLASSES: List<String> =
  listOf(
    "androidx.compose.remote.creation.compose.capture.RemoteDensityKt",
    "androidx.compose.remote.creation.compose.capture.RemoteCreationDisplayInfoKt",
  )

/**
 * `RemoteCreationDisplayInfo(width, height, densityDpi, fontScale)` with `isInspectionMode` and
 * `densityBehavior` left at their defaults (`false`, `RemoteDensityBehavior.Legacy`), whichever way
 * the consumer's `remote-creation-compose` compiles the factory. Through alpha24
 * `RemoteDensityBehavior` is a class and the factory is `RemoteCreationDisplayInfo(IIIFZ
 * RemoteDensityBehavior)`; from alpha25 it is a value class, so the parameter is an `int` and the
 * factory is name-mangled (`RemoteCreationDisplayInfo-0WTOtow`). A direct call binds one of the two
 * at compile time and fails [AndroidxRemoteCapture.requireLinked] on the other line, which is how a
 * connector built against alpha24 refused every capture under alpha25. Resolved reflectively
 * instead, as [remoteDensityFrom] is: the synthetic `$default` form takes the same leading `(int,
 * int, int, float, boolean)` on both lines, and setting both default-mask bits means the value
 * passed for `densityBehavior` is never read.
 */
internal fun remoteCreationDisplayInfo(
  widthPixels: Int,
  heightPixels: Int,
  densityDpi: Int,
  fontScale: Float,
): RemoteCreationDisplayInfo {
  val factory =
    Class.forName(
        DISPLAY_INFO_FILE_CLASS,
        false,
        RemoteCreationDisplayInfo::class.java.classLoader,
      )
      .methods
      .firstOrNull { it.isDisplayInfoDefaultFactory() }
      ?: throw NoSuchMethodException(
        "$DISPLAY_INFO_FILE_CLASS has no RemoteCreationDisplayInfo(int, int, int, float, boolean, " +
          "densityBehavior) default factory",
      )
  val densityBehaviorType = factory.parameterTypes[DENSITY_BEHAVIOR_INDEX]
  val unusedDensityBehavior: Any? =
    if (densityBehaviorType == Int::class.javaPrimitiveType) 0 else null
  return factory.invoke(
    null,
    widthPixels,
    heightPixels,
    densityDpi,
    fontScale,
    false,
    unusedDensityBehavior,
    DEFAULTED_MASK,
    null,
  ) as RemoteCreationDisplayInfo
}

private fun java.lang.reflect.Method.isDisplayInfoDefaultFactory(): Boolean {
  if (!java.lang.reflect.Modifier.isStatic(modifiers)) return false
  if (
    name != "RemoteCreationDisplayInfo\$default" &&
      !(name.startsWith("RemoteCreationDisplayInfo-") && name.endsWith("\$default"))
  ) {
    return false
  }
  if (returnType != RemoteCreationDisplayInfo::class.java) return false
  val types = parameterTypes
  return types.size == 8 &&
    types[0] == Int::class.javaPrimitiveType &&
    types[1] == Int::class.javaPrimitiveType &&
    types[2] == Int::class.javaPrimitiveType &&
    types[3] == Float::class.javaPrimitiveType &&
    types[4] == Boolean::class.javaPrimitiveType &&
    types[6] == Int::class.javaPrimitiveType
}

/**
 * The file class both lines compile the top-level `RemoteCreationDisplayInfo(...)` factory into.
 */
private const val DISPLAY_INFO_FILE_CLASS =
  "androidx.compose.remote.creation.compose.capture.RemoteCreationDisplayInfoKt"

/** `densityBehavior`'s position in the factory's parameter list. */
private const val DENSITY_BEHAVIOR_INDEX = 5

/** Default-mask bits for parameters 4 (`isInspectionMode`) and 5 (`densityBehavior`). */
private const val DEFAULTED_MASK = (1 shl 4) or (1 shl DENSITY_BEHAVIOR_INDEX)

/** The linkage of [captureAndroidxRemoteDocument] against the consumer's creation library. */
internal object AndroidxRemoteCapture {
  val linkage: RemoteComposeLinkageReport by lazy {
    RemoteComposeLinkage.check(
      AndroidxRemoteCapture::class.java,
      listOf("ee.schimke.composeai.daemon.remotecompose.androidx.capture"),
    )
  }

  /** Throws [RemoteComposeLinkageException] when the capture cannot run on this classpath. */
  fun requireLinked() {
    if (!linkage.isLinked) throw RemoteComposeLinkageException("Remote Compose capture", linkage)
  }
}
