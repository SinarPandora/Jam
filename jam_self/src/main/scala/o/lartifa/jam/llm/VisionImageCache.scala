package o.lartifa.jam.llm

import o.lartifa.jam.common.config.SystemConfig
import o.lartifa.jam.pool.JamContext

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.security.MessageDigest
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * 普通图本地缓存：收到就下载，留 3 天。钥匙优先用 CQ 的 file=，url 会过期不能当钥匙。
 * 不放 tmp，就寝会清空临时目录。
 */
object VisionImageCache {

  val TtlMillis: Long = 3L * 24 * 60 * 60 * 1000
  val MaxDirBytes: Long = 2L * 1024 * 1024 * 1024

  @volatile private var dirOverride: Option[Path] = None
  @volatile private var maxDirBytes: Long = MaxDirBytes
  @volatile private[llm] var fetchUrl: (String, Int) => Option[Array[Byte]] =
    (url, cap) => ChatCurrentImagesDownload.downloadBytes(url, cap)
  @volatile private[llm] var refreshMessage: Long => Option[String] = defaultRefresh

  private val locks = new java.util.concurrent.ConcurrentHashMap[String, Object]()

  def cacheDir: Path =
    dirOverride.getOrElse {
      val tmp = Paths.get(SystemConfig.tempDir).toAbsolutePath.normalize()
      Option(tmp.getParent).getOrElse(tmp).resolve("image-cache")
    }

  def cacheKey(fileKey: Option[String], url: String): String =
    fileKey.map(_.trim).filter(_.nonEmpty).map(sanitize).getOrElse(urlHash(url))

  def extractSlots(
    slots: Seq[ChatCurrentImages.PhotoSlot],
    maxBytes: Int,
    maxSide: Int,
    maxCount: Int,
    downloadMaxBytes: Int,
    mozJpegPath: String,
    requireSpeaker: Boolean,
  ): List[ChatCurrentImages.VisionImage] = {
    if (maxCount <= 0 || slots.isEmpty) Nil
    else {
      val cjpeg = VisionMozJpeg.resolveCjpeg(mozJpegPath)
      val seen = mutable.LinkedHashSet.empty[String]
      slots.iterator
        .filter(slot => !requireSpeaker || slot.speaker.trim.nonEmpty)
        .filter(slot => ChatCurrentImages.acceptsDownloadSize(slot.fileSize, downloadMaxBytes))
        .flatMap { slot =>
          slot.url.map(_.trim).filter(_.nonEmpty).flatMap { url =>
            val key = cacheKey(slot.fileKey, url)
            if (!seen.add(key)) None
            else
              loadOrDownload(key, url, slot.messageId, downloadMaxBytes).flatMap { bytes =>
                ChatCurrentImagesDownload
                  .bytesToVision(bytes, key, maxBytes, maxSide, cjpeg)
                  .map(_.copy(speaker = slot.speaker.trim, slotIndex = slot.index))
              }
          }
        }
        .take(maxCount)
        .toList
    }
  }

  def prefetchLater(message: String, messageId: Long): Unit = {
    if (!ChatCurrentImages.containsNormalPhoto(message)) ()
    else {
      val thread = new Thread(
        () => prefetch(message, messageId),
        "vision-image-prefetch",
      )
      thread.setDaemon(true)
      thread.start()
    }
  }

  def prefetch(message: String, messageId: Long): Unit = {
    val refs = ChatCurrentImages.normalPhotoRefs(message)
    refs.zipWithIndex.foreach { case ((key, url, size), idx) =>
      if (ChatCurrentImages.acceptsDownloadSize(size, ChatCurrentImages.DefaultDownloadMaxBytes)) {
        loadOrDownload(key, url, messageId, ChatCurrentImages.DefaultDownloadMaxBytes)
        writeIndex(messageId, idx, key)
      }
    }
  }

  def cleanup(nowMs: Long = System.currentTimeMillis()): Unit = {
    val dir = cacheDir
    if (!Files.isDirectory(dir)) ()
    else {
      val files = listCacheFiles(dir)
      files.foreach { path =>
        val age = nowMs - Files.getLastModifiedTime(path).toMillis
        if (age > TtlMillis) Try(Files.deleteIfExists(path))
      }
      enforceCap(dir)
    }
  }

  private[llm] def setDirForTest(dir: Path): Unit = {
    dirOverride = Some(dir)
    Files.createDirectories(dir)
  }

  private[llm] def setMaxDirBytesForTest(n: Long): Unit =
    maxDirBytes = n

