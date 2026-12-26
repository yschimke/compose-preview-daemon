package ee.schimke.composeai.daemon

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Font
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val FontSubsetterTest by testSuite {
  test("subset shrinks the face to a fraction yet still renders the used glyphs") {
    val full = fixtureFont()
    val subset = FontSubsetter.subset(full, codePoints("Filled card"))!!
    // The 108 KB face collapses to a few KB once only the drawn glyphs (and no layout/hinting
    // tables) are kept — the whole point of the embed-without-bloat path.
    assertTrue(
      subset.size < full.size / 8,
      "subset (${subset.size} B) must be far smaller than full (${full.size} B)",
    )
    // Still a valid font that can draw every requested glyph — the outlines are untouched.
    val font = Font.createFont(Font.TRUETYPE_FONT, ByteArrayInputStream(subset))
    for (c in "Filled card") {
      if (c == ' ') continue
      assertTrue(font.canDisplay(c), "subset must still display '$c'")
    }
  }

  test("subset only carries the requested glyphs so a different charset is absent") {
    // A subset for "AB" must not be able to draw a CJK glyph the face never needed here.
    val subset = FontSubsetter.subset(fixtureFont(), codePoints("AB"))!!
    val font = Font.createFont(Font.TRUETYPE_FONT, ByteArrayInputStream(subset))
    assertTrue(font.canDisplay('A'))
    assertTrue(!font.canDisplay('中'), "unused glyph must be dropped")
  }

  test("printable ascii base covers letters digits and punctuation yet stays small") {
    val full = fixtureFont()
    val subset = FontSubsetter.subset(full, FontSubsetter.PRINTABLE_ASCII)!!
    // Still a fraction of the full face even carrying the whole ASCII base…
    assertTrue(subset.size < full.size / 4, "base subset stays small (${subset.size} B)")
    // …and it draws the glyphs a designer would type — a–z, A–Z, digits, common punctuation.
    val font = Font.createFont(Font.TRUETYPE_FONT, ByteArrayInputStream(subset))
    for (c in "azAZ09.,:;!?()-/@#%&") assertTrue(font.canDisplay(c), "base must display '$c'")
  }

  test("subset skips text that needs complex shaping") {
    // Arabic (needs joining/reordering) and a Latin base + combining mark (needs mark positioning)
    // must not be glyf-subset — the shaping tables this path strips are required — so it returns
    // null and the caller embeds the full, intact face.
    assertNull(FontSubsetter.subset(fixtureFont(), codePoints("مرحبا")), "arabic needs shaping")
    assertNull(
      FontSubsetter.subset(fixtureFont(), codePoints("é")),
      "combining mark needs shaping",
    )
    // Plain Latin + digits is simple — this one does subset.
    assertNotNull(FontSubsetter.subset(fixtureFont(), codePoints("Filled 123")))
  }

  test("subset has a consistent whole font checksum") {
    val subset = FontSubsetter.subset(fixtureFont(), codePoints("Filled card"))!!
    // With head.checkSumAdjustment written correctly, the sum of the entire file as big-endian
    // uint32 is exactly 0xB1B0AFBA — the invariant a strict sfnt sanitizer checks.
    val buf = java.nio.ByteBuffer.wrap(subset)
    var sum = 0
    var p = 0
    while (p + 4 <= subset.size) {
      sum += buf.getInt(p)
      p += 4
    }
    assertEquals(0xB1B0AFBA.toInt(), sum)
  }

  test("subset does not declare an os2 version longer than the table") {
    val subset = FontSubsetter.subset(fixtureFont(), codePoints("Filled card"))!!
    val record = tableRecord(subset, "OS/2")!!
    val version = ByteBuffer.wrap(subset).getShort(record.offset).toInt() and 0xFFFF

    assertTrue(
      record.length >= os2LengthFor(version),
      "OS/2 version $version requires at least ${os2LengthFor(version)} bytes, " +
        "but table length is ${record.length}",
    )
  }

  test("subset is best effort and returns null rather than throwing") {
    assertNull(FontSubsetter.subset(ByteArray(0), codePoints("A")), "empty font bytes")
    assertNull(FontSubsetter.subset(fixtureFont(), emptySet()), "no code points requested")
    assertNull(
      FontSubsetter.subset(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), codePoints("A")),
      "unparseable bytes",
    )
  }
}

private data class TableRecord(val offset: Int, val length: Int)

/** DroidSansMono (Apache-2.0), the smallest catalog face — a real glyf-based TTF to subset. */
private fun fixtureFont(): ByteArray =
  object {}.javaClass.getResourceAsStream("/fonts/DroidSansMono.ttf")!!.use { it.readBytes() }

private fun codePoints(text: String): Set<Int> = text.codePoints().toArray().toSet()

private fun tableRecord(font: ByteArray, tag: String): TableRecord? {
  val input = ByteBuffer.wrap(font)
  val numTables = input.getShort(4).toInt() and 0xFFFF
  for (i in 0 until numTables) {
    val rec = 12 + i * 16
    val recTag = String(font, rec, 4, Charsets.ISO_8859_1)
    if (recTag == tag) return TableRecord(input.getInt(rec + 8), input.getInt(rec + 12))
  }
  return null
}

private fun os2LengthFor(version: Int): Int =
  when (version) {
    0 -> 78
    1 -> 86
    in 2..5 -> 96
    else -> 96
  }
