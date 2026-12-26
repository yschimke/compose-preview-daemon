package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.daemon.protocol.AmbientOverride
import ee.schimke.composeai.daemon.protocol.AmbientStateOverride
import ee.schimke.composeai.daemon.protocol.PreviewOverrideValue
import ee.schimke.composeai.daemon.protocol.PreviewOverrides
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Desktop twin of `RobolectricHostHeldOverrideCarryTest` — the held (interactive / recording) lane
 * must keep whatever the resolved spec already carried.
 *
 * The desktop adapter dropped even more than the Android one: it named only `material3Theme` and
 * `wallpaper`, so a `@OverrideVariant` seed, `ambient`, `gestures`, `focus`, `talkBack`,
 * `touchOverlay`, `permissions`, `remoteCompose` and `launcherWidget` all fell out of a live
 * session's spec (yschimke/wear-m3-catalog#33).
 */
val DesktopHeldOverrideCarryTest by testSuite {
  test("held session keeps the baked variant seed when the viewer sends no knob") {
    val spec = host().applyOverridesForTest(variantSpec(SPLIT_SEED), PreviewOverrides())

    assertNotNull(spec.overrides, "the baked seed must survive the held-session merge")
    assertEquals(
      PreviewOverrideValue.BooleanValue(true),
      spec.overrides?.namedOverrides?.get("split"),
    )
  }

  test("an edited knob wins over the seed it shares a key with") {
    val spec =
      host()
        .applyOverridesForTest(
          variantSpec(
            PreviewOverrides(
              namedOverrides =
                mapOf(
                  "split" to PreviewOverrideValue.BooleanValue(true),
                  "label" to PreviewOverrideValue.StringValue("Primary"),
                ),
            ),
          ),
          PreviewOverrides(
            namedOverrides = mapOf("label" to PreviewOverrideValue.StringValue("edited")),
          ),
        )

    assertEquals(
      PreviewOverrideValue.StringValue("edited"),
      spec.overrides?.namedOverrides?.get("label"),
    )
    assertEquals(
      PreviewOverrideValue.BooleanValue(true),
      spec.overrides?.namedOverrides?.get("split"),
      "an untouched seed must not be cleared by the edit",
    )
  }

  test("held session keeps the other extension fields the spec carried") {
    val spec =
      host()
        .applyOverridesForTest(
          variantSpec(
            PreviewOverrides(
              ambient = AmbientOverride(state = AmbientStateOverride.AMBIENT),
              touchOverlay = true,
            ),
          ),
          PreviewOverrides(),
        )

    assertEquals(AmbientOverride(state = AmbientStateOverride.AMBIENT), spec.overrides?.ambient)
    assertEquals(true, spec.overrides?.touchOverlay)
  }
}

private val SPLIT_SEED by lazy {
  PreviewOverrides(namedOverrides = mapOf("split" to PreviewOverrideValue.BooleanValue(true)))
}

private fun host() = DesktopHost(previewSpecResolver = { variantSpec(SPLIT_SEED) })

/** What `renderSpecFromInfo` resolves for a `_VARIANT_split` preview. */
private fun variantSpec(carried: PreviewOverrides) =
  RenderSpec(
    previewId = "ee.example.SelectionButtonsKt.SwitchRow_VARIANT_split",
    className = "ee.example.SelectionButtonsKt",
    functionName = "SwitchRow",
    overrides = carried,
  )
