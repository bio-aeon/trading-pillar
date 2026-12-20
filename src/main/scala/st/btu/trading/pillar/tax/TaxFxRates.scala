package st.btu.trading.pillar.tax

import cats.Monad
import cats.syntax.all.*
import st.btu.trading.pillar.gateways.MarketDataSources
import st.btu.trading.pillar.models.domain.Currency
import st.btu.trading.pillar.models.market.{Bar, SourceSetting, Ticker, YahooSymbol}
import st.btu.trading.pillar.models.market.Ticker.value
import st.btu.trading.pillar.storages.PriceHistoryStorage

import java.math.MathContext
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** A physical quote, expressed as units of `quote` per unit of `base`. */
final case class TaxFxSeries(
  base: Currency,
  quote: Currency,
  ticker: Ticker,
  origin: SourceSetting
) {

  /** Checks whether the router selects the exact venue, board or alias of this series. */
  def matches(setting: SourceSetting): Boolean = {
    def normalized(value: SourceSetting): SourceSetting = value match {
      case SourceSetting.Yahoo(Some(symbol)) if symbol == YahooSymbol(ticker.value) =>
        SourceSetting.Yahoo(None)
      case other => other
    }
    normalized(origin) == normalized(setting)
  }
}

/** A conversion needed on a particular event date. */
final case class TaxFxRequest(source: Currency, date: LocalDate)

/** An unadjusted daily close used to calculate a rate. */
final case class TaxFxClose(series: TaxFxSeries, date: LocalDate, close: BigDecimal)

/** A conversion rate and the physical closes from which it was calculated. */
final case class TaxFxRate(value: BigDecimal, closes: Vector[TaxFxClose])

/** Why a requested conversion could not be calculated from the retained data. */
enum TaxFxFailure {
  case UnsupportedPair, IncompatibleOrigin, Missing, Stale, Invalid, NoCommonDate
}

/** The target currency, optional common quote currency and physical series for tax conversions. A
  * series is quoted in its second currency. The caller supplies and validates the mapping. The
  * maximum age is measured in calendar days and must be nonnegative. A pivot must differ from the
  * target currency.
  */
final case class TaxFxPlan(
  target: Currency,
  pivot: Option[Currency],
  maxAgeDays: Int,
  series: (Currency, Currency) => Option[TaxFxSeries]
) {
  require(maxAgeDays >= 0, "maxAgeDays must be nonnegative")
  require(!pivot.contains(target), "pivot must differ from target")

  /** The physical legs in numerator then denominator order, with identity legs omitted. */
  def seriesFor(source: Currency): Either[TaxFxFailure, Vector[TaxFxSeries]] = {
    def leg(base: Currency, quote: Currency): Either[TaxFxFailure, Vector[TaxFxSeries]] =
      if (base == quote) Right(Vector.empty)
      else
        series(base, quote)
          .filter(s => s.base == base && s.quote == quote)
          .map(Vector(_))
          .toRight(TaxFxFailure.UnsupportedPair)

    if (source == target) Right(Vector.empty)
    else
      pivot match {
        case None => leg(source, target)
        case Some(via) =>
          for {
            numerator <- leg(source, via)
            denominator <- leg(target, via)
          } yield numerator ++ denominator
      }
  }
}

/** Resolves dated conversions from retained, origin-qualified daily bars. */
object TaxFxRates {

  /** Loads each physical series once for the requested span and resolves each request
    * independently. No market data provider is called. A missing, stale or invalid close makes the
    * rate unavailable. Cross rates use decimal128 precision for division.
    */
  def load[F[_]: Monad](
    plan: TaxFxPlan,
    requests: Set[TaxFxRequest],
    sources: MarketDataSources[F],
    prices: PriceHistoryStorage.WithOrigin[F]
  ): F[Map[TaxFxRequest, Either[TaxFxFailure, TaxFxRate]]] = {
    val legs = requests.iterator.map(r => r -> plan.seriesFor(r.source)).toMap
    val datesBySeries = legs.toVector
      .flatMap { case (request, result) =>
        result.toOption.toVector.flatten.map(s => (s.ticker, s.origin) -> (s, request.date))
      }
      .groupMap(_._1)(_._2)

    datesBySeries.toVector
      .traverse { case (key @ (ticker, _), requirements) =>
        val series = requirements.head._1
        val dates = requirements.map(_._2)
        sources.settingFor(ticker).flatMap { effective =>
          if (!series.matches(effective))
            Monad[F]
              .pure(key -> (Left(TaxFxFailure.IncompatibleOrigin): Either[TaxFxFailure, List[Bar]]))
          else {
            val from = dates.min.minusDays(plan.maxAgeDays.toLong)
            val to = dates.max
            prices
              .barsWithPrecedingBarAtOrigin(ticker, effective, from, to)
              .map(bars => key -> (Right(bars): Either[TaxFxFailure, List[Bar]]))
          }
        }
      }
      .map { loaded =>
        val history = loaded.toMap
        legs.map { case (request, planned) =>
          request -> planned.flatMap { required =>
            required.traverse(s => history((s.ticker, s.origin)).map(s -> _)).flatMap { data =>
              resolve(plan, request, data)
            }
          }
        }
      }
  }

  private def resolve(
    plan: TaxFxPlan,
    request: TaxFxRequest,
    data: Vector[(TaxFxSeries, List[Bar])]
  ): Either[TaxFxFailure, TaxFxRate] =
    if (data.isEmpty) Right(TaxFxRate(BigDecimal(1), Vector.empty))
    else {
      val available = data.map { case (series, bars) =>
        series -> bars.filterNot(_.date.isAfter(request.date)).map(b => b.date -> b).toMap
      }
      if (available.exists(_._2.isEmpty)) Left(TaxFxFailure.Missing)
      else {
        val common = available.map(_._2.keySet).reduce(_ intersect _)
        if (common.isEmpty) Left(TaxFxFailure.NoCommonDate)
        else {
          val date = common.max
          val closes = available.map { case (series, bars) =>
            TaxFxClose(series, date, bars(date).close)
          }
          if (ChronoUnit.DAYS.between(date, request.date) > plan.maxAgeDays)
            Left(TaxFxFailure.Stale)
          else if (closes.exists(_.close <= 0)) Left(TaxFxFailure.Invalid)
          else {
            val numerator =
              closes.find(_.series.base == request.source).fold(BigDecimal(1))(_.close)
            val denominator = plan.pivot.fold(BigDecimal(1))(_ =>
              closes.find(_.series.base == plan.target).fold(BigDecimal(1))(_.close)
            )
            val rate = BigDecimal(
              numerator.bigDecimal.divide(denominator.bigDecimal, MathContext.DECIMAL128)
            )
            Right(TaxFxRate(rate, closes))
          }
        }
      }
    }
}