  private[llm] def resetForTest(): Unit = {
    dirOverride = None
    maxDirBytes = MaxDirBytes
    fetchUrl = (url, cap) => ChatCurrentImagesDownload.downloadBytes(url, cap)
    refreshMessage = defaultRefresh
    locks.clear()
  }

  private[llm] def readBytes(key: String): Option[Array[Byte]] = {
    val path = fileFor(key)
    if (!Files.isRegularFile(path)) None
    else {
      val age = System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis
      if (age > TtlMillis) {
        Try(Files.deleteIfExists(path))
        None
      } else Try(Files.readAllBytes(path)).toOption.filter(_.nonEmpty)
    }
  }

  private def loadOrDownload(
    key: String,
    url: String,
    messageId: Long,
    downloadMaxBytes: Int,
  ): Option[Array[Byte]] = {
    val lock = locks.computeIfAbsent(key, _ => new Object)
    lock.synchronized {
      readBytes(key).orElse {
        val downloaded =
          fetchUrl(url, downloadMaxBytes).orElse(refreshAndFetch(key, url, messageId, downloadMaxBytes))
        downloaded.foreach(bytes => writeBytes(key, bytes))
        downloaded
      }
    }
  }

  private def refreshAndFetch(
    key: String,
    oldUrl: String,
    messageId: Long,
    downloadMaxBytes: Int,
  ): Option[Array[Byte]] = {
    if (messageId <= 0L) None
    else
      refreshMessage(messageId).flatMap { raw =>
        ChatCurrentImages.normalPhotoRefs(raw).collectFirst {
          case (freshKey, freshUrl, size)
              if freshKey == key && freshUrl != oldUrl &&
                ChatCurrentImages.acceptsDownloadSize(size, downloadMaxBytes) =>
            freshUrl
        }.flatMap(fetchUrl(_, downloadMaxBytes))
      }
  }

  private def defaultRefresh(messageId: Long): Option[String] =
    Try(Option(JamContext.apiClient).flatMap(_.getMsg(messageId)).map(_.rawMessage)).toOption.flatten

  private def writeBytes(key: String, bytes: Array[Byte]): Unit = {
    if (bytes == null || bytes.isEmpty) ()
    else {
      val dir = cacheDir
      Files.createDirectories(dir)
      val target = fileFor(key)
      val tmp = dir.resolve(target.getFileName.toString + ".part")
      Files.write(tmp, bytes)
      Try(Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE))
        .orElse(Try(Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)))
        .get
      enforceCap(dir)
    }
  }

  private def writeIndex(messageId: Long, ordinal: Int, key: String): Unit = {
    if (messageId <= 0L) ()
    else {
      val idxDir = cacheDir.resolve("idx")
      Files.createDirectories(idxDir)
      Files.write(idxDir.resolve(s"$messageId-$ordinal"), key.getBytes(StandardCharsets.UTF_8))
    }
  }

  private def fileFor(key: String): Path =
    cacheDir.resolve(sanitize(key))

  private def sanitize(raw: String): String = {
    val cleaned = raw.trim.replaceAll("[^A-Za-z0-9._-]", "_")
    if (cleaned.isEmpty) "unnamed" else cleaned.take(180)
  }

  private def urlHash(url: String): String = {
    val stripped = Option(url).map(_.trim).getOrElse("").takeWhile(_ != '?')
    val digest = MessageDigest.getInstance("SHA-256").digest(stripped.getBytes(StandardCharsets.UTF_8))
    digest.map(b => f"${b & 0xff}%02x").mkString
  }

  private def listCacheFiles(dir: Path): List[Path] = {
    if (!Files.isDirectory(dir)) Nil
    else {
      val stream = Files.walk(dir)
      try
        stream.iterator().asScala
          .filter(p => Files.isRegularFile(p) && !p.getFileName.toString.endsWith(".part"))
          .toList
      finally stream.close()
    }
  }

  private def enforceCap(dir: Path): Unit = {
    val files = listCacheFiles(dir).filterNot(_.getParent.getFileName.toString == "idx")
    val total = files.map(p => Try(Files.size(p)).getOrElse(0L)).sum
    if (total <= maxDirBytes) ()
    else {
      var remaining = total
      files.sortBy(p => Files.getLastModifiedTime(p).toMillis).foreach { path =>
        if (remaining > maxDirBytes) {
          val size = Try(Files.size(path)).getOrElse(0L)
          if (Try(Files.deleteIfExists(path)).getOrElse(false)) remaining -= size
        }
      }
    }
  }
}
