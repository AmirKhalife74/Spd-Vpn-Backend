package app.spdvpn.backend.analytics

import java.nio.file.Files
import java.time.Instant
import kotlin.test.*

/** Opt-in, synthetic and isolated; never opens operational stores or calls providers. */
class AnalyticsPerformanceTest {
 @Test fun largeFixture() {
  if(System.getenv("SPD_RUN_ANALYTICS_BENCHMARK")!="1")return
  val now=Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()
  val dir=Files.createTempDirectory("spd-analytics-benchmark")
  AnalyticsDatabase(dir.resolve("analytics.sqlite")).use { db ->
   val service=AnalyticsService(db){now}
   val heapBefore=Runtime.getRuntime().let{it.totalMemory()-it.freeMemory()}
   val started=System.nanoTime()
   repeat(5000){actor->service.ingest("installation-$actor",null,EventBatch((0 until 20).map {n->AnalyticsEvent("event-$actor-$n",now-n*1000L,"APP_OPEN")},"ANDROID_DIRECT",13,30,true))}
   fun query(sql:String):Pair<Long,Double>{val start=System.nanoTime();val count=db.tx { c->c.createStatement().use {st->st.executeQuery(sql).use {rs->rs.next();rs.getLong(1)}}};return count to (System.nanoTime()-start)/1e6}
   val rawSql="SELECT count(*) FROM events WHERE at>=${now-86400000} AND at<=${now} AND kind='APP_OPEN'"
   val aggregateSql="SELECT sum(count) FROM hourly WHERE hour>=${now-86400000} AND hour<=${now} AND kind='APP_OPEN'"
   repeat(5){query(rawSql);query(aggregateSql)}
   val raw=(0 until 30).map{query(rawSql).also {assertEquals(100000,it.first)}.second}.sorted()
   val aggregate=(0 until 30).map{query(aggregateSql).also {assertEquals(100000,it.first)}.second}.sorted()
   val cold=System.nanoTime();val report=service.report("2026-12-16","2026-12-16");val coldMs=(System.nanoTime()-cold)/1e6
   assertEquals(5000.0,report.metrics.getValue("active_installations").value)
   val warm=(0 until 30).map {val t=System.nanoTime();service.report("2026-12-16","2026-12-16");(System.nanoTime()-t)/1e6}.sorted()
   val aggregateRows=query("SELECT count(*) FROM hourly").first
   assertEquals(2,aggregateRows)
   val heapAfter=Runtime.getRuntime().let{it.totalMemory()-it.freeMemory()}
   val result="""{"syntheticEvents":100000,"aggregateRows":$aggregateRows,"installations":5000,"rawQueryMedianMs":${raw[15]},"rawQueryP95Ms":${raw[28]},"aggregateQueryMedianMs":${aggregate[15]},"aggregateQueryP95Ms":${aggregate[28]},"coldReportMs":$coldMs,"cachedReportMedianMs":${warm[15]},"cachedReportP95Ms":${warm[28]},"heapBeforeBytes":$heapBefore,"heapAfterBytes":$heapAfter,"databaseBytes":${Files.size(db.path)},"elapsedMs":${(System.nanoTime()-started)/1e6}}"""
   Files.writeString(java.nio.file.Path.of("/tmp/spd-analytics-performance.json"),result)
   println(result)
  }
 }
}
