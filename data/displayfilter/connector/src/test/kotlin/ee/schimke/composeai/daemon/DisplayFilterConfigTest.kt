package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.data.displayfilter.DisplayFilter
import kotlin.test.assertEquals

val DisplayFilterConfigTest by testSuite {
  test("parses comma separated ids in source order") {
    assertEquals(
      listOf(DisplayFilter.Grayscale, DisplayFilter.Invert, DisplayFilter.DeuteranopiaSimulation),
      DisplayFilterConfig.parseFilters("grayscale,invert,deuteranopia"),
    )
  }

  test("trims whitespace and tolerant of empty tokens") {
    assertEquals(
      listOf(DisplayFilter.Grayscale, DisplayFilter.Invert),
      DisplayFilterConfig.parseFilters("  grayscale , , invert "),
    )
  }

  test("empty or null produces empty list") {
    assertEquals(emptyList<DisplayFilter>(), DisplayFilterConfig.parseFilters(null))
    assertEquals(emptyList<DisplayFilter>(), DisplayFilterConfig.parseFilters(""))
    assertEquals(emptyList<DisplayFilter>(), DisplayFilterConfig.parseFilters("   "))
  }

  test("unknown filter ids are dropped silently") {
    assertEquals(
      listOf(DisplayFilter.Grayscale),
      DisplayFilterConfig.parseFilters("grayscale,bogusfilter,monochrome"),
    )
  }

  test("duplicates are collapsed") {
    assertEquals(
      listOf(DisplayFilter.Grayscale, DisplayFilter.Invert),
      DisplayFilterConfig.parseFilters("grayscale,invert,grayscale"),
    )
  }
}
