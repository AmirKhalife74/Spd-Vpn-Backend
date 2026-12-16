# Phase 6 — reproducible local measurements

Measured 2026-12-16 on this Mac, isolated synthetic SQLite fixture, JDK17.
These are development measurements, not predictions about the VPS. No production
stores, live providers, Firebase delivery or AdMob requests were involved.

## Equivalent count workload: 100,000 events, 5,000 installations

30 samples after five warmups, same date/kind and exactly 100,000 matching events:

| Count query | Before: raw events | After: hourly aggregates |
| --- | ---: | ---: |
| Median | 29.144 ms | 0.0072 ms |
| p95 | 36.495 ms | 0.0193 ms |
| SQL statements per count | 1 | 1 |
| Matching table rows for this fixture | 100,000 | 1 |

Raw query uses the event-time index but still inspects matching raw events. Dashboard
reports use aggregate/cohort/session tables, not raw events. The complete report
(including comparisons and retention) measured 11.863 ms cold and 0.00075 ms median
from the 15-second single-entry cache. Cache lookup time is NOT HTTP API latency.
100,000-event ingestion + checks took 4.4 s; main database 20.49 MB. JVM used heap
rose from 33.62 MB to 102.68 MB during ingestion/testing without forced GC. This
includes temporary allocations and cannot be interpreted as retained memory or leak
size. SQLite WAL/sidecars are additional temporary storage. Raw capacity defaults to
one million events and is configurable; full batches roll back at capacity. Aggregate
retention, event retention, ingestion limits and capped queues remain separate bounds.

## Actual loopback HTTP/UI measurements

Old UI assets are read from preserved baseline 8b4c5ae; new assets use the same local
fixture and Chrome executable, separate browser contexts, 30 HTTP requests. The old
dashboard offers substantially fewer metrics. This is an observed workload comparison,
not a claim that equivalent full-report work became faster:

| Measurement | Old dashboard | New dashboard |
| --- | ---: | ---: |
| HTTP median | 2.40 ms | 1.70 ms |
| HTTP p95 | 3.30 ms | 2.20 ms |
| Login click to first dashboard metrics, single sample | 112.80 ms | 112.73 ms |
| Browser JS heap used | 2.83 MB | 3.39 MB |
| DOM nodes | 89 | 457 |

The larger dashboard costs about 0.56 MB additional observed JS heap. Single render
samples and small loopback fixtures are noisy. Neither before/after fixture was on
the VPS and the HTTP fixture is separate from the 100k-event SQLite benchmark.
Raw measurements are stored in measurements/*.json.

## Reproduce

```
SPD_RUN_ANALYTICS_BENCHMARK=1 ./gradlew :test --tests 'app.spdvpn.backend.analytics.AnalyticsPerformanceTest'
./gradlew runPhase26Fixture
# Another terminal, with Playwright installed via npm ci:
SPD_BROWSER_EXECUTABLE='/path/to/chrome' node scripts/admin-analytics-performance.mjs
```

The benchmark refuses any origin other than the hardcoded loopback fixture and
asserts its validation-only header. Synthetic test identities are fixture-only.
A gated benchmark returns immediately during ordinary regression runs; use the
explicit command above to execute its large dataset.
