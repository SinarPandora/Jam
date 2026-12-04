package o.lartifa.jam.llm

import com.sksamuel.scrimage.ImmutableImage
import com.sksamuel.scrimage.nio.PngWriter
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.awt.Color
import java.awt.image.BufferedImage

class VisionMozJpegSpec extends AnyFlatSpec with Matchers {

  private val cjpeg: Option[String] = VisionMozJpeg.resolveCjpeg("")

  "VisionMozJpeg.resolveCjpeg" should "find a usable MozJPEG binary on this machine when installed" in {
    assume(cjpeg.isDefined, "本机未安装 MozJPEG（brew install mozjpeg），跳过压缩集成断言")
    cjpeg.get should include("cjpeg")
  }

  "VisionMozJpeg.boundLongSide" should "scale down when the long side exceeds the cap" in {
    val img = solidImage(3000, 2000, Color.BLUE)
    val bounded = VisionMozJpeg.boundLongSide(img, 1024)
    math.max(bounded.width, bounded.height) shouldBe 1024
    bounded.width should be > 0
    bounded.height should be > 0
  }

  it should "leave a small image alone" in {
    val img = solidImage(800, 600, Color.RED)
    val bounded = VisionMozJpeg.boundLongSide(img, 2048)
    bounded.width shouldBe 800
    bounded.height shouldBe 600
  }

  "VisionMozJpeg.compressToBudget" should "encode an oversized PNG under the byte budget" in {
    assume(cjpeg.isDefined, "本机未安装 MozJPEG，跳过")
    // 噪声图不易被压缩得太狠，保证有体积可压
    val noisy = noisyImage(2400, 1800)
    val rawPng = noisy.bytes(PngWriter.MaxCompression)
    rawPng.length should be > 200_000

    val budget = 120_000
    val out = VisionMozJpeg.compressToBudget(noisy, budget, maxSide = 1280, cjpeg.get)
    out shouldBe defined
    out.get.length should be <= budget
    // 压出来应是 JPEG
    out.get(0) shouldBe 0xff.toByte
    out.get(1) shouldBe 0xd8.toByte
  }

  it should "respect maxSide after compression" in {
    assume(cjpeg.isDefined, "本机未安装 MozJPEG，跳过")
    val img = noisyImage(3200, 2400)
    val out = VisionMozJpeg.compressToBudget(img, maxBytes = 500_000, maxSide = 1024, cjpeg.get)
    out shouldBe defined
    val decoded = ImmutableImage.loader().fromBytes(out.get)
    math.max(decoded.width, decoded.height) should be <= 1024
  }

  private def solidImage(w: Int, h: Int, color: Color): ImmutableImage = {
    val buf = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = buf.createGraphics()
    g.setColor(color)
    g.fillRect(0, 0, w, h)
    g.dispose()
    ImmutableImage.fromAwt(buf)
  }

  private def noisyImage(w: Int, h: Int): ImmutableImage = {
    val buf = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val rnd = new scala.util.Random(42)
    var y = 0
    while (y < h) {
      var x = 0
      while (x < w) {
        val v = rnd.nextInt(256)
        buf.setRGB(x, y, (v << 16) | (v << 8) | v)
        x += 1
      }
      y += 1
    }
    ImmutableImage.fromAwt(buf)
  }
}
