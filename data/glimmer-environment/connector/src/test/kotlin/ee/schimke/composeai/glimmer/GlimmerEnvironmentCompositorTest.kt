package ee.schimke.composeai.glimmer

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory

val GlimmerEnvironmentCompositorTest by testSuite {
  test("black is additive zero and channels saturate") {
    val capture = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
    capture.setRGB(0, 0, 0xff000000.toInt())
    capture.setRGB(1, 0, 0xffff8040.toInt())

    val result = GlimmerEnvironmentCompositor.composite(capture, GlimmerEnvironment.Light)

    assertThat(result.getRGB(0, 0)).isNotEqualTo(0xff000000.toInt())
    assertThat((result.getRGB(1, 0) ushr 16) and 0xff).isEqualTo(255)
  }

  test("transparent captures emit premultiplied light") {
    val transparent = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    val halfAlpha = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    transparent.setRGB(0, 0, 0x00ffffff)
    halfAlpha.setRGB(0, 0, 0x80800000.toInt())

    val baseline =
      GlimmerEnvironmentCompositor.composite(transparent, GlimmerEnvironment.Light).getRGB(0, 0)
    val lit =
      GlimmerEnvironmentCompositor.composite(halfAlpha, GlimmerEnvironment.Light).getRGB(0, 0)

    assertThat(lit and 0x00ffff).isEqualTo(baseline and 0x00ffff)
    assertThat(((lit ushr 16) and 0xff) - ((baseline ushr 16) and 0xff)).isEqualTo(64)
  }

  test("png application preserves raw capture") {
    val dir = createTempDirectory("glimmer-composite-").toFile()
    try {
      val file = File(dir, "capture.png")
      val source = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
      ImageIO.write(source, "png", file)

      val raw = GlimmerEnvironmentCompositor.applyToPng(file, GlimmerEnvironment.Dark)

      assertThat(raw.name).isEqualTo("capture.raw.png")
      assertThat(raw.exists()).isTrue()
      assertThat(file.readBytes().contentEquals(raw.readBytes())).isFalse()
    } finally {
      dir.deleteRecursively()
    }
  }

  test("png application can preserve raw capture without overwriting another processor artifact") {
    val dir = createTempDirectory("glimmer-composite-distinct-raw-").toFile()
    try {
      val file = File(dir, "capture.png")
      val focusRaw = File(dir, "capture.raw.png")
      val glimmerRaw = File(dir, "capture.glimmer.raw.png")
      val source = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
      source.setRGB(0, 0, 0xffffffff.toInt())
      ImageIO.write(source, "png", file)
      focusRaw.writeText("pre-focus-overlay")

      val raw =
        GlimmerEnvironmentCompositor.applyToPng(
          file,
          GlimmerEnvironment.Dark,
          raw = glimmerRaw,
        )

      assertThat(raw).isEqualTo(glimmerRaw)
      assertThat(glimmerRaw.exists()).isTrue()
      assertThat(focusRaw.readText()).isEqualTo("pre-focus-overlay")
      assertThat(file.readBytes().contentEquals(glimmerRaw.readBytes())).isFalse()
    } finally {
      dir.deleteRecursively()
    }
  }
}
