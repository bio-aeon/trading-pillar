package st.btu.trading.pillar.tax

import cats.effect.IO
import cats.effect.testing.specs2.CatsEffect
import org.specs2.mutable.Specification
import st.btu.trading.pillar.models.domain.Currency
import st.btu.trading.pillar.models.market.{Bar, Source, SourceSetting, Ticker}
import st.btu.trading.pillar.testkit.MarketDataFakes

import java.time.LocalDate

class TaxFxRatesSpec extends Specification with CatsEffect {
  private val Usd = Currency("USD")
  private val Eur = Currency("EUR")
  private val Usdt = Currency("USDT")
  private val Origin = SourceSetting.Yahoo(None)
  private val Euro = TaxFxSeries(Eur, Usd, Ticker("EURUSD=X"), Origin)
  private val Coin = TaxFxSeries(Usdt, Usd, Ticker("USDT-USD"), Origin)
  private val Friday = LocalDate.of(2024, 6, 7)
  private val Saturday = Friday.plusDays(1)
  private val Monday = Friday.plusDays(3)
  private val FxPlan = TaxFxPlan(
    Eur,
    Some(Usd),
    5,
    (base, quote) => List(Euro, Coin).find(s => s.base == base && s.quote == quote)
  )

  private def bar(series: TaxFxSeries, date: LocalDate, close: BigDecimal): Bar =
    Bar(series.ticker, date, close, close, close, close, close, 0L, Source.Yahoo)

  private def load(
    bars: List[Bar],
    requests: Set[TaxFxRequest],
    routerOrigin: SourceSetting = Origin
  ): IO[Map[TaxFxRequest, Either[TaxFxFailure, TaxFxRate]]] =
    for {
      prices <- MarketDataFakes.priceHistoryStorage()
      _ <- prices.upsertBarsAtOrigin(Origin, bars)
      sources <- MarketDataFakes.marketDataSources(default = routerOrigin)
      rates <- TaxFxRates.load(FxPlan, requests, sources, prices)
    } yield rates

  "TaxFxRates" >> {
    "dated conversions" >> {
      "aligns cross rates on Friday while using Monday for USD" >> {
        val cross = TaxFxRequest(Usdt, Monday)
        val direct = TaxFxRequest(Usd, Monday)
        val bars = List(
          bar(Coin, Friday, BigDecimal("0.99")),
          bar(Coin, Saturday, 1),
          bar(Euro, Friday, BigDecimal("1.25")),
          bar(Euro, Monday, BigDecimal("1.20"))
        )
        load(bars, Set(cross, direct)).map { rates =>
          rates(cross) must_== Right(
            TaxFxRate(
              BigDecimal("0.792"),
              Vector(
                TaxFxClose(Coin, Friday, BigDecimal("0.99")),
                TaxFxClose(Euro, Friday, BigDecimal("1.25"))
              )
            )
          )
          rates(direct) must_== Right(
            TaxFxRate(
              BigDecimal("0.8333333333333333333333333333333333"),
              Vector(TaxFxClose(Euro, Monday, BigDecimal("1.20")))
            )
          )
        }
      }

      "accepts the age boundary and rejects an older close" >> {
        val boundary = TaxFxRequest(Usd, Friday.plusDays(5))
        val stale = TaxFxRequest(Usd, Friday.plusDays(6))
        load(List(bar(Euro, Friday, 2)), Set(boundary, stale)).map { rates =>
          rates(boundary).map(_.value) must_== Right(BigDecimal("0.5"))
          rates(stale) must_== Left(TaxFxFailure.Stale)
        }
      }

      "rejects an invalid newest close without using an older one" >> {
        val request = TaxFxRequest(Usd, Monday)
        load(List(bar(Euro, Friday, 2), bar(Euro, Monday, 0)), Set(request)).map { rates =>
          rates(request) must_== Left(TaxFxFailure.Invalid)
        }
      }

      "reports missing bars and incompatible origins" >> {
        val request = TaxFxRequest(Usd, Monday)
        for {
          missing <- load(Nil, Set(request))
          mismatch <- load(List(bar(Euro, Friday, 2)), Set(request), SourceSetting.Binance)
        } yield {
          missing(request) must_== Left(TaxFxFailure.Missing)
          mismatch(request) must_== Left(TaxFxFailure.IncompatibleOrigin)
        }
      }

      "reports when two available legs have no common date" >> {
        val request = TaxFxRequest(Usdt, Monday)
        load(List(bar(Coin, Saturday, 1), bar(Euro, Friday, 2)), Set(request)).map { rates =>
          rates(request) must_== Left(TaxFxFailure.NoCommonDate)
        }
      }

      "ignores a future bar loaded for another date" >> {
        val request = TaxFxRequest(Usd, Friday)
        val later = TaxFxRequest(Usd, Monday)
        load(List(bar(Euro, Monday, 2)), Set(request, later)).map { rates =>
          rates(request) must_== Left(TaxFxFailure.Missing)
          rates(later).map(_.value) must_== Right(BigDecimal("0.5"))
        }
      }

      "resolves identity without a quote" >> {
        val request = TaxFxRequest(Eur, Friday)
        load(Nil, Set(request)).map(
          _(request) must_== Right(TaxFxRate(BigDecimal(1), Vector.empty))
        )
      }

      "reports an unsupported pair" >> {
        val request = TaxFxRequest(Currency("GBP"), Friday)
        load(Nil, Set(request)).map(_(request) must_== Left(TaxFxFailure.UnsupportedPair))
      }
    }
  }
}
