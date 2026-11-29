package io.github.j5ik2o.pcqrses.command.test

import io.github.j5ik2o.pcqrses.command.domain.basic.DateTime
import io.github.j5ik2o.pcqrses.command.domain.users.*
import java.time.*
import java.util.Random
import scala.jdk.CollectionConverters.*

object TimestampCases {
  // Reuse the printed seed to reproduce a generated case in a forked sbt test.
  val seed: Long = sys.env.get("TIMESTAMP_TEST_SEED").fold(new Random().nextLong())(_.toLong)
  println(s"Timestamp properties: TIMESTAMP_TEST_SEED=$seed")

  val minSecond = Instant.MIN.getEpochSecond
  val maxSecond = Instant.MAX.getEpochSecond
  val maxNano = 999999999

  val zones: Vector[ZoneId] =
    ZoneId.getAvailableZoneIds.asScala.toVector.sorted.map(ZoneId.of) ++ Vector(
      ZoneOffset.MIN,
      ZoneOffset.MAX)

  private val transitions =
    Vector("America/New_York", "Asia/Tokyo", "Europe/London", "Australia/Lord_Howe").flatMap { id =>
      val rules = ZoneId.of(id).getRules
      val historical = id == "Asia/Tokyo"
      val start = Instant.parse(if (historical) "1948-01-01T00:00:00Z" else "2026-01-01T00:00:00Z")
      Iterator
        .iterate(rules.nextTransition(start))(t => rules.nextTransition(t.getInstant))
        .take(if (historical) 8 else 2)
        .flatMap { t =>
          val i = t.getInstant
          val half = t.getDuration.abs.dividedBy(2)
          Vector(i.minusNanos(1), i, i.plusNanos(1), i.minus(half), i.plus(half))
        }
    }

  private val localLimits = for {
    offset <- Vector("Z", "+09:18:59", "-04:56:02", "+14:00", "-18:00", "+18:00")
    local <- Vector(LocalDateTime.MIN, LocalDateTime.MAX)
  } yield local.toInstant(ZoneOffset.of(offset))

  private val milliLimits = Vector(
    Instant.ofEpochMilli(Long.MinValue),
    Instant.ofEpochMilli(Long.MaxValue).plusNanos(999999))
  private val sqlLimits = Vector(
    Instant.ofEpochSecond(Long.MinValue / 1000L),
    Instant.ofEpochSecond(Long.MaxValue / 1000L, 808000000),
    Instant.ofEpochSecond(Long.MaxValue / 1000L, maxNano))
  private val protoLimits =
    Vector(Instant.parse("0001-01-01T00:00:00Z"), Instant.parse("9999-12-31T23:59:59.999999999Z"))
  private val edges =
    transitions ++ (localLimits ++ milliLimits ++ sqlLimits ++ protoLimits).flatMap { i =>
      Vector(i.minusSeconds(1), i.minusNanos(1), i, i.plusNanos(1), i.plusSeconds(1))
    } ++ Vector(Instant.MIN, Instant.MAX, Instant.EPOCH, Instant.EPOCH.minusNanos(1))

  val instants: Vector[Instant] = {
    val rng = new Random(seed)
    edges ++ Vector.fill(256)(
      Instant.ofEpochSecond(rng.nextLong(minSecond, maxSecond + 1), rng.nextInt(maxNano + 1)))
  }

  type Pair = (Long, Int)
  def pair(i: Instant): Pair = (i.getEpochSecond, i.getNano)
  def valid(p: Pair): Boolean =
    p._1 >= minSecond && p._1 <= maxSecond && p._2 >= 0 && p._2 <= maxNano
  def millis(i: Instant): BigInt = BigInt(i.getEpochSecond) * 1000 + i.getNano / 1000000
  val wireTimes: Vector[Option[Pair]] = {
    val rng = new Random(seed + 1)
    val boundary = for {
      s <- Vector(
        Long.MinValue,
        minSecond - 1,
        minSecond,
        -1L,
        0L,
        maxSecond,
        maxSecond + 1,
        Long.MaxValue)
      n <- Vector(Int.MinValue, -1, 0, maxNano, maxNano + 1, Int.MaxValue)
    } yield (s, n)
    val pairs = instants.map(pair) ++ Vector((0L, maxNano + 1)) ++ boundary ++ Vector.fill(256)(
      (rng.nextLong(), rng.nextInt()))
    pairs.map(Some(_)) :+ None
  }

  def dateTime(i: Instant): DateTime = DateTime.fromSecondsAndNanos(i.getEpochSecond, i.getNano)
  val name: UserAccountName = UserAccountName(FirstName("Taro"), LastName("Yamada"))
  val newName: UserAccountName = UserAccountName(FirstName("Jiro"), LastName("Yamada"))
  val id: UserAccountId = UserAccountId.generate()
  val email: EmailAddress = EmailAddress("taro@example.com")

  def events(at: DateTime): Vector[UserAccountEvent] = {
    val (user, created) = UserAccount(id, name, email, at)
    Vector(created, user.rename(newName, at).toOption.get._2, user.delete(at).toOption.get._2)
  }
}
