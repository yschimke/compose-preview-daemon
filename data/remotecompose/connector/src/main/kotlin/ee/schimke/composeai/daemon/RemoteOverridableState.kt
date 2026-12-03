@file:Suppress("RestrictedApiAndroidX")

package ee.schimke.composeai.daemon

import androidx.compose.remote.creation.compose.state.RemoteColor
import androidx.compose.remote.creation.compose.state.RemoteDp
import androidx.compose.remote.creation.compose.state.RemoteFloat
import androidx.compose.remote.creation.compose.state.RemoteString
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import ee.schimke.composeai.daemon.protocol.RemoteNamedValue
import ee.schimke.composeai.data.remotecompose.RemoteComposeKnobDeclaration

/**
 * Declaring drop-in replacements for the upstream `rememberNamedRemote*` family: they behave
 * exactly like the alpha `androidx.compose.remote.creation.compose.state.rememberNamedRemote*`
 * (bind a `USER:`-domain named value, seedable via `renderNow.overrides.remoteCompose` / the serve
 * `rc.<name>=` param), and additionally **record the binding as an editable knob declaration** so a
 * consumer can present a control for it.
 *
 * **Why a declaring wrapper rather than auto-enumeration.** The named value a
 * `rememberNamedRemote*` call binds is resolved into the captured `RemoteDocument` (its top-level
 * ops are just a header + the root layout — the value is baked into the tree, not exposed as an
 * enumerable named-variable op), and the runtime table that *would* list it
 * (`RemoteComposePlayer.getNamedStrings()` etc.) only populates when the player view actually
 * paints — which the Robolectric bundle-render path doesn't do. So the author naming the binding
 * here is the only point that reliably knows the `(name, kind, default)` triple; this is the
 * bootstrap that tells the panel which names exist before it can seed any of them.
 *
 * The declaration is recorded from a `SideEffect` (not during composition) so it lands after
 * `RemoteComposeOverrideExtension`'s render-start `clearDeclarations`, mirroring the plain-Compose
 * `previewOverride*` discipline. Outside a daemon/render the record is a harmless no-op write to
 * the process-static controller.
 *
 * **Why not the upstream `rememberNamedRemote*`.** This published connector is linked once and then
 * run against whichever Remote Compose line the consumer brings, so it binds only to members that
 * have the same JVM signature on every line it supports. The `rememberNamedRemote*` composables do
 * not: androidx-main (alpha24) moved them from `RemoteFloatKt` / `RemoteStringKt` /
 * `RemoteDpComposeKt` into `RemoteStateComposables.kt` (class `RemoteStateKt`) and made the float
 * and dp defaults values instead of lambdas, so a connector compiled against alpha23 threw
 * `NoSuchMethodError` from every knob on the newer line. The `RemoteX.createNamedRemoteX(name,
 * primitive, domain)` companion factories they wrap keep their name and leading parameters on every
 * line (on alpha24 in the new `remote-creation-expression` artifact, same package); only the
 * domain's type moved, `RemoteState.Domain` to `RemoteValue.Domain` in alpha25, so [NamedFactory]
 * resolves each one by name. Each wrapper remembers one, keyed on `name` (the domain is always
 * `User`). The document they write is the one the upstream composable writes for a constant
 * default.
 */
@Composable
fun rememberOverridableRemoteString(name: String, default: String): RemoteString {
  SideEffect {
    RemoteComposeController.recordDeclaration(
      RemoteComposeKnobDeclaration(name, RemoteNamedValue.StringValue(default)),
    )
  }
  return remember(name) { createNamedUser(NAMED_STRING, name, default) }
}

/** [rememberOverridableRemoteString] for a color knob; the default is recorded as `#AARRGGBB`. */
@Composable
fun rememberOverridableRemoteColor(name: String, default: Color): RemoteColor {
  SideEffect {
    RemoteComposeController.recordDeclaration(
      RemoteComposeKnobDeclaration(name, RemoteNamedValue.ColorValue(default.toArgbHex())),
    )
  }
  val argb = default.toArgb()
  return remember(name) { createNamedUser(NAMED_COLOR, name, argb) }
}

