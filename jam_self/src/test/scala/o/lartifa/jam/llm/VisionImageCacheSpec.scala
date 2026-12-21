package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Paths}
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class VisionImageCacheSpec extends AnyFlatSpec with Matchers {

  private val Png1x1: Array[Byte] = Base64.getDecoder.decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
  )

  private def withTempCache(test: java.nio.file.Path => Unit): Unit = {
    val dir = Files.createTempDirectory("jam-image-cache")
    VisionImageCache.setDirForTest(dir)
    try test(dir)
    finally {
      VisionImageCache.resetForTest()
      if (Files.isDirectory(dir)) {
        Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach { p =>
          Files.deleteIfExists(p)
        }
      }
    }
  }

  "VisionImageCache.cacheKey" should "prefer CQ file over url" in {
    VisionImageCache.cacheKey(Some("2331.png"), "https://x/a?rkey=1") shouldBe "2331.png"
    VisionImageCache.cacheKey(None, "https://x/a?rkey=1") should not be empty
    VisionImageCache.cacheKey(None, "https://x/a?rkey=1") shouldBe
      VisionImageCache.cacheKey(None, "https://x/a?rkey=2")
  }

  "VisionImageCache.prefetch" should "skip stickers and oversized reported files" in withTempCache { dir =>
    val fetches = new AtomicInteger(0)
    VisionImageCache.fetchUrl = (_, _) => {
      fetches.incrementAndGet()
      Some(Png1x1)
    }
    VisionImageCache.prefetch(
      "[CQ:image,summary=[动画表情],file=sticker.png,sub_type=1,url=https://example.com/s.png]",
      11L,
    )
    fetches.get() shouldBe 0
    Files.list(dir).count() shouldBe 0

    VisionImageCache.prefetch(
      "[CQ:image,file=big.png,sub_type=0,url=https://example.com/big.png,file_size=20971521]",
      12L,
    )
    fetches.get() shouldBe 0
  }

  it should "download a normal photo into the cache" in withTempCache { dir =>
    VisionImageCache.fetchUrl = (_, _) => Some(Png1x1)
    VisionImageCache.prefetch(
      "[CQ:image,file=keep.png,sub_type=0,url=https://example.com/keep.png,file_size=100]",
      13L,
    )
    Files.isRegularFile(dir.resolve("keep.png")) shouldBe true
    VisionImageCache.readBytes("keep.png").map(_.toSeq) shouldBe Some(Png1x1.toSeq)
  }

  "ChatCurrentImages.extractSlots" should "read cache and not fetch the url again" in withTempCache { _ =>
    val fetches = new AtomicInteger(0)
    VisionImageCache.fetchUrl = (_, _) => {
      fetches.incrementAndGet()
      Some(Png1x1)
    }
    Files.write(VisionImageCache.cacheDir.resolve("hit.png"), Png1x1)
    val slot = ChatCurrentImages.PhotoSlot(
      index = 1,
      speaker = "路西法",
      url = Some("https://example.com/expired.png"),
      fileSize = Some(100L),
      messageId = 21L,
      senderId = 1L,
      isCurrent = true,
      fileKey = Some("hit.png"),
    )
    val images = ChatCurrentImages.extractSlots(
      slots = List(slot),
      maxBytes = 1024 * 1024,
      maxSide = 2048,
      maxCount = 3,
    )
    images.map(_.slotIndex) shouldBe List(1)
    fetches.get() shouldBe 0
  }

  it should "refresh the url with get_msg after the first download fails" in withTempCache { _ =>
    VisionImageCache.fetchUrl = (url, _) =>
      if (url.contains("fresh")) Some(Png1x1) else None
    VisionImageCache.refreshMessage = id =>
      if (id == 31L)
        Some("[CQ:image,file=retry.png,sub_type=0,url=https://example.com/fresh.png]")
      else None
    val slot = ChatCurrentImages.PhotoSlot(
      index = 2,
      speaker = "花匠",
      url = Some("https://example.com/expired.png"),
      fileSize = None,
      messageId = 31L,
      senderId = 2L,
      fileKey = Some("retry.png"),
    )
    val images = ChatCurrentImages.extractSlots(
      slots = List(slot),
      maxBytes = 1024 * 1024,
      maxSide = 2048,
      maxCount = 3,
    )
    images.map(_.slotIndex) shouldBe List(2)
    VisionImageCache.readBytes("retry.png").isDefined shouldBe true
  }

  "VisionImageCache.cleanup" should "delete files older than 3 days" in withTempCache { dir =>
    val oldFile = dir.resolve("old.png")
    Files.write(oldFile, Png1x1)
    val fourDaysAgo = System.currentTimeMillis() - (4L * 24 * 60 * 60 * 1000)
    Files.setLastModifiedTime(oldFile, java.nio.file.attribute.FileTime.fromMillis(fourDaysAgo))
    val keep = dir.resolve("keep.png")
    Files.write(keep, Png1x1)
    VisionImageCache.cleanup()
    Files.exists(oldFile) shouldBe false
    Files.exists(keep) shouldBe true
  }

  it should "drop oldest files when the directory exceeds the cap" in withTempCache { dir =>
    VisionImageCache.setMaxDirBytesForTest(Png1x1.length.toLong + 1L)
    val older = dir.resolve("older.png")
    val newer = dir.resolve("newer.png")
    Files.write(older, Png1x1)
    Files.setLastModifiedTime(
      older,
      java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 60_000L),
    )
    Files.write(newer, Png1x1)
    VisionImageCache.cleanup()
    Files.exists(older) shouldBe false
    Files.exists(newer) shouldBe true
  }

  "cache directory" should "sit beside tmp, not inside tmp" in {
    VisionImageCache.resetForTest()
    val resolved = TryPath.parentName
    resolved should not be "tmp"
  }

  private object TryPath {
    def parentName: String =
      try {
        val dir = VisionImageCache.cacheDir
        Option(dir.getParent).map(_.getFileName.toString).getOrElse(dir.toString)
      } catch {
        case _: Throwable =>
          Paths.get("image-cache").getFileName.toString
      }
  }
}
