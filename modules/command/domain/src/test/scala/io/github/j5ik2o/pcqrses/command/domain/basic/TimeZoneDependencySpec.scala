package io.github.j5ik2o.pcqrses.command.domain.basic

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.meta.*
import org.scalatest.funsuite.AnyFunSuite

class TimeZoneDependencySpec extends AnyFunSuite {
  private def forbiddenLines(source: String): Vector[Int] = {
    implicit val dialect: Dialect = dialects.Scala3
    val tokens = source.tokenize.get.iterator
      .filterNot(t => t.isInstanceOf[Token.Comment] || t.text.isBlank)
      .toVector
    def forbiddenAt(index: Int): Boolean = tokens.slice(index, index + 5).map(_.text) match {
      case Seq("LocalDateTime", _*) => true
      case Seq("ZoneId", ".", "systemDefault", _*) => true
      case Seq("TimeZone", ".", "getDefault", _*) => true
      case Seq("Clock", ".", "systemDefaultZone", _*) => true
      case Seq("Calendar", ".", "getInstance", _*) => true
      case Seq(owner, ".", "now", suffix @ _*)
          if Set("ZonedDateTime", "OffsetDateTime", "LocalDate", "LocalTime").contains(owner) =>
        suffix match {
          case Seq("(", ")", _*) => true
          case Seq("(" | "{", _*) => false
          case _ => true
        }
      case _ => false
    }
    tokens.indices
      .collect {
        case i if tokens(i).isInstanceOf[Token.Ident] && forbiddenAt(i) => tokens(i).pos.startLine
      }
      .distinct
      .toVector
  }

  test("T0' ignores comments and locates implicit clocks in executable code") {
    val sample = """/** LocalDateTime
                   | * /* Calendar.getInstance() */ Clock.systemDefaultZone()
                   | */
                   |val explicit = ZonedDateTime.now(clock) // LocalDateTime
                   |val a = ZonedDateTime.now()
                   |val b = OffsetDateTime.now()
                   |val c = LocalTime.now()
                   |val d = LocalDate /* clock */ .now()
                   |val e = Calendar.getInstance()
                   |val explicitBlock = ZonedDateTime.now { clock }
                   |val f = ZonedDateTime.now""".stripMargin
    assert(forbiddenLines(sample) == Vector(4, 5, 6, 7, 8, 10))
  }

  test("T0' command and read-model sources require an explicit zone") {
    val root = Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("build.sbt")))
      .get
    val command = root.resolve("modules/command")
    val roots = Using.resource(Files.walk(command))(
      _.iterator.asScala.filter(_.endsWith("src/main")).toVector) :+
      root.resolve("apps/read-model-updater/src/main")
    val hits = for {
      source <- roots
      path <- Using.resource(Files.walk(source))(
        _.iterator.asScala.filter(_.toString.endsWith(".scala")).toVector)
      text = Files.readString(path)
      lines = text.linesIterator.toVector
      index <- forbiddenLines(text)
    } yield s"${root.relativize(path)}:${index + 1} ${lines(index)}"
    assert(hits.isEmpty, hits.mkString("\n"))
  }
}