/**
 * [rememberOverridableRemoteString] for a **float** knob (e.g. a 0..1 progress value). The viewer
 * renders a number field; a seed arrives as `rc.<name>=float:<value>`.
 */
@Composable
fun rememberOverridableRemoteFloat(name: String, default: Float): RemoteFloat {
  SideEffect {
    RemoteComposeController.recordDeclaration(
      RemoteComposeKnobDeclaration(name, RemoteNamedValue.FloatValue(default)),
    )
  }
  return remember(name) { createNamedUser(NAMED_FLOAT, name, default) }
}

/**
 * [rememberOverridableRemoteString] for a **dp** knob (a density-independent measurement, e.g. an
 * icon size). Recorded as its raw dp value; a seed arrives as `rc.<name>=dp:<value>`.
 */
@Composable
fun rememberOverridableRemoteDp(name: String, default: Dp): RemoteDp {
  SideEffect {
    RemoteComposeController.recordDeclaration(
      RemoteComposeKnobDeclaration(name, RemoteNamedValue.DpValue(default.value)),
    )
  }
  return remember(name) { createNamedUser(NAMED_DP, name, default.value) }
}

/**
 * One `RemoteX.createNamedRemoteX(name, primitive, domain)` companion factory, bound in the `User`
 * domain — the one `rememberNamedRemote*` defaults to and the `USER:` prefix
 * `renderNow.overrides.remoteCompose` seeds.
 *
 * Resolved by name because the domain's type is not the same on every line this connector runs
 * against: `RemoteState.Domain` through the androidx.dev snapshots of mid-November 2026, and
 * `RemoteValue.Domain` from alpha25. The factory's own name, receiver and leading `(String,
 * primitive)` are unchanged, so the third parameter's declared type says which `Domain` the
 * consumer's line has, and its `User` object is read from there. A direct call binds one domain
 * class and throws `NoClassDefFoundError` from every knob on the other line — which is what 3.30.2
 * did on the snapshot lane.
 */
private class NamedFactory<T>(
  private val owner: Class<T>,
  private val factory: String,
  private val primitive: Class<*>,
) {
  private val resolved: Pair<java.lang.reflect.Method, Any> by lazy {
    val companion = owner.getField("Companion").get(null)
    val method =
      companion.javaClass.methods.firstOrNull { m ->
        m.name == factory &&
          m.parameterTypes.size == 3 &&
          m.parameterTypes[0] == String::class.java &&
          m.parameterTypes[1] == primitive &&
          m.parameterTypes[2].name.endsWith("\$Domain")
      }
        ?: throw NoSuchMethodException(
          "${owner.name}.Companion.$factory(String, ${primitive.name}, Domain)",
        )
    method to companion
  }

  private val user: Any by lazy {
    val domainType = resolved.first.parameterTypes[2]
    Class.forName("${domainType.name}\$User", true, domainType.classLoader)
      .getField("INSTANCE")
      .get(null)
  }

  fun create(name: String, value: Any): T {
    val (method, companion) = resolved
    return owner.cast(method.invoke(companion, name, value, user))
  }
}

private fun <T> createNamedUser(factory: NamedFactory<T>, name: String, value: Any): T =
  factory.create(name, value)

private val NAMED_STRING =
  NamedFactory(RemoteString::class.java, "createNamedRemoteString", String::class.java)
private val NAMED_COLOR =
  NamedFactory(RemoteColor::class.java, "createNamedRemoteColor", Int::class.javaPrimitiveType!!)
private val NAMED_FLOAT =
  NamedFactory(RemoteFloat::class.java, "createNamedRemoteFloat", Float::class.javaPrimitiveType!!)
private val NAMED_DP =
  NamedFactory(RemoteDp::class.java, "createNamedRemoteDp", Float::class.javaPrimitiveType!!)

/**
 * `#AARRGGBB`, matching the form `RemoteNamedValue.ColorValue` carries and the connector parses.
 */
private fun Color.toArgbHex(): String = "#%08X".format(toArgb())
