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

  it should "redact a sticker whose summary contains brackets as [表情]" in {
    val raw =
      "[CQ:image,summary=[动画表情],file=a.png,sub_type=1,url=https://example.com/a.png]好"
    ChatCurrentImages.redactCqImages(raw) shouldBe "[表情]好"
  }

  "ChatCurrentImages.imageUrls" should "keep url when summary contains a closing bracket" in {
    val raw =
      "[CQ:image,summary=[动画表情],file=a.png,sub_type=1,url=https://example.com/a.png?x=1&y=2]"
    ChatCurrentImages.imageUrls(raw) shouldBe List("https://example.com/a.png?x=1&y=2")
  }

  it should "unescape html entities in the url" in {
    val raw =
      "[CQ:image,file=a.jpg,url=https://example.com/a.jpg?appid=1&amp;fileid=ab]"
    ChatCurrentImages.imageUrls(raw) shouldBe List("https://example.com/a.jpg?appid=1&fileid=ab")
  }

  it should "read url before file, and ignore a non-http file" in {
    val swapped = "[CQ:image,url=https://example.com/b.jpg,file=b.jpg]"
    ChatCurrentImages.imageUrls(swapped) shouldBe List("https://example.com/b.jpg")
    ChatCurrentImages.imageUrls("[CQ:image,file=local.jpg]") shouldBe Nil
  }

  "ChatCurrentImages.orderedImages" should "keep the file size written on the CQ tag" in {
    val raw =
      "[CQ:image,file=a.jpg,sub_type=0,url=https://example.com/a.jpg,file_size=8151845]"
    ChatCurrentImages.orderedImages(List(raw)) shouldBe List(
      ChatCurrentImages.ImageRef("https://example.com/a.jpg", Some(8151845L)),
    )
  }

  it should "leave size empty when the tag has no file_size" in {
    val raw = "[CQ:image,file=a.jpg,url=https://example.com/a.jpg]"
    ChatCurrentImages.orderedImages(List(raw)).head.fileSize shouldBe None
  }

  "ChatCurrentImages.acceptsDownloadSize" should "skip only when reported size exceeds the download hard cap" in {
    val hard = 20 * 1024 * 1024
    ChatCurrentImages.acceptsDownloadSize(Some(hard.toLong + 1L), hard) shouldBe false
    ChatCurrentImages.acceptsDownloadSize(Some(hard.toLong), hard) shouldBe true
    // 超过送给模型的 4MiB 仍应下载（后面再压），所以对下载硬顶放行
    ChatCurrentImages.acceptsDownloadSize(Some(5L * 1024 * 1024), hard) shouldBe true
  }

  it should "still allow a picture when size was not recorded" in {
    ChatCurrentImages.acceptsDownloadSize(None, 20 * 1024 * 1024) shouldBe true
    ChatCurrentImages.acceptsDownloadSize(Some(50_000_000L), 0) shouldBe true
  }

  "ChatCurrentImages.orderedImageUrls" should "prefer earlier messages, drop duplicates, and skip stickers" in {
    val current = "剑来"
    val newer = "[CQ:image,file=a.jpg,url=https://example.com/new.jpg]"
    val older = "[CQ:image,summary=[动画表情],file=b.png,url=https://example.com/old.jpg]"
    val again = "[CQ:image,file=a.jpg,url=https://example.com/new.jpg]"
    ChatCurrentImages.orderedImageUrls(List(current, newer, older, again)) shouldBe List(
      "https://example.com/new.jpg",
    )
  }

  "ChatCurrentImages.isStickerParams" should "treat sub_type!=0 or 动画表情 summary as sticker" in {
    val sticker = scala.collection.mutable.LinkedHashMap(
      "sub_type" -> "1",
      "summary" -> "[动画表情]",
      "url" -> "https://example.com/a.png",
    )
    val photo = scala.collection.mutable.LinkedHashMap(
      "sub_type" -> "0",
      "url" -> "https://example.com/a.jpg",
    )
    val summaryOnly = scala.collection.mutable.LinkedHashMap(
      "summary" -> "[动画表情]",
      "url" -> "https://example.com/b.png",
    )
    ChatCurrentImages.isStickerParams(sticker) shouldBe true
    ChatCurrentImages.isStickerParams(photo) shouldBe false
    ChatCurrentImages.isStickerParams(summaryOnly) shouldBe true
  }

  "ChatCurrentImages.orderedImages" should "keep normal photos and drop sticker CQ tags" in {
    val photo = "[CQ:image,file=a.jpg,sub_type=0,url=https://example.com/a.jpg,file_size=100]"
    val sticker =
      "[CQ:image,summary=[动画表情],file=b.png,sub_type=1,url=https://example.com/b.png]"
    ChatCurrentImages.orderedImages(List(photo, sticker)) shouldBe List(
      ChatCurrentImages.ImageRef("https://example.com/a.jpg", Some(100L)),
    )
  }

  "ChatCurrentImages.orderedImagesAttributed" should "attach speakers and skip stickers" in {
    val photo = "[CQ:image,file=a.jpg,sub_type=0,url=https://example.com/a.jpg,file_size=100]"
    val sticker =
      "[CQ:image,summary=[动画表情],file=b.png,sub_type=1,url=https://example.com/b.png]"
    ChatCurrentImages.orderedImagesAttributed(
      Seq(
        "葱葱" -> "评价一下",
        "杯子" -> photo,
        "习子" -> sticker,
      ),
    ) shouldBe List(
      ChatCurrentImages.ImageRef("https://example.com/a.jpg", Some(100L), "杯子"),
    )
  }

  "ChatCurrentImages.extractAllAttributed" should "drop unbound images when requireSpeaker is on" in {
    val photo = "[CQ:image,file=a.jpg,sub_type=0,url=https://example.com/a.jpg]"
    ChatCurrentImages.extractAllAttributed(
      Seq("" -> photo),
      maxBytes = 1024,
      maxSide = 100,
      maxCount = 3,
      requireSpeaker = true,
    ) shouldBe Nil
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
