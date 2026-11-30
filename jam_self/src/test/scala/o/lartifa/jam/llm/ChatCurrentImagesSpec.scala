package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ChatCurrentImagesSpec extends AnyFlatSpec with Matchers {

  "ChatCurrentImages.containsCqImage" should "detect CQ image tags" in {
    ChatCurrentImages.containsCqImage("纯文字") shouldBe false
    ChatCurrentImages.containsCqImage(
      """看看[CQ:image,file=a.jpg,url=https://example.com/a.jpg]""",
    ) shouldBe true
  }

  "ChatCurrentImages.redactCqImages" should "replace CQ image tags" in {
    val raw =
      """看看[CQ:image,file=a.jpg,url=https://example.com/a.jpg]这张"""
    ChatCurrentImages.redactCqImages(raw) shouldBe "看看[图片]这张"
  }

  "ChatCurrentImages.detectMime" should "prefer content-type then sniff magic" in {
    ChatCurrentImages.detectMime(Some("image/png"), Array()) shouldBe "image/png"
    ChatCurrentImages.detectMime(Some("image/jpeg"), Array()) shouldBe "image/jpeg"
    // JPEG SOI
    ChatCurrentImages.detectMime(None, Array(0xff.toByte, 0xd8.toByte, 0xff.toByte)) shouldBe "image/jpeg"
    // PNG signature
    val png = Array(
      0x89.toByte, 0x50.toByte, 0x4e.toByte, 0x47.toByte,
      0x0d.toByte, 0x0a.toByte, 0x1a.toByte, 0x0a.toByte,
    )
    ChatCurrentImages.detectMime(None, png) shouldBe "image/png"
    ChatCurrentImages.detectMime(None, Array(1, 2, 3)) shouldBe ""
  }

  "ChatCurrentImages.extract" should "return empty when maxCount is 0" in {
    val msg = """[CQ:image,file=a.jpg,url=https://example.com/a.jpg]"""
    ChatCurrentImages.extract(msg, maxBytes = 1024, maxSide = 100, maxCount = 0) shouldBe Nil
  }
}
