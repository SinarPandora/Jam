package o.lartifa.jam.llm

import o.lartifa.jam.onebot.cq.ReplyExpand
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

  "ChatCurrentImages" should "read both sub_type and subType" in {
    Seq("sub_type", "subType").foreach { key =>
      val sticker = s"[CQ:image,file=a.png,$key=1,url=https://x/a.png,file_size=9]"
      val photo = s"[CQ:image,file=b.png,$key=0,url=https://x/b.png,file_size=9]"
      ChatCurrentImages.containsNormalPhoto(sticker) shouldBe false
      ChatCurrentImages.containsNormalPhoto(photo) shouldBe true
      ChatCurrentImages.redactCqImages(sticker + photo) shouldBe "[表情][图片]"
      ChatCurrentImages.normalPhotoRefs(photo) shouldBe
        ChatCurrentImages.normalPhotoRefs("[CQ:image,file=b.png,url=https://x/b.png,file_size=9]")
    }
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

  "ChatCurrentImages.containsNormalPhoto" should "distinguish normal photos from stickers and text" in {
    ChatCurrentImages.containsNormalPhoto("[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]") shouldBe true
    ChatCurrentImages.containsNormalPhoto("[CQ:image,summary=[动画表情],file=b.png,sub_type=1,url=https://x/b.png]") shouldBe false
    ChatCurrentImages.containsNormalPhoto("纯文字") shouldBe false
  }

  "ChatCurrentImages.redactExpandedAttributed" should "bind quoted images to the quoted sender and current images to current sender" in {
    val raw =
      "[引用]花匠：[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]\n" +
        "[CQ:image,summary=[动画表情],file=b.png,sub_type=1,url=https://x/b.png]" +
        "[CQ:image,file=c.jpg,sub_type=0,url=https://x/c.jpg] 看看"
    val (shown, slots) = ChatCurrentImages.redactExpandedAttributed(
      message = raw,
      speaker = "葱葱",
      startIndex = 1,
      messageId = 88L,
      senderId = 2002L,
      isCurrent = true,
    )
    shown shouldBe "[引用]花匠：[图片#1（花匠发的）]\n[表情][图片#2（葱葱发的）] 看看"
    slots shouldBe List(
      ChatCurrentImages.PhotoSlot(
        1,
        "花匠",
        Some("https://x/a.jpg"),
        None,
        88L,
        -1L,
        isCurrent = false,
        isQuoted = true,
        isCurrentQuote = true,
        fileKey = Some("a.jpg"),
      ),
      ChatCurrentImages.PhotoSlot(
        2,
        "葱葱",
        Some("https://x/c.jpg"),
        None,
        88L,
        2002L,
        isCurrent = true,
        isQuoted = false,
        fileKey = Some("c.jpg"),
      ),
    )

    val (_, histSlots) = ChatCurrentImages.redactExpandedAttributed(
      message = "[引用]马雅茹：[CQ:image,file=h.jpg,sub_type=0,url=https://x/h.jpg]\n同感",
      speaker = "暗黑大局",
      startIndex = 1,
      messageId = 77L,
      senderId = 1001L,
      isCurrent = false,
    )
    histSlots shouldBe List(
      ChatCurrentImages.PhotoSlot(
        1,
        "马雅茹",
        Some("https://x/h.jpg"),
        None,
        77L,
        -1L,
        isCurrent = false,
        isQuoted = true,
        isCurrentQuote = false,
        fileKey = Some("h.jpg"),
      ),
    )
  }

  it should "parse adjacent CQ image tags independently without swallowing the second tag" in {
    val raw =
      "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]" +
        "[CQ:image,file=b.jpg,sub_type=0,url=https://x/b.jpg]"
    val (shown, slots) = ChatCurrentImages.redactCqImagesAttributed(raw, speaker = "对", startIndex = 1)
    shown shouldBe "[图片#1（对发的）][图片#2（对发的）]"
    slots.map(s => (s.index, s.url)) shouldBe List(
      (1, Some("https://x/a.jpg")),
      (2, Some("https://x/b.jpg")),
    )
  }

  it should "attribute image kept on quote line after separateQuoteBody to quoted speaker as current quote" in {
    val img = "[CQ:image,file=a.jpg,sub_type=0,url=https://x/a.jpg]"
    val expanded = ReplyExpand.expandForChat(
      "[CQ:reply,id=9][CQ:at,qq=2104971390] mayaru 的学校厕所.jpg",
      id => if (id == 9L) Some(ReplyExpand.formatQuote("对", img)) else None,
      id => if (id == 2104971390L) Some("对") else None,
    )
    expanded shouldBe s"[引用]对：$img\n@对 mayaru 的学校厕所.jpg"
    val (shown, slots) = ChatCurrentImages.redactExpandedAttributed(
      message = expanded,
      speaker = "喵君",
      startIndex = 1,
      messageId = 99L,
      senderId = 1001L,
      isCurrent = true,
    )
    shown shouldBe "[引用]对：[图片#1（对发的）]\n@对 mayaru 的学校厕所.jpg"
    slots shouldBe List(
      ChatCurrentImages.PhotoSlot(
        1,
        "对",
        Some("https://x/a.jpg"),
        None,
        99L,
        -1L,
        isCurrent = false,
        isQuoted = true,
        isCurrentQuote = true,
        fileKey = Some("a.jpg"),
      ),
    )
    ChatFallbackService.selectVisionSlots(
      visionOn = true,
      replyScoped = true,
      currentSenderId = 1001L,
      currentPlainText = expanded,
      slots = slots,
      historyNewestFirst = Nil,
    ) shouldBe slots
  }
}
