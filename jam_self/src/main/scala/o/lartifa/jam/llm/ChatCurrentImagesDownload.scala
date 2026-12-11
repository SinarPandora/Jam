package o.lartifa.jam.llm

import com.sksamuel.scrimage.ImmutableImage
import o.lartifa.jam.pool.JamContext
import zio.ZIO

import java.util.Base64
import scala.util.{Failure, Try}

/**
 * 看图下载与压图：从 URL 拉字节，超预算时走 MozJPEG。
 * 从 [[ChatCurrentImages]] 拆出，避免单文件超行数基线。
 */
private[llm] object ChatCurrentImagesDownload {

  def downloadAsVision(
    url: String,
    maxBytes: Int,
    maxSide: Int,
    downloadMaxBytes: Int,
    cjpeg: Option[String],
  ): Option[ChatCurrentImages.VisionImage] = {
    val resp = Try(requests.get(url, readTimeout = 15000, connectTimeout = 8000)).recoverWith { err =>
      JamContext.runZIO(ZIO.logWarning(s"看图下载失败：$url — ${err.getMessage}"))
      Failure(err)
    }.getOrElse(return None)
    if (resp.statusCode < 200 || resp.statusCode >= 300) {
      JamContext.runZIO(ZIO.logWarning(s"看图下载 HTTP ${resp.statusCode}：$url"))
      return None
    }
    val bytes = resp.bytes
    if (bytes == null || bytes.isEmpty) return None
    if (downloadMaxBytes > 0 && bytes.length > downloadMaxBytes) {
      JamContext.runZIO(
        ZIO.logDebug(s"看图跳过（下载体积 ${bytes.length} > 硬顶 $downloadMaxBytes）：$url"),
      )
      return None
    }
    val mime = detectMime(resp.contentType, bytes)
    if (mime.isEmpty) {
      JamContext.runZIO(ZIO.logDebug(s"看图跳过（格式不支持）：$url"))
      return None
    }
    val img = Try(ImmutableImage.loader().fromBytes(bytes)).getOrElse {
      JamContext.runZIO(ZIO.logDebug(s"看图跳过（无法解码）：$url"))
      return None
    }
    val side = math.max(img.width, img.height)
    val withinBytes = maxBytes <= 0 || bytes.length <= maxBytes
    val withinSide = maxSide <= 0 || side <= maxSide
    if (withinBytes && withinSide) {
      val b64 = Base64.getEncoder.encodeToString(bytes)
      return Some(ChatCurrentImages.VisionImage(s"data:$mime;base64,$b64", mime, bytes.length, side))
    }
    val encoder = cjpeg.getOrElse {
      JamContext.runZIO(
        ZIO.logWarning(
          s"看图需压缩但未找到 MozJPEG cjpeg（体积=${bytes.length}, 边长=$side），已跳过：$url",
        ),
      )
      return None
    }
    VisionMozJpeg.compressToBudget(img, maxBytes, maxSide, encoder) match {
      case None =>
        JamContext.runZIO(
          ZIO.logDebug(s"看图跳过（MozJPEG 仍压不进预算 maxBytes=$maxBytes maxSide=$maxSide）：$url"),
        )
        None
      case Some(compressed) =>
        val outSide = Try {
          val out = ImmutableImage.loader().fromBytes(compressed)
          math.max(out.width, out.height)
        }.getOrElse(side)
        JamContext.runZIO(
          ZIO.logDebug(
            s"看图已压：${bytes.length}→${compressed.length} bytes，边长 $side→$outSide：$url",
          ),
        )
        val b64 = Base64.getEncoder.encodeToString(compressed)
        Some(
          ChatCurrentImages.VisionImage(
            s"data:image/jpeg;base64,$b64",
            "image/jpeg",
            compressed.length,
            outSide,
          ),
        )
    }
  }

  def detectMime(contentType: Option[String], bytes: Array[Byte]): String =
    contentType
      .map(_.toLowerCase)
      .collect {
        case ct if ct.contains("jpeg") || ct.contains("jpg") => "image/jpeg"
        case ct if ct.contains("png")                        => "image/png"
        case ct if ct.contains("gif")                        => "image/gif"
        case ct if ct.contains("webp")                       => "image/webp"
      }
      .getOrElse(sniffMime(bytes))

  private def sniffMime(bytes: Array[Byte]): String = {
    if (bytes.length >= 3 && (bytes(0) & 0xff) == 0xff && (bytes(1) & 0xff) == 0xd8) "image/jpeg"
    else if (
      bytes.length >= 8 &&
      bytes(0) == 0x89.toByte && bytes(1) == 0x50 && bytes(2) == 0x4e && bytes(3) == 0x47
    ) "image/png"
    else if (
      bytes.length >= 6 &&
      bytes(0) == 'G' && bytes(1) == 'I' && bytes(2) == 'F'
    ) "image/gif"
    else if (
      bytes.length >= 12 &&
      bytes(0) == 'R' && bytes(1) == 'I' && bytes(2) == 'F' && bytes(3) == 'F' &&
      bytes(8) == 'W' && bytes(9) == 'E' && bytes(10) == 'B' && bytes(11) == 'P'
    ) "image/webp"
    else ""
  }
}
