package o.lartifa.jam.testing

import java.io.File
import scala.io.Source
import scala.util.Using

/**
 * 扫描测试源码，拦住重新私拷的等待、运行和群消息构造。
 * 共享实现只允许放在 TestSupport。
 */
object TestHelperCopyScan {

  private val allowedFileNames = Set("TestSupport.scala")

  private val helperNames = List("awaitUntil", "runZio", "makeGroupMsg")

  private val defPatterns = helperNames.map { name =>
    name -> (
      "(?m)^[ \\t]*(?:(?:private|protected|override|final)(?:\\[[^\\]]+\\])?[ \\t]+)*def[ \\t]+" +
        name +
        "\\b"
    ).r
  }

  private val unsafeRun = ("Runtime" + "\\.default\\s*" + "\\.unsafe\\s*" + "\\.run").r

  final case class Hit(path: String, kind: String, line: Int) {
    override def toString: String = s"$path:$line [$kind]"
  }

  def offendersIn(path: String, source: String): List[Hit] =
    if (allowedFileNames.contains(new File(path).getName)) Nil
    else {
      val defs = defPatterns.flatMap { case (kind, pattern) =>
        pattern.findAllMatchIn(source).map { m =>
          Hit(path, kind, lineOf(source, m.start))
        }
      }
      val unsafe = unsafeRun.findAllMatchIn(source).map { m =>
        Hit(path, "unsafe-run", lineOf(source, m.start))
      }
      (defs ++ unsafe).toList
    }

  def testRoots(cwd: File = new File(System.getProperty("user.dir"))): List[File] = {
    val candidates = List(
      new File(cwd, "src/test"),
      new File(cwd, "jam_self/src/test"),
      new File(cwd, "one_bot_runtime/src/test"),
      new File(cwd, "jam_utils/src/test"),
      new File(cwd, "../jam_self/src/test"),
      new File(cwd, "../one_bot_runtime/src/test"),
      new File(cwd, "../jam_utils/src/test"),
    )
    candidates.filter(_.isDirectory).map(_.getCanonicalFile).distinct
  }

  def offendersUnder(roots: List[File] = testRoots()): List[Hit] =
    roots.flatMap { root =>
      scalaFiles(root).flatMap { file =>
        val source = Using.resource(Source.fromFile(file, "UTF-8"))(_.mkString)
        offendersIn(file.getPath, source)
      }
    }

  private def lineOf(source: String, index: Int): Int =
    source.substring(0, index).count(_ == '\n') + 1

  private def scalaFiles(root: File): List[File] = {
    def walk(file: File): List[File] =
      if (file.isDirectory) Option(file.listFiles()).toList.flatten.flatMap(walk)
      else if (file.getName.endsWith(".scala")) List(file)
      else Nil
    walk(root).sortBy(_.getPath)
  }
}
