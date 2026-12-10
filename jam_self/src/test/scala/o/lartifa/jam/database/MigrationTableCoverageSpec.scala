package o.lartifa.jam.database

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * 拦住「代码删了、表留在库里」：每张迁移建过的表，要么代码还在用，要么写进 [[RetiredTables]] 并由更晚的迁移删除。
 */
class MigrationTableCoverageSpec extends AnyFlatSpec with Matchers {
  private val root = TableMigrationGuard.repoRoot()
  private val migrations = TableMigrationGuard.migrationFiles(root)
  private val corpus = TableMigrationGuard.codeCorpus(root)

  "RetiredTables" should "把已经删除和这次要删除的表分成两组且不重复" in {
    RetiredTables.alreadyDropped.intersect(RetiredTables.droppedInV31) shouldBe Set.empty
    RetiredTables.names shouldBe (RetiredTables.alreadyDropped ++ RetiredTables.droppedInV31)
  }

  "current migrations" should "keep every created table referenced or retired, and drop retired tables later" in {
    val problems = TableMigrationGuard.problems(migrations, corpus, RetiredTables.names)
    withClue(problems.mkString("\n", "\n", "\n")) {
      problems shouldBe empty
    }

    val dropFiles = migrations.map(_.getFileName.toString).filter(_.startsWith("V31__"))
    dropFiles shouldBe List("V31__DDL_Drop_Retired_Tables.sql")
    val dropped = TableMigrationGuard.droppedTables(migrations.find(_.getFileName.toString.startsWith("V31__")).get)
    dropped shouldBe RetiredTables.droppedInV31
  }

  "migrations without V31" should "still have this pass's retired tables present, unreferenced, and flagged" in {
    val before = migrations.filterNot(_.getFileName.toString.startsWith("V31__"))
    val history = TableMigrationGuard.parse(before)
    val liveUnreferenced = history.stillPresent.filterNot(corpus.references)
    val retiredStillThere = RetiredTables.names.filter(history.stillPresent)

    liveUnreferenced shouldBe RetiredTables.droppedInV31
    retiredStillThere shouldBe RetiredTables.droppedInV31

    val problems = TableMigrationGuard.problems(before, corpus, RetiredTables.names)
    val notDropped = problems.collect {
      case problem if problem.detail == TableMigrationGuard.TableProblem.RetiredNotDropped => problem.table
    }.toSet
    notDropped shouldBe RetiredTables.droppedInV31
    problems.exists(_.detail == TableMigrationGuard.TableProblem.Unreferenced) shouldBe false
  }
}
