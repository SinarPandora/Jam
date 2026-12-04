package o.lartifa.jam.llm

import com.sksamuel.scrimage.ImmutableImage

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import scala.util.Try

/**
 * 通过本机 MozJPEG 的 `cjpeg` 把图压到体积/边长预算内。
 * 路径解析顺序：配置 → 环境变量 `JAM_MOZJPEG_CJPEG` → Homebrew keg → PATH 里的 `cjpeg`。
 */
object VisionMozJpeg {

  /** 质量阶梯：先保画质，压不下再降。 */
  private[llm] val QualitySteps: List[Int] = List(85, 75, 65, 55, 45, 35)

  /** 整轮质量仍超标时，再缩长边重压的次数。 */
  private[llm] val MaxScaleRounds: Int = 3

  private[llm] val ScaleFactor: Double = 0.85

  private val EncodeTimeoutSec: Long = 8L

  def resolveCjpeg(configured: String): Option[String] = {
    val fromConfig = Option(configured).map(_.trim).filter(_.nonEmpty)
    val fromEnv = sys.env.get("JAM_MOZJPEG_CJPEG").map(_.trim).filter(_.nonEmpty)
    val candidates =
      fromConfig.toList ++
        fromEnv.toList ++
        List(
          "/opt/homebrew/opt/mozjpeg/bin/cjpeg",
          "/usr/local/opt/mozjpeg/bin/cjpeg",
          "cjpeg",
        )
    candidates.find(isUsableCjpeg)
  }

  private[llm] def isUsableCjpeg(path: String): Boolean = {
    val p = Paths.get(path)
    if (p.isAbsolute) Files.isRegularFile(p) && Files.isExecutable(p)
    else
      Try {
        val pb = new ProcessBuilder(path, "-version")
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val finished = proc.waitFor(2, TimeUnit.SECONDS)
        if (!finished) {
          proc.destroyForcibly()
          false
        } else proc.exitValue() == 0 || new String(proc.getInputStream.readAllBytes()).contains("mozjpeg")
      }.getOrElse(false)
  }

  /**
   * 先把长边收到 `maxSide`（若启用），再用质量阶梯压到 `maxBytes`。
   * 压不进预算则返回 None。
   */
  def compressToBudget(
    image: ImmutableImage,
    maxBytes: Int,
    maxSide: Int,
    cjpegPath: String,
  ): Option[Array[Byte]] = {
    var current = boundLongSide(image, maxSide)
    var round = 0
    while (round < MaxScaleRounds) {
      QualitySteps.foreach { q =>
        encode(current, q, cjpegPath).foreach { bytes =>
          if (maxBytes <= 0 || bytes.length <= maxBytes) return Some(bytes)
        }
      }
      round += 1
      if (round < MaxScaleRounds) current = current.scale(ScaleFactor)
    }
    None
  }

  /** 长边超过上限则等比缩小；`maxSide<=0` 不缩。 */
  private[llm] def boundLongSide(image: ImmutableImage, maxSide: Int): ImmutableImage = {
    val side = math.max(image.width, image.height)
    if (maxSide <= 0 || side <= maxSide) image
    else image.scale(maxSide.toDouble / side.toDouble)
  }

  /**
   * 写成 PPM 再交给 `cjpeg`。MozJPEG 默认 progressive + optimize。
   */
  private[llm] def encode(image: ImmutableImage, quality: Int, cjpegPath: String): Option[Array[Byte]] = {
    val q = math.max(1, math.min(100, quality))
    val dir = Files.createTempDirectory("jam-mozjpeg-")
    try {
      val ppm = dir.resolve("in.ppm")
      val jpg = dir.resolve("out.jpg")
      writePpm(image, ppm)
      val pb = new ProcessBuilder(
        cjpegPath,
        "-quality",
        q.toString,
        "-outfile",
        jpg.toString,
        ppm.toString,
      )
      pb.redirectErrorStream(true)
      val proc = pb.start()
      val finished = proc.waitFor(EncodeTimeoutSec, TimeUnit.SECONDS)
      if (!finished) {
        proc.destroyForcibly()
        return None
      }
      if (proc.exitValue() != 0 || !Files.isRegularFile(jpg)) None
      else {
        val bytes = Files.readAllBytes(jpg)
        if (bytes == null || bytes.isEmpty) None else Some(bytes)
      }
    } catch {
      case _: Throwable => None
    } finally {
      deleteDirQuietly(dir)
    }
  }

  /** 写二进制 PPM（P6），供 cjpeg 读取。 */
  private[llm] def writePpm(image: ImmutableImage, path: Path): Unit = {
    val awt = image.awt()
    val w = awt.getWidth
    val h = awt.getHeight
    val header = s"P6\n$w $h\n255\n".getBytes(StandardCharsets.US_ASCII)
    val out = Files.newOutputStream(path)
    try {
      out.write(header)
      var y = 0
      while (y < h) {
        var x = 0
        while (x < w) {
          val p = awt.getRGB(x, y)
          out.write((p >> 16) & 0xff)
          out.write((p >> 8) & 0xff)
          out.write(p & 0xff)
          x += 1
        }
        y += 1
      }
    } finally out.close()
  }

  private def deleteDirQuietly(dir: Path): Unit =
    Try {
      if (Files.isDirectory(dir)) {
        Files.list(dir).forEach(p => Try(Files.deleteIfExists(p)))
        Files.deleteIfExists(dir)
      }
    }
}
